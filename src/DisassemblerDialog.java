import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingWorker;
import javax.swing.plaf.basic.BasicProgressBarUI;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Frame;
import java.io.File;
import java.nio.file.Files;
import java.util.List;

//Small progress window for Emulation > Disassemble ROM: a green progress bar and a log of every
//file written with its size and full path. The work runs on a background thread; the emulator
//keeps running, since the disassembler reads the ROM file rather than the live console.
final class DisassemblerDialog extends JDialog {
    private static final Color GREEN = new Color(0x2E, 0xA0, 0x43);

    private final File romFile;
    private final File projectDir;
    private final JProgressBar bar = new JProgressBar(0, 100);
    private final JLabel status = new JLabel("Tracing code...");
    private final JTextArea log = new JTextArea(12, 64);
    private final JButton openButton = new JButton("Open Folder");
    private final JButton closeButton = new JButton("Close");

    DisassemblerDialog(Frame owner, File romFile, File projectDir) {
        super(owner, "Disassembling " + romFile.getName(), false);
        this.romFile = romFile;
        this.projectDir = projectDir;

        //The basic UI honours the foreground colour on every look and feel (the Windows one does not)
        bar.setUI(new BasicProgressBarUI() {
            @Override protected Color getSelectionBackground() { return Color.DARK_GRAY; }
            @Override protected Color getSelectionForeground() { return Color.WHITE; }
        });
        bar.setForeground(GREEN);
        bar.setBackground(new Color(0xE6, 0xE6, 0xE6));
        bar.setBorder(BorderFactory.createLineBorder(new Color(0xB0, 0xB0, 0xB0)));
        bar.setStringPainted(true);
        bar.setPreferredSize(new Dimension(520, 22));

        log.setEditable(false);
        log.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));

        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        status.setAlignmentX(LEFT_ALIGNMENT);
        bar.setAlignmentX(LEFT_ALIGNMENT);
        top.add(status);
        top.add(Box.createVerticalStrut(4));
        top.add(bar);

        JPanel buttons = new JPanel();
        buttons.setLayout(new BoxLayout(buttons, BoxLayout.X_AXIS));
        buttons.add(Box.createHorizontalGlue());
        buttons.add(openButton);
        buttons.add(Box.createHorizontalStrut(6));
        buttons.add(closeButton);
        openButton.setEnabled(false);
        closeButton.setEnabled(false);
        openButton.addActionListener(e -> {
            try {
                Desktop.getDesktop().open(projectDir);
            } catch (Exception ex) {
                append("Could not open the folder: " + ex.getMessage());
            }
        });
        closeButton.addActionListener(e -> dispose());

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        content.add(top, BorderLayout.NORTH);
        content.add(new JScrollPane(log), BorderLayout.CENTER);
        content.add(buttons, BorderLayout.SOUTH);
        setContentPane(content);
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE); //closable once the worker has finished
        pack();
        setLocationRelativeTo(owner);
    }

    private void append(String line) {
        log.append(line + System.lineSeparator());
        log.setCaretPosition(log.getDocument().getLength());
    }

    static String sizeText(long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1024 * 1024) return Math.round(bytes / 1024.0) + "KB";
        return String.format("%.1fMB", bytes / (1024.0 * 1024.0));
    }

    void start() {
        setVisible(true);
        SwingWorker<Integer, String> worker = new SwingWorker<>() {
            private int files;

            @Override protected Integer doInBackground() throws Exception {
                Files.createDirectories(projectDir.toPath());
                new Disassembler(romFile, projectDir, new Disassembler.Listener() {
                    @Override public void progress(int percent) { setProgress(Math.max(0, Math.min(100, percent))); }
                    @Override public void fileCreated(File file, long bytes) {
                        files++;
                        publish(file.getName() + " (" + sizeText(bytes) + ") \"" + file.getAbsolutePath() + "\"");
                    }
                    @Override public void message(String text) { publish(text); }
                }).run();
                return files;
            }

            @Override protected void process(List<String> lines) {
                StringBuilder sb = new StringBuilder();
                for (String line : lines) sb.append(line).append(System.lineSeparator());
                log.append(sb.toString());
                log.setCaretPosition(log.getDocument().getLength());
                if (getProgress() >= 60) status.setText("Writing files...");
            }

            @Override protected void done() {
                try {
                    int count = get();
                    bar.setValue(100);
                    status.setText("Done: " + count + " files in " + projectDir.getAbsolutePath());
                    append("Done. Run the build script in that folder to reassemble the ROM (see README.txt).");
                    openButton.setEnabled(Desktop.isDesktopSupported());
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    bar.setForeground(new Color(0xC0, 0x39, 0x2B));
                    status.setText("Disassembly failed");
                    append("FAILED: " + (cause.getMessage() != null ? cause.getMessage() : cause.toString()));
                    openButton.setEnabled(projectDir.isDirectory() && Desktop.isDesktopSupported());
                }
                closeButton.setEnabled(true);
                setDefaultCloseOperation(DISPOSE_ON_CLOSE);
            }
        };
        worker.addPropertyChangeListener(e -> {
            if ("progress".equals(e.getPropertyName())) bar.setValue((Integer) e.getNewValue());
        });
        worker.execute();
    }
}
