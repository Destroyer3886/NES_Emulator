import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntUnaryOperator;

//Precise Tracing: runs the TAS Maker's next frame one CPU cycle at a time with a configurable
//per-cycle delay, narrating every bus access while showing the live framebuffer, a "next frame"
//preview, all four nametables, code/RAM hex views, CPU/PPU registers and the mapped PRG/CHR banks.
//Emulation goes through the Host interface so the frame lands in the TAS Maker's timeline exactly
//like a Play/seek frame (controller bits, lag detection, frontier, checkpoint); audio is never produced.
public class PreciseTraceDialog extends JDialog {

    public interface Host {
        boolean isTasActive();
        Object emulationLock();
        //EDT. Applies the next TAS row's controller bits and returns a label for it.
        String beginTracedFrame();
        //Trace thread, with emulationLock held: runs one CPU cycle (+3 PPU dots, APU clock).
        //Returns true once VBlank start ended the frame.
        boolean runTracedCycle();
        //EDT. TAS Maker bookkeeping for the finished frame.
        void finishTracedFrame();
    }

    private static final int SCREEN_SCALE = 2;

    private final CPU cpu;
    private final PPU ppu;
    private final Bus bus;
    private final NESDisplayPanel display;
    private final Host host;

    //--- controls ---
    private JSpinner speedSpinner;
    private JButton startButton, pauseButton, stepCycleButton, stepInstrButton, finishButton;
    private JLabel statusLabel;

    //--- views ---
    private ImagePanel livePanel, previewPanel, nametablePanel;
    private final BufferedImage previewImage = new BufferedImage(256, 240, BufferedImage.TYPE_INT_RGB);
    private final int[] previewPixels = ((DataBufferInt) previewImage.getRaster().getDataBuffer()).getData();
    private final BufferedImage ntImage = new BufferedImage(512, 480, BufferedImage.TYPE_INT_RGB);
    private final int[] ntPixels = ((DataBufferInt) ntImage.getRaster().getDataBuffer()).getData();
    private final byte[] ntIndex = new byte[512 * 480]; //palette index 0-3 per world pixel, for sprite priority
    private JLabel instrTitleLabel, instrDisasmLabel;
    private JTextArea cycleArea, regsArea, banksArea, logArea;
    private HexPanel codeHex, ramHex;
    private JScrollPane codeScroll, ramScroll;
    private javax.swing.Timer availabilityTimer;

    //--- trace engine ---
    private volatile boolean tracing = false;
    private volatile boolean paused = false;
    private volatile boolean finishRequested = false;
    //0 = free-running (or fully paused), 1 = run exactly one cycle, 2 = run until the
    //current instruction completes. Guarded by pauseLock.
    private int stepMode = 0;
    private final Object pauseLock = new Object();
    private volatile int speedMs = 100; //live: the spinner may be changed while paused or mid-trace
    private String frameLabel = "";
    //Multi-frame runs: how many TAS rows this Start covers, and how many are done.
    private int framesTotal = 1, framesDone = 0;
    private JSpinner framesSpinner;
    private JLabel frameLabelView;
    private Thread traceThread;

    //UI publishing: the trace thread appends steps here; one EDT flush drains them all,
    //appending every log line but applying only the newest step to the panels.
    private final List<TraceStep> pendingSteps = new ArrayList<>();
    private boolean flushScheduled = false;
    private final StringBuilder logBuffer = new StringBuilder();

    public PreciseTraceDialog(Frame owner, CPU cpu, PPU ppu, Bus bus, NESDisplayPanel display, Host host) {
        super(owner, "Precise Tracing", false);
        this.cpu = cpu;
        this.ppu = ppu;
        this.bus = bus;
        this.display = display;
        this.host = host;

        setLayout(new BorderLayout(6, 6));
        add(buildToolbar(), BorderLayout.NORTH);

        JPanel body = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.anchor = GridBagConstraints.NORTHWEST;
        gbc.fill = GridBagConstraints.BOTH;

        //Column 0: live screen + instruction narration + log
        //Screen = the full frame re-rendered from PPU memory after EVERY instruction, so
        //each tile/sprite update is visible the moment the instruction that made it finishes.
        livePanel = new ImagePanel(previewImage, 256 * SCREEN_SCALE, 240 * SCREEN_SCALE);
        livePanel.setToolTipText("Full frame rendered from the PPU's current nametables/scroll/palette/OAM, refreshed after every instruction");
        gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 0; gbc.weighty = 0;
        body.add(titled(livePanel, "Screen (full frame, re-rendered every instruction)"), gbc);

        gbc.gridx = 0; gbc.gridy = 1; gbc.weighty = 1;
        body.add(buildInstructionPanel(), gbc);

        //Column 1: next-frame preview over the four nametables
        previewPanel = new ImagePanel(null, 256 * SCREEN_SCALE, 240 * SCREEN_SCALE);
        previewPanel.setToolTipText("The real raster output: last frame's pixels plus the scanlines the PPU has actually drawn so far this frame");
        gbc.gridx = 1; gbc.gridy = 0; gbc.weightx = 0; gbc.weighty = 0;
        body.add(titled(previewPanel, "PPU raster output (scanline-by-scanline progress)"), gbc);

        nametablePanel = new ImagePanel(ntImage, 512, 480);
        gbc.gridx = 1; gbc.gridy = 1; gbc.weighty = 1;
        body.add(titled(nametablePanel, "Nametables ($2000 / $2400 / $2800 / $2C00)"), gbc);

        //Column 2: registers, banks, code hex, RAM hex
        gbc.gridx = 2; gbc.gridy = 0; gbc.gridheight = 2; gbc.weightx = 1; gbc.weighty = 1;
        body.add(buildRightColumn(), gbc);

        JScrollPane bodyScroll = new JScrollPane(body);
        bodyScroll.getVerticalScrollBar().setUnitIncrement(16);
        bodyScroll.getHorizontalScrollBar().setUnitIncrement(16);
        add(bodyScroll, BorderLayout.CENTER);

        setSize(1700, 1000);
        setLocationRelativeTo(owner);

        availabilityTimer = new javax.swing.Timer(300, e -> refreshAvailability());
        addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override public void componentShown(java.awt.event.ComponentEvent e) {
                refreshAvailability();
                availabilityTimer.start();
                if (!tracing) refreshStaticViews();
            }
            @Override public void componentHidden(java.awt.event.ComponentEvent e) {
                availabilityTimer.stop();
            }
        });
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosing(java.awt.event.WindowEvent e) {
                //Closing mid-trace must not leave the TAS Maker mid-frame: run the rest out.
                if (tracing) requestFinish();
            }
        });
    }

    public boolean isTracing() { return tracing; }

    //Harness hooks (EDT): same as typing into the two spinners.
    void debugSetSpeed(int ms) { speedSpinner.setValue(ms); }
    void debugSetFrames(int frames) { framesSpinner.setValue(frames); }
    int debugFramesDone() { return framesDone; }

    //Headless verification hook (see HeadlessPreciseTraceTest): narrates the next
    //`cycles` CPU cycles through the same Tracer the window uses, without any threads or
    //painting, and returns one block of text per cycle. Stops early at frame end.
    List<String> debugNarrate(int cycles) {
        List<String> out = new ArrayList<>();
        Tracer tracer = new Tracer();
        Object lock = host.emulationLock();
        synchronized (lock) {
            cpu.traceListener = tracer;
            try {
                for (int i = 1; i <= cycles; i++) {
                    tracer.beginCycle();
                    boolean done = host.runTracedCycle();
                    TraceStep s = tracer.endCycle(i, done);
                    StringBuilder sb = new StringBuilder();
                    sb.append(s.logLine).append('\n');
                    sb.append("    [").append(s.instrTitle).append("]  ").append(s.instrDisasm).append('\n');
                    for (String d : s.details) sb.append("    - ").append(d).append('\n');
                    out.add(sb.toString());
                    if (done) break;
                }
            } finally {
                cpu.traceListener = null;
            }
        }
        return out;
    }

    //-------------------------------------------------------------------------
    // UI construction
    //-------------------------------------------------------------------------

    private JPanel buildToolbar() {
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        bar.add(new JLabel("Speed (ms per step):"));
        speedSpinner = new JSpinner(new SpinnerNumberModel(100, 0, 60000, 10));
        ((JSpinner.DefaultEditor) speedSpinner.getEditor()).getTextField().setColumns(6);
        speedSpinner.setToolTipText("How long each CPU cycle (each byte read or written) stays on screen. 0 = as fast as possible. Can be changed at any time, including while paused.");
        speedSpinner.addChangeListener(e -> speedMs = ((Number) speedSpinner.getValue()).intValue());
        bar.add(speedSpinner);

        bar.add(new JLabel("Frames:"));
        framesSpinner = new JSpinner(new SpinnerNumberModel(1, 1, 100000, 1));
        ((JSpinner.DefaultEditor) framesSpinner.getEditor()).getTextField().setColumns(5);
        framesSpinner.setToolTipText("How many consecutive TAS Maker frames to trace, starting from the current one");
        bar.add(framesSpinner);

        startButton = new JButton("Start Precise Trace");
        startButton.setEnabled(false);
        startButton.setToolTipText("Enabled while the TAS Maker is open. Traces the TAS Maker's next frame.");
        startButton.addActionListener(e -> startTrace());
        bar.add(startButton);

        pauseButton = new JButton("Pause");
        pauseButton.setEnabled(false);
        pauseButton.addActionListener(e -> togglePause());
        bar.add(pauseButton);

        stepCycleButton = new JButton("Step Cycle");
        stepCycleButton.setEnabled(false);
        stepCycleButton.addActionListener(e -> requestStep(1));
        bar.add(stepCycleButton);

        stepInstrButton = new JButton("Step Instruction");
        stepInstrButton.setEnabled(false);
        stepInstrButton.addActionListener(e -> requestStep(2));
        bar.add(stepInstrButton);

        finishButton = new JButton("Finish Frame Instantly");
        finishButton.setEnabled(false);
        finishButton.setToolTipText("Runs the rest of the frame at full speed and ends the trace");
        finishButton.addActionListener(e -> requestFinish());
        bar.add(finishButton);

        frameLabelView = new JLabel("Frame: -");
        frameLabelView.setFont(frameLabelView.getFont().deriveFont(Font.BOLD, 14f));
        bar.add(frameLabelView);

        statusLabel = new JLabel("Idle - open the TAS Maker to enable tracing.");
        bar.add(statusLabel);
        return bar;
    }

    private JPanel buildInstructionPanel() {
        JPanel p = new JPanel(new BorderLayout(4, 4));
        p.setBorder(BorderFactory.createTitledBorder("Current instruction"));

        JPanel head = new JPanel(new GridLayout(2, 1));
        instrTitleLabel = new JLabel("-");
        instrTitleLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 20));
        instrDisasmLabel = new JLabel("-");
        instrDisasmLabel.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 15));
        head.add(instrTitleLabel);
        head.add(instrDisasmLabel);
        p.add(head, BorderLayout.NORTH);

        cycleArea = new JTextArea(7, 48);
        cycleArea.setEditable(false);
        cycleArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        cycleArea.setLineWrap(true);
        cycleArea.setWrapStyleWord(true);
        JScrollPane cycleScroll = new JScrollPane(cycleArea);
        cycleScroll.setBorder(BorderFactory.createTitledBorder("This cycle"));

        logArea = new JTextArea(12, 48);
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        JScrollPane logScroll = new JScrollPane(logArea);
        logScroll.setBorder(BorderFactory.createTitledBorder("Frame log (step, CPU cycle, scanline/dot, event)"));

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, cycleScroll, logScroll);
        split.setResizeWeight(0.35);
        p.add(split, BorderLayout.CENTER);
        return p;
    }

    private JPanel buildRightColumn() {
        JPanel col = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 2, 2, 2);
        gbc.fill = GridBagConstraints.BOTH;
        gbc.weightx = 1;

        regsArea = new JTextArea(11, 40);
        regsArea.setEditable(false);
        regsArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        gbc.gridx = 0; gbc.gridy = 0; gbc.weighty = 0;
        col.add(titled(regsArea, "CPU / PPU registers"), gbc);

        banksArea = new JTextArea(8, 40);
        banksArea.setEditable(false);
        banksArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        gbc.gridy = 1;
        col.add(titled(banksArea, "Mapped banks"), gbc);

        codeHex = new HexPanel(0x0000, 0x10000, addr -> bus.debugRead(addr) & 0xFF);
        codeScroll = new JScrollPane(codeHex);
        codeScroll.setPreferredSize(new Dimension(520, 230));
        gbc.gridy = 2; gbc.weighty = 1;
        col.add(titled(codeScroll, "Code around PC (yellow = byte being read, cream = this instruction)"), gbc);

        ramHex = new HexPanel(0x0000, 0x0800, addr -> bus.debugRead(addr) & 0xFF);
        ramScroll = new JScrollPane(ramHex);
        ramScroll.setPreferredSize(new Dimension(520, 230));
        gbc.gridy = 3;
        col.add(titled(ramScroll, "RAM $0000-$07FF (red = written this cycle, blue = read)"), gbc);
        return col;
    }

    private static JPanel titled(JComponent c, String title) {
        JPanel p = new JPanel(new BorderLayout());
        p.setBorder(BorderFactory.createTitledBorder(title));
        p.add(c, BorderLayout.CENTER);
        return p;
    }

    //Called by NESEmulator when the TAS Maker opens/closes, and by the availability timer.
    public void refreshAvailability() {
        boolean canStart = host.isTasActive() && !tracing;
        startButton.setEnabled(canStart);
        if (!tracing && !statusLabel.getText().startsWith("Finished")) {
            statusLabel.setText(host.isTasActive() ? "Ready - will trace the TAS Maker's next frame." : "Idle - open the TAS Maker to enable tracing.");
        }
        if (!tracing && !host.isTasActive()) statusLabel.setText("Idle - open the TAS Maker to enable tracing.");
    }

    //With no trace running, still show something useful: current nametables/preview/regs.
    private void refreshStaticViews() {
        synchronized (host.emulationLock()) {
            renderNametables();
            renderPreview();
            regsArea.setText(buildRegsText(-1, cpu.pc));
            banksArea.setText(buildBanksText());
        }
        previewPanel.repaint();
        nametablePanel.repaint();
        livePanel.repaint();
        codeHex.scrollToAddress(cpu.pc);
        codeHex.repaint();
        ramHex.repaint();
    }

    //-------------------------------------------------------------------------
    // Trace control (EDT)
    //-------------------------------------------------------------------------

    void startTrace() {
        if (tracing || !host.isTasActive()) return;
        speedMs = ((Number) speedSpinner.getValue()).intValue();
        framesTotal = ((Number) framesSpinner.getValue()).intValue();
        framesDone = 0;
        logArea.setText("");
        logBuffer.setLength(0);
        startNextFrame();
    }

    //Begins one TAS row of a (possibly multi-frame) run. Shared by Start and the
    //automatic hand-off at the end of each frame.
    private void startNextFrame() {
        frameLabel = host.beginTracedFrame();
        tracing = true;
        paused = false;
        finishRequested = false;
        synchronized (pauseLock) { stepMode = 0; }
        if (framesDone > 0) logArea.append("\n========== " + frameLabel + " (frame " + (framesDone + 1) + " of " + framesTotal + ") ==========\n");
        frameLabelView.setText("Frame: " + frameLabel + "  (" + (framesDone + 1) + " of " + framesTotal + ")");
        framesSpinner.setEnabled(false);
        cycleArea.setText("");
        instrTitleLabel.setText("-");
        instrDisasmLabel.setText("-");
        synchronized (pendingSteps) { pendingSteps.clear(); flushScheduled = false; }

        startButton.setEnabled(false);
        pauseButton.setEnabled(true);
        pauseButton.setText("Pause");
        stepCycleButton.setEnabled(false);
        stepInstrButton.setEnabled(false);
        finishButton.setEnabled(true);
        statusLabel.setText("Tracing " + frameLabel + "...");

        synchronized (host.emulationLock()) {
            renderNametables();
            renderPreview();
        }
        previewPanel.repaint();
        nametablePanel.repaint();

        traceThread = new Thread(this::traceLoop, "PreciseTrace");
        traceThread.setDaemon(true);
        traceThread.start();
    }

    void togglePause() {
        if (!tracing) return;
        paused = !paused;
        pauseButton.setText(paused ? "Resume" : "Pause");
        stepCycleButton.setEnabled(paused);
        stepInstrButton.setEnabled(paused);
        synchronized (pauseLock) { stepMode = 0; pauseLock.notifyAll(); }
    }

    void requestStep(int mode) {
        if (!tracing || !paused) return;
        synchronized (pauseLock) { stepMode = mode; pauseLock.notifyAll(); }
    }

    void requestFinish() {
        if (!tracing) return;
        finishRequested = true;
        synchronized (pauseLock) { pauseLock.notifyAll(); }
    }

    private void onTraceFinished() {
        tracing = false;
        paused = false;
        flushPending(); //make sure the final steps land before bookkeeping
        host.finishTracedFrame();
        framesDone++;
        //Finish Instantly ends the whole run; otherwise chain straight into the next row.
        if (framesDone < framesTotal && !finishRequested && host.isTasActive()) {
            startNextFrame();
            return;
        }
        framesSpinner.setEnabled(true);
        frameLabelView.setText("Frame: " + frameLabel + "  (done, " + framesDone + " of " + framesTotal + ")");
        pauseButton.setEnabled(false);
        pauseButton.setText("Pause");
        stepCycleButton.setEnabled(false);
        stepInstrButton.setEnabled(false);
        finishButton.setEnabled(false);
        statusLabel.setText("Finished " + framesDone + " frame" + (framesDone == 1 ? "" : "s") + " (last: " + frameLabel + "). " + (host.isTasActive() ? "Ready for the next frame." : ""));
        synchronized (host.emulationLock()) {
            renderNametables();
            renderPreview();
            regsArea.setText(buildRegsText(-1, cpu.pc));
            banksArea.setText(buildBanksText());
        }
        previewPanel.repaint();
        nametablePanel.repaint();
        livePanel.repaint();
        refreshAvailability();
    }

    //-------------------------------------------------------------------------
    // Trace thread
    //-------------------------------------------------------------------------

    private void traceLoop() {
        Tracer tracer = new Tracer();
        Object lock = host.emulationLock();
        synchronized (lock) { cpu.traceListener = tracer; }
        int index = 0;
        try {
            while (true) {
                int mode;
                synchronized (pauseLock) {
                    while (paused && stepMode == 0 && !finishRequested) pauseLock.wait();
                    mode = stepMode;
                    if (mode == 1) stepMode = 0;
                }
                boolean fast = finishRequested;
                boolean done;
                TraceStep step = null;
                synchronized (lock) {
                    tracer.beginCycle();
                    done = host.runTracedCycle();
                    if (!fast) step = tracer.endCycle(++index, done);
                }
                if (step != null) publish(step);
                if (done) break;
                if (fast) continue;
                if (mode == 2 && step.instrComplete) {
                    synchronized (pauseLock) { stepMode = 0; }
                }
                if (!paused && speedMs > 0) {
                    Thread.sleep(speedMs);
                } else if (!paused) {
                    Thread.yield();
                }
            }
        } catch (InterruptedException ignored) {
            //Fall through: still must detach the listener and let the host finish the frame.
            while (true) {
                synchronized (lock) { if (host.runTracedCycle()) break; }
            }
        } finally {
            synchronized (lock) { cpu.traceListener = null; }
        }
        SwingUtilities.invokeLater(this::onTraceFinished);
    }

    private void publish(TraceStep step) {
        synchronized (pendingSteps) {
            pendingSteps.add(step);
            if (!flushScheduled) {
                flushScheduled = true;
                SwingUtilities.invokeLater(this::flushPending);
            }
        }
    }

    private void flushPending() {
        List<TraceStep> batch;
        synchronized (pendingSteps) {
            if (pendingSteps.isEmpty()) { flushScheduled = false; return; }
            batch = new ArrayList<>(pendingSteps);
            pendingSteps.clear();
            flushScheduled = false;
        }
        StringBuilder sb = new StringBuilder();
        for (TraceStep s : batch) sb.append(s.logLine).append('\n');
        logArea.append(sb.toString());
        //Keep the log bounded so a long frame at speed 0 can't exhaust memory.
        if (logArea.getDocument().getLength() > 4_000_000) {
            try { logArea.getDocument().remove(0, 1_000_000); } catch (Exception ignored) {}
        }
        logArea.setCaretPosition(logArea.getDocument().getLength());
        applyStep(batch.get(batch.size() - 1));
    }

    //-------------------------------------------------------------------------
    // Applying a step to the panels (EDT)
    //-------------------------------------------------------------------------

    private void applyStep(TraceStep s) {
        statusLabel.setText(String.format("Tracing %s - step %d - CPU cycle %d - PPU scanline %d dot %d%s",
                frameLabel, s.index, s.cpuCycle, s.scanline, s.ppuCycle, paused ? "  [PAUSED]" : ""));
        instrTitleLabel.setText(s.instrTitle);
        instrDisasmLabel.setText(s.instrDisasm);

        StringBuilder sb = new StringBuilder();
        sb.append(s.what).append('\n');
        for (String d : s.details) sb.append("  ").append(d).append('\n');
        cycleArea.setText(sb.toString());
        cycleArea.setCaretPosition(0);

        regsArea.setText(s.regsText);
        if (s.banksText != null) banksArea.setText(s.banksText);

        //Code hex: instruction bytes in cream, the byte being read in yellow.
        Map<Integer, Color> codeHl = new HashMap<>();
        for (int i = 0; i < s.instrLen; i++) codeHl.put((s.instrStart + i) & 0xFFFF, new Color(0xFFF2B0));
        if (s.pcHighlight >= 0) codeHl.put(s.pcHighlight, Color.YELLOW);
        codeHex.setHighlights(codeHl);
        codeHex.scrollToAddress(s.pcHighlight >= 0 ? s.pcHighlight : s.pc);
        codeHex.repaint();

        //RAM hex: follow writes (red) first, else reads (blue).
        Map<Integer, Color> ramHl = new HashMap<>();
        int follow = -1;
        for (int a : s.ramReads) { ramHl.put(a, new Color(0xA8C8FF)); if (follow < 0) follow = a; }
        for (int a : s.ramWrites) { ramHl.put(a, new Color(0xFF8080)); follow = a; }
        ramHex.setHighlights(ramHl);
        if (follow >= 0) ramHex.scrollToAddress(follow);
        ramHex.repaint();

        livePanel.repaint();
        display.repaint(); //main window shows the same partially-drawn frame
        if (s.ppuRefreshed) {
            previewPanel.repaint();
            nametablePanel.repaint();
        }
    }

    //-------------------------------------------------------------------------
    // Per-step data handed from the trace thread to the EDT
    //-------------------------------------------------------------------------

    private static final class TraceStep {
        int index;
        long cpuCycle;
        int ppuCycle, scanline;
        String logLine;
        String instrTitle = "-", instrDisasm = "-";
        String what = "";
        List<String> details = new ArrayList<>();
        int pcHighlight = -1, instrStart = -1, instrLen = 0;
        int pc;
        int[] ramReads = new int[0], ramWrites = new int[0];
        boolean instrComplete, ppuRefreshed;
        String regsText, banksText;
    }

    //-------------------------------------------------------------------------
    // The narrator: turns bus events into English, one cycle at a time
    //-------------------------------------------------------------------------

    private static final class Access {
        final int addr, value; final boolean write, dma;
        Access(int addr, int value, boolean write, boolean dma) { this.addr = addr; this.value = value; this.write = write; this.dma = dma; }
    }

    //Everything known about the instruction (or interrupt / DMA pseudo-instruction) in flight.
    private static final class InstrCtx {
        String name;
        CPU.AddrMode mode;
        CPU.OpType type;
        boolean official;
        int startPc, opcode;
        int operandCount, operandsRead;
        final int[] operands = new int[2];
        int cycles;           //1 = the opcode fetch cycle
        boolean ppuTouched;
        boolean isInterrupt, isDma;
        int rmwWrites;        //for RMW: 0 = none yet, 1 = dummy write-back done
        int pulls;            //stack pulls seen so far
        int dmaBytes;         //OAM DMA bytes written
    }

    private final class Tracer implements CPU.TraceListener {
        private final List<Access> accesses = new ArrayList<>(4);
        private boolean opcodeFetched;
        private int fetchPc, fetchOpcode;
        private boolean interruptStarted, interruptNmi;

        //Pre-cycle snapshot
        private int pA, pX, pY, pSP, pPC, pP, pV, pT, pOamAddr, pCtrl, pMask;
        private boolean pW, pDma, pOamDma;
        private int[] pPrg, pChr;
        private Cartridge.MirrorMode pMirror;

        private InstrCtx ctx;
        private int currentAddress = 0;
        private int lastOamDmaPage = 0;

        @Override public void onOpcodeFetch(int pc, int opcode) { opcodeFetched = true; fetchPc = pc; fetchOpcode = opcode; }
        @Override public void onInterruptStart(boolean nmi) { interruptStarted = true; interruptNmi = nmi; }
        @Override public void onBusRead(int addr, int value, boolean dma) { accesses.add(new Access(addr, value, false, dma)); }
        @Override public void onBusWrite(int addr, int value, boolean dma) { accesses.add(new Access(addr, value, true, dma)); }

        void beginCycle() {
            accesses.clear();
            opcodeFetched = false;
            interruptStarted = false;
            pA = cpu.a; pX = cpu.x; pY = cpu.y; pSP = cpu.sp; pPC = cpu.pc; pP = cpu.status;
            pV = ppu.debugGetV(); pT = ppu.debugGetT(); pW = ppu.debugGetWriteToggle();
            pOamAddr = ppu.oamaddr; pCtrl = ppu.ppuctrl; pMask = ppu.ppumask;
            pDma = cpu.isDmaActive();
            pOamDma = cpu.isOamDmaActive();
            Cartridge cart = bus.getCartridge();
            if (cart != null) { pPrg = cart.debugPrgBanks(); pChr = cart.debugChrBanks(); pMirror = cart.getMirrorMode(); }
        }

        TraceStep endCycle(int index, boolean frameDone) {
            TraceStep s = new TraceStep();
            s.index = index;
            s.cpuCycle = cpu.totalCycles;
            s.ppuCycle = ppu.cycle;
            s.scanline = ppu.scanline;
            s.pc = cpu.pc;

            List<Integer> ramReads = new ArrayList<>(), ramWrites = new ArrayList<>();
            StringBuilder what = new StringBuilder();

            //1. Instruction / interrupt / DMA context for this cycle
            if (interruptStarted) {
                ctx = new InstrCtx();
                ctx.isInterrupt = true;
                ctx.name = interruptNmi ? "NMI" : "IRQ";
                ctx.startPc = pPC;
                ctx.cycles = 1;
                what.append(interruptNmi
                        ? "NMI taken (VBlank): interrupt sequence begins - PC/status will be pushed, vector read from $FFFA/$FFFB"
                        : "IRQ taken: interrupt sequence begins - PC/status will be pushed, vector read from $FFFE/$FFFF");
            } else if (opcodeFetched) {
                ctx = new InstrCtx();
                CPU.Opcode op = cpu.lookupTable[fetchOpcode];
                ctx.name = op.name; ctx.mode = op.mode; ctx.type = op.type; ctx.official = op.isOfficial;
                ctx.startPc = fetchPc; ctx.opcode = fetchOpcode;
                ctx.operandCount = operandCountFor(op);
                ctx.cycles = 1;
                s.pcHighlight = fetchPc;
                what.append(String.format("Fetch opcode $%02X from $%04X -> %s %s%s", fetchOpcode, fetchPc, op.name, modeName(op.mode),
                        op.isOfficial ? "" : " (unofficial)"));
            } else if (ctx != null) {
                ctx.cycles++;
            } else if (pDma || cpu.isDmaActive()) {
                //Between instructions with the bus owned by a DMA: give it its own context.
                ctx = new InstrCtx();
                ctx.isDma = true;
                ctx.name = pOamDma || cpu.isOamDmaActive() ? "OAM DMA" : "DMC DMA";
                ctx.startPc = pPC;
                ctx.cycles = 1;
            }

            //2. Bus accesses this cycle
            for (Access a : accesses) {
                if (opcodeFetched && !a.write && !a.dma && a.addr == fetchPc && accesses.indexOf(a) == 0) continue; //the fetch itself
                if (a.write) {
                    if (a.addr < 0x2000) ramWrites.add(a.addr & 0x7FF);
                    if (what.length() > 0) what.append(" | ");
                    what.append(describeWrite(a, s.details));
                } else {
                    if (a.addr < 0x2000) ramReads.add(a.addr & 0x7FF);
                    if (what.length() > 0) what.append(" | ");
                    what.append(describeRead(a, s, s.details));
                }
            }
            if (accesses.isEmpty() && what.length() == 0) what.append("Internal cycle (no bus access)");

            //3. Register changes caused by this cycle
            if (cpu.a != pA) s.details.add(String.format("A: $%02X -> $%02X", pA, cpu.a));
            if (cpu.x != pX) s.details.add(String.format("X: $%02X -> $%02X", pX, cpu.x));
            if (cpu.y != pY) s.details.add(String.format("Y: $%02X -> $%02X", pY, cpu.y));
            if (cpu.sp != pSP) s.details.add(String.format("SP: $%02X -> $%02X", pSP, cpu.sp));
            if (cpu.status != pP) s.details.add("Flags: " + flagDiff(pP, cpu.status));

            //4. Instruction completion
            boolean complete = false;
            if (ctx != null) {
                if (ctx.isDma) complete = !cpu.isDmaActive();
                else complete = cpu.isAtInstructionBoundary();
            }
            if (complete) {
                s.instrComplete = true;
                if (ctx.isDma) {
                    s.details.add(ctx.name + " finished (" + ctx.cycles + " cycles)");
                    ctx.ppuTouched = true;
                } else if (ctx.isInterrupt) {
                    s.details.add(String.format("%s sequence complete - now executing handler at $%04X", ctx.name, cpu.pc));
                } else {
                    int expected = (ctx.startPc + 1 + ctx.operandCount) & 0xFFFF;
                    if (ctx.mode == CPU.AddrMode.REL) {
                        if (cpu.pc == expected) s.details.add("Branch NOT taken - falls through to $" + hex4(cpu.pc));
                        else s.details.add("Branch taken -> PC = $" + hex4(cpu.pc));
                    } else if (cpu.pc != expected) {
                        s.details.add(String.format("PC -> $%04X (%s)", cpu.pc, flowWord(ctx.name)));
                    }
                    s.details.add(String.format("%s complete (%d cycles)", disasm(ctx), ctx.cycles));
                }
            }

            //5. Bank changes (MMC3 writes) - also force a PPU refresh when CHR moved
            Cartridge cart = bus.getCartridge();
            boolean banksChanged = false;
            if (cart != null && pPrg != null) {
                int[] prg = cart.debugPrgBanks(), chr = cart.debugChrBanks();
                for (int i = 0; i < 4; i++) if (prg[i] != pPrg[i]) { banksChanged = true; s.details.add(String.format("PRG $%04X-$%04X now bank %d (was %d)", 0x8000 + i * 0x2000, 0x9FFF + i * 0x2000, prg[i], pPrg[i])); }
                for (int i = 0; i < 8; i++) if (chr[i] != pChr[i]) { banksChanged = true; if (ctx != null) ctx.ppuTouched = true; s.details.add(String.format("CHR $%04X now 1KB bank %d (was %d)", i * 0x400, chr[i], pChr[i])); }
                if (cart.getMirrorMode() != pMirror) { banksChanged = true; if (ctx != null) ctx.ppuTouched = true; s.details.add("Mirroring now " + cart.getMirrorMode()); }
            }
            if (banksChanged || index == 1) s.banksText = buildBanksText();

            //6. PPU views. The full-frame screen is re-rendered after every instruction;
            //the nametable image (the expensive part) only when something PPU-side changed.
            if ((complete && ctx.ppuTouched) || index == 1 || frameDone) renderNametables();
            if (complete || index == 1 || frameDone) {
                renderPreview();
                s.ppuRefreshed = true;
            }

            //7. Presentation
            if (ctx != null) {
                if (ctx.isInterrupt) { s.instrTitle = ctx.name + " (hardware interrupt)"; s.instrDisasm = "7-cycle interrupt sequence"; }
                else if (ctx.isDma) { s.instrTitle = ctx.name; s.instrDisasm = ctx.name.startsWith("OAM") ? String.format("copy $%02X00-$%02XFF -> OAM", lastOamDmaPage, lastOamDmaPage) : "sample fetch (CPU halted)"; }
                else {
                    s.instrTitle = ctx.name + " " + modeName(ctx.mode) + (ctx.official ? "" : "  [unofficial]");
                    s.instrDisasm = bytesSoFar(ctx) + "    " + disasm(ctx);
                    s.instrStart = ctx.startPc; s.instrLen = 1 + ctx.operandCount;
                }
            }
            s.what = what.toString();
            s.details.add(0, String.format("Current address: $%04X", currentAddress));
            s.regsText = buildRegsText(currentAddress, pPC);
            s.ramReads = toArray(ramReads);
            s.ramWrites = toArray(ramWrites);
            s.logLine = String.format("%6d %8d %3d/%3d  %s", index, s.cpuCycle, s.scanline, s.ppuCycle, s.what);
            if (complete) ctx = null;
            if (frameDone) s.details.add("=== VBlank start: frame complete ===");
            return s;
        }

        //--- reads ----------------------------------------------------------------

        private String describeRead(Access a, TraceStep s, List<String> details) {
            int addr = a.addr, v = a.value;
            if (a.dma) {
                if (pOamDma || cpu.isOamDmaActive()) { currentAddress = addr; return String.format("OAM DMA: read $%02X from $%04X (byte %d of 256)", v, addr, addr & 0xFF); }
                currentAddress = addr;
                return String.format("DMC DMA: fetched sample byte $%02X from $%04X", v, addr);
            }
            if (ctx == null) return String.format("Read $%02X from $%04X%s (instruction already in progress when the trace started)", v, addr, regionLabel(addr));
            if (ctx.isDma || (pDma && !opcodeFetched)) {
                return String.format("CPU halted for DMA: dummy read $%04X (bus shows $%02X)%s", addr, v, addr == pPC ? " - next opcode address" : "");
            }
            if (ctx.isInterrupt) {
                if (addr >= 0xFFFA) {
                    boolean lo = (addr & 1) == 0;
                    if (lo) currentAddress = (currentAddress & 0xFF00) | v; else currentAddress = (v << 8) | (currentAddress & 0xFF);
                    s.pcHighlight = addr;
                    return String.format("Read vector %s byte $%02X from $%04X%s", lo ? "low" : "high", v, addr, lo ? "" : " -> handler at $" + hex4((v << 8) | (currentAddress & 0xFF)));
                }
                return String.format("Interrupt: dummy read $%04X (instruction fetch suppressed)", addr);
            }
            //Operand byte from the instruction stream?
            if (ctx.operandsRead < ctx.operandCount && addr == ((ctx.startPc + 1 + ctx.operandsRead) & 0xFFFF)) {
                ctx.operands[ctx.operandsRead++] = v;
                s.pcHighlight = addr;
                return describeOperand(v, ctx.operandsRead, details);
            }
            String region = regionLabel(addr);
            switch (ctx.mode) {
                case IMP: case ACC:
                    if (ctx.cycles == 2 && addr == pPC) {
                        if ("BRK".equals(ctx.name)) return String.format("Read BRK padding byte $%02X (discarded, PC skips it)", v);
                        return String.format("Dummy read of next byte $%02X at $%04X (internal operation cycle, PC not advanced)", v, addr);
                    }
                    break;
                case ZPX: case ZPY:
                    if (ctx.cycles == 3) {
                        int eff = (ctx.operands[0] + (ctx.mode == CPU.AddrMode.ZPX ? cpu.x : cpu.y)) & 0xFF;
                        currentAddress = eff;
                        return String.format("Dummy read $%04X while adding %s -> effective address $%04X (wraps in zero page)", addr, ctx.mode == CPU.AddrMode.ZPX ? "X" : "Y", eff);
                    }
                    break;
                case IZX:
                    if (ctx.cycles == 3) { currentAddress = (ctx.operands[0] + cpu.x) & 0xFF; return String.format("Dummy read $%04X while adding X -> pointer at $%04X", addr, currentAddress); }
                    if (ctx.cycles == 4) { currentAddress = (currentAddress & 0xFF00) | v; return String.format("Read pointer low byte $%02X from $%04X -> address $%04X", v, addr, currentAddress); }
                    if (ctx.cycles == 5) { currentAddress = (v << 8) | (currentAddress & 0xFF); return String.format("Read pointer high byte $%02X from $%04X -> effective address $%04X", v, addr, currentAddress); }
                    break;
                case IZY:
                    if (ctx.cycles == 3) { currentAddress = (currentAddress & 0xFF00) | v; return String.format("Read pointer low byte $%02X from $%04X", v, addr); }
                    if (ctx.cycles == 4) {
                        int base = (v << 8) | (currentAddress & 0xFF);
                        currentAddress = (base + cpu.y) & 0xFFFF;
                        return String.format("Read pointer high byte $%02X from $%04X -> base $%04X + Y($%02X) = $%04X%s", v, addr, base, cpu.y, currentAddress,
                                ((base & 0xFF00) != (currentAddress & 0xFF00)) ? " (page crossed)" : "");
                    }
                    //READ-type only spends this cycle on a page cross; WRITE/RMW always do.
                    if (ctx.cycles == 5 && (ctx.type != CPU.OpType.READ || addr != currentAddress)) return String.format("Dummy read $%04X (%s)", addr, addr != currentAddress ? "page-cross fix-up: high byte not yet corrected" : "pre-write cycle, address already correct");
                    break;
                case ABX: case ABY:
                    if (ctx.cycles == 4 && (ctx.type != CPU.OpType.READ || addr != currentAddress)) return String.format("Dummy read $%04X (%s)", addr, addr != currentAddress ? "page-cross fix-up: high byte not yet corrected for the " + (ctx.mode == CPU.AddrMode.ABX ? "X" : "Y") + " index" : "pre-write cycle, address already correct");
                    break;
                case IND:
                    if (ctx.cycles == 4) { currentAddress = (currentAddress & 0xFF00) | v; return String.format("Read jump target low byte $%02X from $%04X", v, addr); }
                    if (ctx.cycles == 5) { currentAddress = (v << 8) | (currentAddress & 0xFF); return String.format("Read jump target high byte $%02X from $%04X -> JMP to $%04X%s", v, addr, currentAddress, (addr & 0xFF) == 0 ? " (page-wrap bug: high byte read from $xx00)" : ""); }
                    break;
                case REL:
                    if (ctx.cycles == 3) return String.format("Branch taken: dummy read $%04X while adding offset", addr);
                    if (ctx.cycles == 4) return String.format("Page crossed: extra fix-up cycle, dummy read $%04X", addr);
                    break;
                default: break;
            }
            //Stack / flow-control reads
            if (addr >= 0x0100 && addr <= 0x01FF && !ctx.official == false && isPullOp(ctx.name)) {
                if (ctx.cycles == 3) return String.format("Stack: dummy read $%04X (SP increments next)", addr);
                ctx.pulls++;
                String whatPulled = pullName(ctx.name, ctx.pulls);
                return String.format("Pull %s $%02X from stack $%04X", whatPulled, v, addr);
            }
            if ("JSR".equals(ctx.name) && ctx.cycles == 3) return String.format("JSR internal cycle: dummy read stack $%04X", addr);
            if ("RTS".equals(ctx.name) && ctx.cycles == 6) return String.format("Dummy read at return address $%04X (PC will be incremented to $%04X)", addr, (addr + 1) & 0xFFFF);
            if (addr == pPC && ctx.cycles == 2) return String.format("Dummy read of next byte $%02X at $%04X (internal cycle)", v, addr);
            if (ctx.type == CPU.OpType.RMW && ctx.rmwWrites == 0) { currentAddress = addr; return String.format("Read old value $%02X from $%04X%s (read-modify-write)", v, addr, region); }
            if (ctx.mode == CPU.AddrMode.IMP || ctx.mode == CPU.AddrMode.ACC) return String.format("Dummy read $%04X -> $%02X", addr, v);
            currentAddress = addr;
            describeRegisterRead(addr, v, details);
            return String.format("Read $%02X from $%04X%s", v, addr, region);
        }

        private String describeOperand(int v, int n, List<String> details) {
            switch (ctx.mode) {
                case IMM: return String.format("Read immediate operand #$%02X", v);
                case ZP0: currentAddress = v; return String.format("Read zero-page address $%02X -> address = $%04X", v, v);
                case ZPX: currentAddress = v; return String.format("Read zero-page base $%02X -> address = $%04X (X will be added)", v, v);
                case ZPY: currentAddress = v; return String.format("Read zero-page base $%02X -> address = $%04X (Y will be added)", v, v);
                case IZX: currentAddress = v; return String.format("Read zero-page pointer base $%02X (16-bit address lives at ($%02X + X))", v, v);
                case IZY: currentAddress = v; return String.format("Read zero-page pointer $%02X (16-bit address lives at $%04X, Y added after)", v, v);
                case REL: {
                    int target = (ctx.startPc + 2 + (byte) v) & 0xFFFF;
                    currentAddress = target;
                    return String.format("Read branch offset $%02X (%+d) -> target $%04X", v, (byte) v, target);
                }
                case IMP: //BRK padding byte
                    return String.format("Read BRK padding byte $%02X (discarded, PC skips it)", v);
                case ABS: case ABX: case ABY: case IND: {
                    String idx = ctx.mode == CPU.AddrMode.ABX ? " (X will be added)" : ctx.mode == CPU.AddrMode.ABY ? " (Y will be added)" : ctx.mode == CPU.AddrMode.IND ? " (pointer)" : "";
                    if (n == 1) {
                        currentAddress = (currentAddress & 0xFF00) | v;
                        return String.format("Read address low byte $%02X -> address = $%04X", v, currentAddress);
                    }
                    currentAddress = (v << 8) | (currentAddress & 0xFF);
                    String extra = "";
                    if (ctx.mode == CPU.AddrMode.ABX || ctx.mode == CPU.AddrMode.ABY) {
                        int index = ctx.mode == CPU.AddrMode.ABX ? cpu.x : cpu.y;
                        int eff = (currentAddress + index) & 0xFFFF;
                        extra = String.format(" + %s($%02X) = $%04X%s", ctx.mode == CPU.AddrMode.ABX ? "X" : "Y", index, eff, ((eff & 0xFF00) != (currentAddress & 0xFF00)) ? " (page crossed)" : "");
                        currentAddress = eff;
                        return String.format("Read address high byte $%02X -> address = $%04X%s", v, (v << 8) | (ctx.operands[0]), extra);
                    }
                    return String.format("Read address high byte $%02X -> address = $%04X%s", v, currentAddress, idx);
                }
                default: return String.format("Read operand byte $%02X", v);
            }
        }

        private void describeRegisterRead(int addr, int v, List<String> details) {
            if (addr >= 0x2000 && addr <= 0x3FFF) {
                switch (addr & 7) {
                    case 2: details.add(String.format("PPUSTATUS: VBlank=%d Sprite0Hit=%d Overflow=%d (low 5 bits = open bus). Side effect: VBlank flag cleared, $2005/$2006 write toggle reset", (v >> 7) & 1, (v >> 6) & 1, (v >> 5) & 1)); break;
                    case 4: details.add(String.format("OAMDATA: OAM[$%02X] = $%02X", pOamAddr, v)); break;
                    case 7: details.add(String.format("PPUDATA: returned read buffer; buffer refilled from VRAM $%04X, VRAM address += %d -> $%04X", pV & 0x3FFF, (pCtrl & 0x04) != 0 ? 32 : 1, ppu.debugGetV() & 0x3FFF)); break;
                    default: details.add("Write-only PPU register: read returns PPU open bus"); break;
                }
            } else if (addr == 0x4016 || addr == 0x4017) {
                details.add(String.format("Controller %d: bit0 = %d (buttons shift out A,B,Select,Start,Up,Down,Left,Right)", addr - 0x4015, v & 1));
            } else if (addr == 0x4015) {
                details.add(String.format("APU status: DMC IRQ=%d FrameIRQ=%d DMC=%d Noise=%d Tri=%d P2=%d P1=%d (reading clears frame IRQ)", (v >> 7) & 1, (v >> 6) & 1, (v >> 4) & 1, (v >> 3) & 1, (v >> 2) & 1, (v >> 1) & 1, v & 1));
            }
        }

        //--- writes ---------------------------------------------------------------

        private String describeWrite(Access a, List<String> details) {
            int addr = a.addr, v = a.value;
            if (ctx != null && (a.dma || ctx.isDma)) {
                ctx.ppuTouched = true;
                if (ctx.isDma) ctx.dmaBytes++;
                return String.format("OAM DMA: write $%02X -> OAM[$%02X] (sprite %d %s)", v, pOamAddr, pOamAddr >> 2, oamFieldName(pOamAddr & 3));
            }
            if (ctx != null && ctx.isInterrupt) {
                int n = ctx.cycles; //3,4,5 = PCH, PCL, P
                String whatPushed = n == 3 ? "PC high byte" : n == 4 ? "PC low byte" : "status (B clear)";
                return String.format("Push %s $%02X -> stack $%04X", whatPushed, v, addr);
            }
            if (ctx != null && addr >= 0x0100 && addr <= 0x01FF && isPushOp(ctx.name)) {
                String whatPushed;
                switch (ctx.name) {
                    case "PHA": whatPushed = "A"; break;
                    case "PHP": whatPushed = "status (B set)"; break;
                    case "JSR": whatPushed = ctx.cycles == 4 ? "return address high byte" : "return address low byte"; break;
                    case "BRK": whatPushed = ctx.cycles == 3 ? "PC high byte" : ctx.cycles == 4 ? "PC low byte" : "status (B set)"; break;
                    default: whatPushed = "byte"; break;
                }
                return String.format("Push %s $%02X -> stack $%04X", whatPushed, v, addr);
            }
            currentAddress = addr;
            String region = regionLabel(addr);
            if (ctx == null) { noteWriteEffects(addr, v, details); return String.format("Write $%02X -> $%04X%s (instruction already in progress when the trace started)", v, addr, region); }
            if (ctx.type == CPU.OpType.RMW) {
                ctx.rmwWrites++;
                if (ctx.rmwWrites == 1) { noteWriteEffects(addr, v, details); return String.format("Dummy write-back of old value $%02X -> $%04X%s (RMW quirk - this write really happens)", v, addr, region); }
                noteWriteEffects(addr, v, details);
                return String.format("Write result $%02X -> $%04X%s", v, addr, region);
            }
            noteWriteEffects(addr, v, details);
            return String.format("Write $%02X -> $%04X%s", v, addr, region);
        }

        private void noteWriteEffects(int addr, int v, List<String> details) {
            if (addr >= 0x2000 && addr <= 0x3FFF) {
                if (ctx != null) ctx.ppuTouched = true;
                switch (addr & 7) {
                    case 0:
                        details.add(String.format("PPUCTRL: nametable $%04X, VRAM inc +%d, sprite table $%04X, BG table $%04X, sprites %s, NMI %s",
                                0x2000 + (v & 3) * 0x400, (v & 4) != 0 ? 32 : 1, (v & 8) != 0 ? 0x1000 : 0, (v & 0x10) != 0 ? 0x1000 : 0, (v & 0x20) != 0 ? "8x16" : "8x8", (v & 0x80) != 0 ? "enabled" : "disabled"));
                        break;
                    case 1:
                        details.add(String.format("PPUMASK: greyscale=%d bgLeft8=%d sprLeft8=%d BG %s, sprites %s, emphasis %s%s%s (takes effect a few dots later)",
                                v & 1, (v >> 1) & 1, (v >> 2) & 1, (v & 8) != 0 ? "ON" : "off", (v & 0x10) != 0 ? "ON" : "off", (v & 0x20) != 0 ? "R" : "", (v & 0x40) != 0 ? "G" : "", (v & 0x80) != 0 ? "B" : ""));
                        break;
                    case 3: details.add(String.format("OAMADDR = $%02X", v)); break;
                    case 4: details.add(String.format("OAMDATA: OAM[$%02X] = $%02X (sprite %d %s), OAMADDR -> $%02X", pOamAddr, v, pOamAddr >> 2, oamFieldName(pOamAddr & 3), ppu.oamaddr)); break;
                    case 5:
                        if (!pW) details.add(String.format("PPUSCROLL 1st write: X scroll = %d (coarse X %d, fine X %d)", v, v >> 3, v & 7));
                        else details.add(String.format("PPUSCROLL 2nd write: Y scroll = %d (coarse Y %d, fine Y %d) -> t = $%04X", v, v >> 3, v & 7, ppu.debugGetT()));
                        break;
                    case 6:
                        if (!pW) details.add(String.format("PPUADDR 1st write (high byte): t = $%04X", ppu.debugGetT()));
                        else details.add(String.format("PPUADDR 2nd write (low byte): VRAM address v = $%04X %s", ppu.debugGetV() & 0x3FFF, vramDescription(ppu.debugGetV() & 0x3FFF)));
                        break;
                    case 7:
                        details.add(String.format("PPUDATA: wrote $%02X to VRAM $%04X %s; address += %d -> $%04X", v, pV & 0x3FFF, vramDescription(pV & 0x3FFF), (pCtrl & 4) != 0 ? 32 : 1, ppu.debugGetV() & 0x3FFF));
                        break;
                    default: break;
                }
            } else if (addr == 0x4014) {
                if (ctx != null) ctx.ppuTouched = true;
                lastOamDmaPage = v;
                details.add(String.format("OAMDMA: copies $%02X00-$%02XFF into OAM; CPU halts for 513/514 cycles", v, v));
            } else if (addr == 0x4016) {
                details.add((v & 1) != 0 ? "Controller strobe HIGH: shift registers keep reloading from the buttons" : "Controller strobe LOW: button states latched, reads will now shift out bits");
            } else if (addr == 0x4017) {
                details.add(String.format("APU frame counter: %s-step mode, IRQ %s", (v & 0x80) != 0 ? "5" : "4", (v & 0x40) != 0 ? "inhibited" : "allowed"));
            } else if (addr == 0x4015) {
                details.add(String.format("APU enable: P1=%d P2=%d Tri=%d Noise=%d DMC=%d", v & 1, (v >> 1) & 1, (v >> 2) & 1, (v >> 3) & 1, (v >> 4) & 1));
            } else if (addr >= 0x4000 && addr <= 0x4013) {
                details.add(apuRegName(addr));
            } else if (addr >= 0x4020) {
                //Cartridge space: the board explains its own registers (and knows whether
                //it has PRG RAM behind $6000-$7FFF)
                Cartridge cart = bus.getCartridge();
                if (cart == null) {
                    details.add("No cartridge loaded - write goes nowhere");
                } else {
                    String d = cart.describeWrite(addr, v);
                    if (d != null) details.add(d);
                    else if (addr >= 0x6000 && addr <= 0x7FFF && !cart.hasPrgRam()) details.add("No PRG RAM on this board - write goes nowhere");
                }
            }
        }
    }

    //-------------------------------------------------------------------------
    // Text helpers
    //-------------------------------------------------------------------------

    private static int operandCountFor(CPU.Opcode op) {
        if ("BRK".equals(op.name)) return 1; //padding byte is read and skipped
        switch (op.mode) {
            case IMP: case ACC: return 0;
            case ABS: case ABX: case ABY: case IND: return 2;
            default: return 1;
        }
    }

    private static String modeName(CPU.AddrMode mode) {
        switch (mode) {
            case IMP: return "implied";
            case ACC: return "accumulator";
            case IMM: return "immediate";
            case ZP0: return "zero page";
            case ZPX: return "zero page,X";
            case ZPY: return "zero page,Y";
            case REL: return "relative";
            case ABS: return "absolute";
            case ABX: return "absolute,X";
            case ABY: return "absolute,Y";
            case IND: return "indirect";
            case IZX: return "(indirect,X)";
            case IZY: return "(indirect),Y";
            default: return mode.toString();
        }
    }

    private static String disasm(InstrCtx c) {
        if (c.isInterrupt || c.isDma) return c.name;
        int b1 = c.operands[0], b2 = c.operands[1];
        boolean have1 = c.operandsRead >= 1, have2 = c.operandsRead >= 2;
        String lo = have1 ? String.format("%02X", b1) : "??";
        String hi = have2 ? String.format("%02X", b2) : "??";
        String operand;
        switch (c.mode) {
            case IMM: operand = "#$" + lo; break;
            case ZP0: operand = "$" + lo; break;
            case ZPX: operand = "$" + lo + ",X"; break;
            case ZPY: operand = "$" + lo + ",Y"; break;
            case ABS: operand = "$" + hi + lo; break;
            case ABX: operand = "$" + hi + lo + ",X"; break;
            case ABY: operand = "$" + hi + lo + ",Y"; break;
            case IND: operand = "($" + hi + lo + ")"; break;
            case IZX: operand = "($" + lo + ",X)"; break;
            case IZY: operand = "($" + lo + "),Y"; break;
            case REL: operand = have1 ? String.format("$%04X", (c.startPc + 2 + (byte) b1) & 0xFFFF) : "$????"; break;
            case ACC: operand = "A"; break;
            default: operand = ""; break;
        }
        return (c.name + " " + operand).trim();
    }

    private static String bytesSoFar(InstrCtx c) {
        StringBuilder sb = new StringBuilder(String.format("%02X", c.opcode));
        for (int i = 0; i < c.operandCount; i++) sb.append(i < c.operandsRead ? String.format(" %02X", c.operands[i]) : " ??");
        return sb.toString();
    }

    private static String flowWord(String name) {
        switch (name) {
            case "JMP": return "jump";
            case "JSR": return "subroutine call";
            case "RTS": return "return from subroutine";
            case "RTI": return "return from interrupt";
            case "BRK": return "software interrupt";
            default: return "control transfer";
        }
    }

    private static boolean isPullOp(String n) { return n.equals("PLA") || n.equals("PLP") || n.equals("RTS") || n.equals("RTI"); }
    private static boolean isPushOp(String n) { return n.equals("PHA") || n.equals("PHP") || n.equals("JSR") || n.equals("BRK"); }

    private static String pullName(String op, int nth) {
        switch (op) {
            case "PLA": return "A";
            case "PLP": return "status";
            case "RTS": return nth == 1 ? "return address low byte" : "return address high byte";
            case "RTI": return nth == 1 ? "status" : nth == 2 ? "PC low byte" : "PC high byte";
            default: return "byte";
        }
    }

    private static String oamFieldName(int field) {
        switch (field) { case 0: return "Y"; case 1: return "tile"; case 2: return "attributes"; default: return "X"; }
    }


    private static String apuRegName(int addr) {
        String ch = addr < 0x4004 ? "Pulse 1" : addr < 0x4008 ? "Pulse 2" : addr < 0x400C ? "Triangle" : addr < 0x4010 ? "Noise" : "DMC";
        String[] pulse = {"duty/envelope", "sweep", "timer low", "length/timer high"};
        String[] tri = {"linear counter", "(unused)", "timer low", "length/timer high"};
        String[] noise = {"envelope", "(unused)", "period/mode", "length"};
        String[] dmc = {"flags/rate", "direct load", "sample address", "sample length"};
        String[] names = addr < 0x4008 ? pulse : addr < 0x400C ? tri : addr < 0x4010 ? noise : dmc;
        return "APU " + ch + " " + names[addr & 3];
    }

    private static String regionLabel(int addr) {
        if (addr < 0x0100) return " (zero page)";
        if (addr < 0x0200) return " (stack page)";
        if (addr < 0x0800) return " (RAM)";
        if (addr < 0x2000) return String.format(" (RAM mirror of $%04X)", addr & 0x7FF);
        if (addr < 0x4000) {
            String[] n = {"PPUCTRL", "PPUMASK", "PPUSTATUS", "OAMADDR", "OAMDATA", "PPUSCROLL", "PPUADDR", "PPUDATA"};
            return " (" + n[addr & 7] + ")";
        }
        if (addr == 0x4014) return " (OAMDMA)";
        if (addr == 0x4015) return " (APU status)";
        if (addr == 0x4016) return " (controller 1 / strobe)";
        if (addr == 0x4017) return " (controller 2 / frame counter)";
        if (addr < 0x4018) return " (" + apuRegName(addr) + ")";
        if (addr < 0x6000) return " (unmapped / open bus)";
        if (addr < 0x8000) return " (PRG RAM)";
        return " (PRG ROM)";
    }

    private static String vramDescription(int v) {
        if (v < 0x2000) return String.format("[CHR pattern table %d, tile $%02X row %d plane %d]", v >> 12, (v >> 4) & 0xFF, v & 7, (v >> 3) & 1);
        if (v < 0x3F00) {
            int nt = (v >> 10) & 3, off = v & 0x3FF;
            if (off >= 0x3C0) return String.format("[nametable %d attribute byte %d (tiles %d-%d, %d-%d)]", nt, off - 0x3C0, ((off - 0x3C0) & 7) * 4, ((off - 0x3C0) & 7) * 4 + 3, ((off - 0x3C0) >> 3) * 4, ((off - 0x3C0) >> 3) * 4 + 3);
            return String.format("[nametable %d tile x=%d y=%d]", nt, off & 31, off >> 5);
        }
        int p = v & 0x1F;
        return String.format("[palette RAM $%02X: %s palette %d color %d]", p, p < 0x10 ? "BG" : "sprite", (p & 0x0F) >> 2, p & 3);
    }

    private static String flagDiff(int before, int after) {
        String names = "NV-BDIZC";
        StringBuilder sb = new StringBuilder();
        for (int i = 7; i >= 0; i--) {
            int bit = 1 << i;
            if ((before & bit) != (after & bit)) sb.append(names.charAt(7 - i)).append((after & bit) != 0 ? "=1 " : "=0 ");
        }
        return sb.toString().trim();
    }

    private static String flagString(int p) {
        String names = "NV-BDIZC";
        StringBuilder sb = new StringBuilder();
        for (int i = 7; i >= 0; i--) sb.append((p & (1 << i)) != 0 ? names.charAt(7 - i) : Character.toLowerCase(names.charAt(7 - i)));
        return sb.toString();
    }

    private static String hex4(int v) { return String.format("%04X", v & 0xFFFF); }

    private static int[] toArray(List<Integer> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i);
        return out;
    }

    //Snapshot text of the register file. currentAddress < 0 hides that line.
    private String buildRegsText(int currentAddress, int pcShown) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("A  = $%02X    X  = $%02X    Y  = $%02X%n", cpu.a, cpu.x, cpu.y));
        sb.append(String.format("SP = $%02X    PC = $%04X%n", cpu.sp, cpu.pc));
        sb.append(String.format("P  = $%02X    %s%n", cpu.status, flagString(cpu.status)));
        if (currentAddress >= 0) sb.append(String.format("Current address: $%04X%n", currentAddress));
        sb.append(String.format("CPU cycle: %d    PPU: scanline %d, dot %d%n", cpu.totalCycles, ppu.scanline, ppu.cycle));
        sb.append(String.format("PPUCTRL $%02X  PPUMASK $%02X  PPUSTATUS $%02X  OAMADDR $%02X%n", ppu.ppuctrl, ppu.ppumask, ppu.ppustatus, ppu.oamaddr));
        sb.append(String.format("VRAM v=$%04X  t=$%04X  fineX=%d  w=%d   NMI=%s  IRQ=%s%n", ppu.debugGetV(), ppu.debugGetT(), ppu.debugGetFineX(), ppu.debugGetWriteToggle() ? 1 : 0,
                (ppu.ppuctrl & 0x80) != 0 ? "on" : "off", (cpu.status & CPU.I) != 0 ? "masked" : "allowed"));
        sb.append(String.format("Stack ($01%02X..$01FF):", (cpu.sp + 1) & 0xFF));
        int count = 0;
        for (int a = (cpu.sp + 1) & 0xFF; a <= 0xFF && count < 16; a++, count++) sb.append(String.format(" %02X", bus.debugRead(0x0100 + a) & 0xFF));
        if (cpu.sp == 0xFF) sb.append(" (empty)");
        sb.append('\n');
        return sb.toString();
    }

    private String buildBanksText() {
        Cartridge cart = bus.getCartridge();
        if (cart == null) return "No cartridge loaded";
        StringBuilder sb = new StringBuilder();
        int[] prg = cart.debugPrgBanks(), chr = cart.debugChrBanks();
        String[] prgNote = cart.debugPrgNotes();
        sb.append(cart.describeHeader()).append('\n');
        for (int i = 0; i < 4; i++) {
            if (prg[i] < 0) sb.append(String.format("PRG $%04X-$%04X: open bus%s%n", 0x8000 + i * 0x2000, 0x9FFF + i * 0x2000, prgNote[i]));
            else sb.append(String.format("PRG $%04X-$%04X: 8KB bank %2d / %d%s%n", 0x8000 + i * 0x2000, 0x9FFF + i * 0x2000, prg[i], cart.getPrgBankCount8k(), prgNote[i]));
        }
        sb.append("CHR 1KB banks $0000..$1C00: ");
        for (int i = 0; i < 8; i++) sb.append(String.format("%d%s", chr[i], i < 7 ? ", " : ""));
        sb.append(String.format(" / %d%s%n", cart.getChrBankCount1k(), cart.hasChrRam() ? " (CHR RAM)" : ""));
        sb.append("Mirroring: ").append(cart.getMirrorMode()).append('\n');
        sb.append(cart.describeState()); //the board's own register dump
        return sb.toString();
    }

    //-------------------------------------------------------------------------
    // PPU renderers (nametables + "next frame" preview from current PPU memory)
    //-------------------------------------------------------------------------

    //All four nametables as the PPU currently sees them, into ntPixels/ntIndex.
    private void renderNametables() {
        int bgTableOffset = ((ppu.ppuctrl & 0x10) != 0) ? 0x1000 : 0x0000;
        int backdrop = PPU.NES_PALETTE[ppu.debugPpuRead(0x3F00) & 0x3F];
        int[][] bgPalette = new int[4][4];
        for (int g = 0; g < 4; g++) {
            bgPalette[g][0] = backdrop;
            for (int c = 1; c < 4; c++) bgPalette[g][c] = PPU.NES_PALETTE[ppu.debugPpuRead(0x3F00 + g * 4 + c) & 0x3F];
        }
        for (int nt = 0; nt < 4; nt++) {
            int ntBase = 0x2000 + nt * 0x400;
            int originX = (nt % 2) * 256, originY = (nt / 2) * 240;
            for (int ty = 0; ty < 30; ty++) {
                for (int tx = 0; tx < 32; tx++) {
                    int tileId = ppu.debugPpuRead(ntBase + ty * 32 + tx) & 0xFF;
                    int attr = ppu.debugPpuRead(ntBase + 0x3C0 + (ty / 4) * 8 + (tx / 4)) & 0xFF;
                    int shift = ((ty % 4) / 2) * 4 + ((tx % 4) / 2) * 2;
                    int group = (attr >> shift) & 3;
                    int tileOffset = bgTableOffset + tileId * 16;
                    for (int py = 0; py < 8; py++) {
                        int p0 = ppu.debugPpuRead(tileOffset + py) & 0xFF;
                        int p1 = ppu.debugPpuRead(tileOffset + py + 8) & 0xFF;
                        int rowBase = (originY + ty * 8 + py) * 512 + originX + tx * 8;
                        for (int px = 0; px < 8; px++) {
                            int val = (((p1 >> (7 - px)) & 1) << 1) | ((p0 >> (7 - px)) & 1);
                            ntPixels[rowBase + px] = bgPalette[group][val];
                            ntIndex[rowBase + px] = (byte) val;
                        }
                    }
                }
            }
        }
    }

    //Composites a 256x240 frame from the nametable image using the scroll staged in t/fineX
    //(what the next frame starts from), then overlays OAM sprites with priority/flips.
    //Mid-frame scroll splits are not modeled; the live screen shows the real raster.
    private void renderPreview() {
        int t = ppu.debugGetT();
        int scrollX = (((t & 0x0400) != 0) ? 256 : 0) + (t & 0x1F) * 8 + ppu.debugGetFineX();
        int scrollY = (((t & 0x0800) != 0) ? 240 : 0) + ((t >> 5) & 0x1F) * 8 + ((t >> 12) & 7);
        boolean showBg = (ppu.ppumask & 0x08) != 0, showSpr = (ppu.ppumask & 0x10) != 0;
        int backdrop = PPU.NES_PALETTE[ppu.debugPpuRead(0x3F00) & 0x3F];
        byte[] bgIdx = new byte[256 * 240];
        for (int y = 0; y < 240; y++) {
            //Prefer the scroll this line really rendered with (handles mid-frame splits);
            //fall back to the staged t scroll for lines the PPU has never drawn.
            int lineScrollX = scrollX, lineScrollY = scrollY;
            if (ppu.debugLineRendered[y]) { lineScrollX = ppu.debugLineScrollX[y]; lineScrollY = ppu.debugLineScrollY[y] - y; }
            int wy = ((lineScrollY + y) % 480 + 480) % 480;
            for (int x = 0; x < 256; x++) {
                int wx = (lineScrollX + x) & 0x1FF;
                int src = wy * 512 + wx;
                if (showBg) { previewPixels[y * 256 + x] = ntPixels[src]; bgIdx[y * 256 + x] = ntIndex[src]; }
                else previewPixels[y * 256 + x] = backdrop;
            }
        }
        if (!showSpr) return;
        boolean tall = (ppu.ppuctrl & 0x20) != 0;
        int sprTable = (ppu.ppuctrl & 0x08) != 0 ? 0x1000 : 0;
        int[][] sprPalette = new int[4][4];
        for (int g = 0; g < 4; g++) for (int c = 1; c < 4; c++) sprPalette[g][c] = PPU.NES_PALETTE[ppu.debugPpuRead(0x3F10 + g * 4 + c) & 0x3F];
        boolean[] drawn = new boolean[256 * 240];
        for (int i = 0; i < 64; i++) { //lower index = higher priority; drawn first, later ones can't overwrite
            int sy = (ppu.debugPeekOam(i * 4) & 0xFF) + 1;
            int tile = ppu.debugPeekOam(i * 4 + 1) & 0xFF;
            int attr = ppu.debugPeekOam(i * 4 + 2) & 0xFF;
            int sx = ppu.debugPeekOam(i * 4 + 3) & 0xFF;
            if (sy >= 0xF0) continue;
            int height = tall ? 16 : 8;
            boolean flipH = (attr & 0x40) != 0, flipV = (attr & 0x80) != 0, behind = (attr & 0x20) != 0;
            int pal = attr & 3;
            for (int row = 0; row < height; row++) {
                int y = sy + row;
                if (y >= 240) break;
                int r = flipV ? (height - 1 - row) : row;
                int tileAddr;
                if (tall) tileAddr = ((tile & 1) * 0x1000) + ((tile & 0xFE) + (r >= 8 ? 1 : 0)) * 16 + (r & 7);
                else tileAddr = sprTable + tile * 16 + r;
                int p0 = ppu.debugPpuRead(tileAddr) & 0xFF, p1 = ppu.debugPpuRead(tileAddr + 8) & 0xFF;
                for (int col = 0; col < 8; col++) {
                    int x = sx + col;
                    if (x >= 256) break;
                    int bit = flipH ? col : (7 - col);
                    int val = (((p1 >> bit) & 1) << 1) | ((p0 >> bit) & 1);
                    if (val == 0) continue;
                    int idx = y * 256 + x;
                    if (drawn[idx]) continue;
                    drawn[idx] = true;
                    if (behind && bgIdx[idx] != 0) continue;
                    previewPixels[idx] = sprPalette[pal][val];
                }
            }
        }
    }

    //-------------------------------------------------------------------------
    // Reusable widgets
    //-------------------------------------------------------------------------

    //Draws a BufferedImage scaled to a fixed size; null source = the live framebuffer.
    private final class ImagePanel extends JPanel {
        private final BufferedImage image;
        private final int w, h;
        ImagePanel(BufferedImage image, int w, int h) {
            this.image = image; this.w = w; this.h = h;
            setPreferredSize(new Dimension(w, h));
            setMinimumSize(new Dimension(w, h));
            setBackground(Color.BLACK);
        }
        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            BufferedImage src = image != null ? image : display.getScreenImage();
            g.drawImage(src, 0, 0, w, h, null);
            if (image == ntImage) {
                g.setColor(Color.YELLOW);
                g.drawLine(256, 0, 256, 480);
                g.drawLine(0, 240, 512, 240);
            }
        }
    }

    //Monospaced hex dump of an address range, 16 bytes per row, painting only the rows
    //inside the clip so a 64KB view stays cheap. Highlights are per-address colors.
    static final class HexPanel extends JComponent implements Scrollable {
        private final int base, length, rows;
        private final IntUnaryOperator reader;
        private Map<Integer, Color> highlights = new HashMap<>();
        private final Font font = new Font(Font.MONOSPACED, Font.PLAIN, 13);
        private int rowH = 16, charW = 8, ascent = 12;

        HexPanel(int base, int length, IntUnaryOperator reader) {
            this.base = base; this.length = length; this.reader = reader;
            this.rows = (length + 15) / 16;
            setFont(font);
            FontMetrics fm = getFontMetrics(font);
            rowH = fm.getHeight() + 2;
            charW = fm.charWidth('0');
            ascent = fm.getAscent() + 1;
            setPreferredSize(new Dimension(charW * (7 + 16 * 3 + 2 + 16) + 8, rows * rowH));
            setBackground(Color.WHITE);
            setOpaque(true);
        }

        void setHighlights(Map<Integer, Color> hl) { highlights = hl; }

        void scrollToAddress(int addr) {
            int row = (addr - base) / 16;
            if (row < 0 || row >= rows) return;
            Rectangle vis = getVisibleRect();
            int y = row * rowH - Math.max(0, (vis.height - rowH) / 2);
            scrollRectToVisible(new Rectangle(0, Math.max(0, y), 1, Math.min(vis.height, rows * rowH - y)));
        }

        @Override protected void paintComponent(Graphics g) {
            g.setColor(getBackground());
            Rectangle clip = g.getClipBounds();
            if (clip == null) clip = new Rectangle(0, 0, getWidth(), getHeight());
            g.fillRect(clip.x, clip.y, clip.width, clip.height);
            g.setFont(font);
            int firstRow = Math.max(0, clip.y / rowH), lastRow = Math.min(rows - 1, (clip.y + clip.height) / rowH);
            for (int row = firstRow; row <= lastRow; row++) {
                int y = row * rowH;
                int rowAddr = base + row * 16;
                g.setColor(Color.GRAY);
                g.drawString(String.format("%04X:", rowAddr), 4, y + ascent);
                for (int i = 0; i < 16; i++) {
                    int addr = rowAddr + i;
                    if (addr - base >= length) break;
                    int v = reader.applyAsInt(addr);
                    int x = 4 + charW * (7 + i * 3);
                    Color hl = highlights.get(addr);
                    if (hl != null) {
                        g.setColor(hl);
                        g.fillRect(x - 2, y, charW * 2 + 4, rowH);
                    }
                    g.setColor(Color.BLACK);
                    g.drawString(String.format("%02X", v), x, y + ascent);
                    int ax = 4 + charW * (7 + 16 * 3 + 2 + i);
                    if (hl != null) { g.setColor(hl); g.fillRect(ax, y, charW, rowH); g.setColor(Color.BLACK); }
                    char c = (v >= 0x20 && v < 0x7F) ? (char) v : '.';
                    g.drawString(String.valueOf(c), ax, y + ascent);
                }
            }
        }

        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public int getScrollableUnitIncrement(Rectangle r, int o, int d) { return rowH; }
        @Override public int getScrollableBlockIncrement(Rectangle r, int o, int d) { return Math.max(rowH, r.height - rowH); }
        @Override public boolean getScrollableTracksViewportWidth() { return false; }
        @Override public boolean getScrollableTracksViewportHeight() { return false; }
    }
}
