import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

//A board described by a file in res/Mappers instead of by Java code (see MapperLibrary for the folder scan,
//MapperScript for the language and res/Mappers/README.md for how to write one).
//The file's script decides what the board's registers do; this class gives it the hardware to do it with:
//  - memory chips (PRG ROM, PRG RAM, CHR ROM, CHR RAM, the console's nametable RAM, any extra RAM the file declares)
//  - a CPU page table (256-byte pages over $4000-$FFFF) and a PPU page table (256-byte pages over $0000-$2FFF),
//    which the script fills with map_cpu()/map_ppu() and which answer every access the script doesn't intercept
//  - event handlers called on bus accesses, CPU cycles, PPU A12 edges and PPU register writes
//  - the mapper IRQ line and an expansion audio level
class MapperScripted extends Mapper {
    static final int C_PRG_ROM = 0, C_PRG_RAM = 1, C_CHR = 2, C_CHR_ROM = 3, C_CHR_RAM = 4, C_CIRAM = 5;
    static final int CPU_PAGES = 256, PPU_PAGES = 48;
    private static final int LOOP_BUDGET = 20_000_000;

    private final MapperLibrary.Def def;
    private MapperScript.Program program;

    //---- what the script sees -------------------------------------------------------
    private final List<MapperScript.Chip> chips = new ArrayList<>();
    private final List<MapperScript.Chip> ownedRam = new ArrayList<>(); //cleared at power-on, saved in states
    final int[] g = new int[4096];          //the script's scalar variables
    private final List<String> varNames = new ArrayList<>();
    private final List<Integer> varInit = new ArrayList<>();
    private final List<String> arrayNames = new ArrayList<>();
    private final List<int[]> arrays = new ArrayList<>(), arrayInit = new ArrayList<>();
    int ret;                                //value of the last 'return'
    int budget;                             //loop iterations left before the script is declared stuck
    boolean peeking;                        //debugger read: handlers run but change nothing
    double audioLevel;

    //---- page tables ----------------------------------------------------------------
    final byte[][] cpuMem = new byte[CPU_PAGES][];
    final int[] cpuOff = new int[CPU_PAGES], cpuChip = new int[CPU_PAGES];
    final boolean[] cpuWr = new boolean[CPU_PAGES];
    final byte[][] ppuMem = new byte[PPU_PAGES][];
    final int[] ppuOff = new int[PPU_PAGES], ppuChip = new int[PPU_PAGES];
    final boolean[] ppuWr = new boolean[PPU_PAGES];

    //---- handlers -------------------------------------------------------------------
    private final MapperScript.Handler[][] cpuReadH = new MapperScript.Handler[CPU_PAGES][], cpuWriteH = new MapperScript.Handler[CPU_PAGES][];
    private MapperScript.Handler[] ppuReadH = {}, ppuWriteH = {};
    private MapperScript.Func resetFn, softResetFn, clockFn, a12Fn, regWriteFn;
    private boolean ioWatch;

    //ROM the script has reprogrammed (flash boards): the factory contents come back at power-on
    private byte[] prgPristine, chrPristine;
    private String fault;
    private int faultCount;

    //The board's Wi-Fi chip, made the first time the script talks to it (most games never do)
    private RainbowNet esp;

    MapperScripted(MapperLibrary.Def def) { this.def = def; }

    MapperScript.Program program() { return program; }

    @Override void init(Cartridge cart) {
        super.init(cart);
        chips.add(new MapperScript.Chip("prg_rom", true, prgRom));
        chips.add(new MapperScript.Chip("prg_ram", false, prgRam));
        chips.add(new MapperScript.Chip("chr", !chrIsRam, chrMem));
        chips.add(new MapperScript.Chip("chr_rom", true, chrIsRam ? new byte[0] : chrMem));
        //A board can carry CHR RAM next to its CHR ROM; only a NES 2.0 header can say so
        MapperScript.Chip chrRam = new MapperScript.Chip("chr_ram", false, chrIsRam ? chrMem : new byte[Math.max(cart.headerChrRamSize, 0)]);
        chips.add(chrRam);
        if (!chrIsRam) ownedRam.add(chrRam);
        chips.add(new MapperScript.Chip("ciram", false, new byte[4096])); //stand-in until the PPU hands over its own
        java.util.Arrays.fill(cpuChip, -1);
        java.util.Arrays.fill(ppuChip, -1);

        program = MapperScript.compile(def.source, def.file.getName(), this);
        List<MapperScript.Handler> ppuR = new ArrayList<>(), ppuW = new ArrayList<>();
        for (MapperScript.Handler h : program.handlers) {
            switch (h.event) {
                case "reset": resetFn = h.fn; break;
                case "soft_reset": softResetFn = h.fn; break;
                case "cpu_clock": clockFn = h.fn; break;
                case "ppu_a12": a12Fn = h.fn; break;
                case "ppu_reg_write": regWriteFn = h.fn; break;
                case "ppu_read": ppuR.add(h); break;
                case "ppu_write": ppuW.add(h); break;
                case "cpu_read": addCpuHandler(cpuReadH, h); if (h.lo < 0x4020) ioWatch = true; break;
                default: addCpuHandler(cpuWriteH, h); break;
            }
        }
        ppuReadH = ppuR.toArray(new MapperScript.Handler[0]);
        ppuWriteH = ppuW.toArray(new MapperScript.Handler[0]);
    }

    private static void addCpuHandler(MapperScript.Handler[][] table, MapperScript.Handler h) {
        for (int p = h.lo >> 8; p <= h.hi >> 8; p++) {
            MapperScript.Handler[] old = table[p];
            MapperScript.Handler[] now = old == null ? new MapperScript.Handler[1] : java.util.Arrays.copyOf(old, old.length + 1);
            now[now.length - 1] = h;
            table[p] = now;
        }
    }

    @Override public String name() {
        String n = program != null && program.name != null ? program.name : def.file.getName();
        return n + " [" + def.file.getName() + "]";
    }

    //---- compile-time services for MapperScript ---------------------------------------
    int chipCount() { return chips.size(); }
    MapperScript.Chip chip(int id) { return chips.get(id); }
    MapperScript.Chip chipChecked(int id) {
        if (id < 0 || id >= chips.size()) throw new MapperScript.ScriptError("not a memory chip: " + id);
        return chips.get(id);
    }
    int headerMirrorCode() {
        switch (cart.headerMirroring()) {
            case HORIZONTAL: return 0;
            case VERTICAL: return 1;
            default: return 4;
        }
    }
    int cartMapperId() { return cart.mapperID; }
    int cartSubmapper() { return cart.submapper; }
    boolean cartBattery() { return cart.battery; }

    int addRam(String name, int size) {
        MapperScript.Chip c = new MapperScript.Chip(name, false, new byte[size]);
        chips.add(c);
        ownedRam.add(c);
        return chips.size() - 1;
    }
    int addVar(String name, int init) {
        if (varNames.size() >= g.length) throw new MapperScript.ScriptError("too many variables");
        varNames.add(name);
        varInit.add(init);
        return varNames.size() - 1;
    }
    int[] addArray(String name, int[] init) {
        arrayNames.add(name);
        arrayInit.add(init);
        int[] a = init.clone();
        arrays.add(a);
        return a;
    }

    //---- run-time services for the script -----------------------------------------------
    void mapCpu(int addr, int size, int chipId, int offset, int writable) {
        if (peeking) return;
        if ((addr & 0xFF) != 0 || (size & 0xFF) != 0 || addr < 0x4000 || size < 0 || addr + size > 0x10000)
            throw new MapperScript.ScriptError(String.format("map_cpu($%X, $%X): ranges are whole 256-byte pages inside $4000-$FFFF", addr, size));
        MapperScript.Chip c = chipId < 0 ? null : chipChecked(chipId);
        for (int p = addr >> 8, end = (addr + size) >> 8, k = 0; p < end; p++, k++) {
            setPage(cpuMem, cpuOff, cpuChip, cpuWr, p, c, chipId, offset + k * 256, writable);
        }
    }

    void mapPpu(int addr, int size, int chipId, int offset, int writable) {
        if (peeking) return;
        if ((addr & 0xFF) != 0 || (size & 0xFF) != 0 || addr < 0 || size < 0 || addr + size > 0x3000)
            throw new MapperScript.ScriptError(String.format("map_ppu($%X, $%X): ranges are whole 256-byte pages inside $0000-$2FFF", addr, size));
        MapperScript.Chip c = chipId < 0 ? null : chipChecked(chipId);
        for (int p = addr >> 8, end = (addr + size) >> 8, k = 0; p < end; p++, k++) {
            setPage(ppuMem, ppuOff, ppuChip, ppuWr, p, c, chipId, offset + k * 256, writable);
        }
    }

    private static void setPage(byte[][] mem, int[] off, int[] chipOf, boolean[] wr, int p, MapperScript.Chip c, int chipId, int offset, int writable) {
        if (c == null || c.data.length < 256) { //no such chip on this cartridge: nothing answers
            mem[p] = null; off[p] = 0; chipOf[p] = -1; wr[p] = false;
            return;
        }
        int o = c.index(offset);
        if (o + 256 > c.data.length) o = 0;
        mem[p] = c.data; off[p] = o; chipOf[p] = chipId;
        wr[p] = writable < 0 ? !c.rom : writable != 0;
    }

    void scriptMirroring(int mode) {
        if (peeking) return;
        int[] pages;
        switch (mode) {
            case 0: pages = new int[]{0, 0, 1, 1}; break;
            case 1: pages = new int[]{0, 1, 0, 1}; break;
            case 2: pages = new int[]{0, 0, 0, 0}; break;
            case 3: pages = new int[]{1, 1, 1, 1}; break;
            case 4: pages = new int[]{0, 1, 2, 3}; break;
            default: throw new MapperScript.ScriptError("mirroring(" + mode + "): use horizontal, vertical, single0, single1 or four_screen");
        }
        for (int i = 0; i < 4; i++) mapPpu(0x2000 + i * 0x400, 0x400, C_CIRAM, pages[i] * 0x400, 1);
    }

    void scriptIrq(boolean level) {
        if (peeking || cpu == null) return;
        if (level) cpu.raiseMapperIRQ(); else cpu.clearMapperIRQ();
    }

    void poke(int chipId, int index, int value) {
        if (peeking) return;
        MapperScript.Chip c = chipChecked(chipId);
        if (c.data.length == 0) return;
        if (c.rom) keepPristine(c);
        c.data[c.index(index)] = (byte) value;
    }

    void fill(int chipId, int start, int count, int value) {
        if (peeking) return;
        MapperScript.Chip c = chipChecked(chipId);
        if (c.data.length == 0 || count <= 0) return;
        if (c.rom) keepPristine(c);
        count = Math.min(count, c.data.length);
        for (int i = 0; i < count; i++) c.data[c.index(start + i)] = (byte) value;
    }

    private void keepPristine(MapperScript.Chip c) {
        if (c.data == prgRom) { if (prgPristine == null) prgPristine = prgRom.clone(); }
        else if (c.data == chrMem) { if (chrPristine == null) chrPristine = chrMem.clone(); }
    }

    int cpuMapped(int addr) {
        int p = (addr >> 8) & 0xFF;
        byte[] mem = cpuMem[p];
        return mem == null ? OPEN : mem[cpuOff[p] + (addr & 0xFF)] & 0xFF;
    }

    int ppuMapped(int addr) {
        int p = ((addr & 0x3FFF) >> 8) % PPU_PAGES;
        byte[] mem = ppuMem[p];
        return mem == null ? 0 : mem[ppuOff[p] + (addr & 0xFF)] & 0xFF;
    }

    //---- the Wi-Fi chip (esp_send / esp_receive / esp_available) ---------------------------
    //With Wi-Fi switched off in the settings there is no chip at all: nothing is sent, nothing ever arrives.
    private RainbowNet esp() {
        if (peeking) return null;
        if (NetAccess.mode() == NetAccess.Mode.DISABLED) {
            if (esp != null) { esp.close(); esp = null; }
            return null;
        }
        if (esp == null) esp = new RainbowNet(cart.romFile);
        return esp;
    }

    //Hands the chip the message stored at chip[offset]: a length byte, then that many bytes
    int espSend(int chipId, int offset) {
        RainbowNet e = esp();
        if (e == null) return 0;
        MapperScript.Chip c = chipChecked(chipId);
        int len = c.get(offset);
        if (len == 0) return 0;
        byte[] m = new byte[len + 1];
        for (int i = 0; i <= len; i++) m[i] = (byte) c.get(offset + i);
        e.send(m);
        return 1;
    }

    int espAvailable() {
        if (esp == null) return 0; //the game never sent it anything
        RainbowNet e = peeking ? (NetAccess.mode() == NetAccess.Mode.DISABLED ? null : esp) : esp();
        return e != null && e.available() ? 1 : 0;
    }

    //Copies the chip's next message to chip[offset]; 0 if it has none
    int espReceive(int chipId, int offset) {
        if (esp == null) return 0;
        RainbowNet e = esp();
        if (e == null || !e.available()) return 0;
        chipChecked(chipId);
        byte[] m = e.receive();
        if (m == null) return 0;
        for (int i = 0; i < m.length; i++) poke(chipId, offset + i, m[i]);
        return 1;
    }

    void scriptLog(String msg) { System.out.println("[" + def.file.getName() + "] " + msg); }

    //---- running handlers -------------------------------------------------------------
    private static final int OPEN = MapperScript.OPEN_BUS, MAPPED = MapperScript.MAPPED;

    private int run(MapperScript.Func fn, int a0, int a1) {
        int[] f = fn.frame;
        f[0] = a0;
        f[1] = a1;
        budget = LOOP_BUDGET;
        try {
            return fn.body.ex(f) == MapperScript.RET ? ret : MAPPED;
        } catch (RuntimeException e) {
            fault(fn, e);
            return MAPPED;
        }
    }

    //A script bug must not take the emulator down: note it (first one in full) and carry on
    private void fault(MapperScript.Func fn, RuntimeException e) {
        if (faultCount++ == 0) {
            String what = e instanceof MapperScript.ScriptError ? e.getMessage()
                    : e instanceof ArrayIndexOutOfBoundsException ? "array index out of range (" + e.getMessage() + ")" : e.toString();
            fault = def.file.getName() + ", in '" + fn.name + "': " + what;
            System.err.println("Mapper script error: " + fault);
        }
    }

    @Override public void reset() {
        if (prgPristine != null) { System.arraycopy(prgPristine, 0, prgRom, 0, prgRom.length); prgPristine = null; }
        if (chrPristine != null) { System.arraycopy(chrPristine, 0, chrMem, 0, chrMem.length); chrPristine = null; }
        for (MapperScript.Chip c : ownedRam) java.util.Arrays.fill(c.data, (byte) 0);
        for (int i = 0; i < varInit.size(); i++) g[i] = varInit.get(i);
        for (int i = 0; i < arrays.size(); i++) System.arraycopy(arrayInit.get(i), 0, arrays.get(i), 0, arrays.get(i).length);
        peeking = false;
        audioLevel = 0.0;
        fault = null;
        faultCount = 0;
        mapCpu(0x4000, 0xC000, -1, 0, 0);
        mapPpu(0, 0x2000, -1, 0, 0);
        scriptMirroring(headerMirrorCode());
        if (cpu != null) cpu.clearMapperIRQ();
        if (esp != null) esp.reset();
        if (resetFn != null) run(resetFn, 0, 0);
    }

    @Override public void powerOff() {
        if (esp != null) { esp.close(); esp = null; }
    }

    @Override public void softReset() {
        if (softResetFn != null) run(softResetFn, 0, 0);
    }

    //---- CPU side ---------------------------------------------------------------------
    @Override public boolean watchesIoArea() { return ioWatch; }

    @Override public int cpuRead(int addr) {
        MapperScript.Handler[] hs = cpuReadH[addr >> 8];
        if (hs != null) {
            for (MapperScript.Handler h : hs) {
                if (addr >= h.lo && addr <= h.hi) {
                    int v = run(h.fn, addr, 0);
                    if (v != MAPPED) return v < 0 ? -1 : v & 0xFF;
                }
            }
        }
        int p = addr >> 8;
        byte[] mem = cpuMem[p];
        return mem == null ? -1 : mem[cpuOff[p] + (addr & 0xFF)] & 0xFF;
    }

    @Override public int cpuPeek(int addr) {
        if (cpuReadH[addr >> 8] == null) return cpuRead(addr);
        peeking = true;
        try { return cpuRead(addr); } finally { peeking = false; }
    }

    @Override public void cpuWrite(int addr, int data) {
        int p = addr >> 8;
        if (cpuWr[p]) cpuMem[p][cpuOff[p] + (addr & 0xFF)] = (byte) data;
        MapperScript.Handler[] hs = cpuWriteH[p];
        if (hs != null) {
            for (MapperScript.Handler h : hs) if (addr >= h.lo && addr <= h.hi) run(h.fn, addr, data);
        }
    }

    @Override public void cpuBusSnoop(int addr, int data) {
        if (regWriteFn != null) run(regWriteFn, 0x2000 | (addr & 7), data);
    }

    @Override public void cpuClock() {
        if (clockFn != null) run(clockFn, 0, 0);
    }

    //---- PPU side ---------------------------------------------------------------------
    private int ppuAccess(int addr) {
        for (MapperScript.Handler h : ppuReadH) {
            if (addr >= h.lo && addr <= h.hi) {
                int v = run(h.fn, addr, 0);
                if (v != MAPPED) return v < 0 ? 0 : v & 0xFF;
            }
        }
        int p = addr >> 8;
        byte[] mem = ppuMem[p];
        return mem == null ? 0 : mem[ppuOff[p] + (addr & 0xFF)] & 0xFF;
    }

    private void ppuStore(int addr, int data) {
        int p = addr >> 8;
        if (ppuWr[p]) ppuMem[p][ppuOff[p] + (addr & 0xFF)] = (byte) data;
        for (MapperScript.Handler h : ppuWriteH) if (addr >= h.lo && addr <= h.hi) run(h.fn, addr, data);
    }

    //The PPU owns the console's nametable RAM and passes it with every nametable access
    private void attachCiram(byte[] ciram) {
        MapperScript.Chip c = chips.get(C_CIRAM);
        byte[] old = c.data;
        c.set(ciram);
        for (int p = 0; p < PPU_PAGES; p++) if (ppuMem[p] == old) ppuMem[p] = ciram;
        for (int p = 0; p < CPU_PAGES; p++) if (cpuMem[p] == old) cpuMem[p] = ciram;
    }

    @Override public int chrRead(int addr) { return ppuAccess(addr & 0x1FFF); }
    @Override public int chrPeek(int addr) { return ppuMapped(addr & 0x1FFF); }
    @Override public void chrWrite(int addr, int data) { ppuStore(addr & 0x1FFF, data); }

    @Override public int ntRead(int addr, byte[] ciram) {
        if (ciram != chips.get(C_CIRAM).data) attachCiram(ciram);
        return ppuAccess(0x2000 | (addr & 0xFFF));
    }
    @Override public int ntPeek(int addr, byte[] ciram) {
        if (ciram != chips.get(C_CIRAM).data) attachCiram(ciram);
        return ppuMapped(0x2000 | (addr & 0xFFF));
    }
    @Override public void ntWrite(int addr, int data, byte[] ciram) {
        if (ciram != chips.get(C_CIRAM).data) attachCiram(ciram);
        ppuStore(0x2000 | (addr & 0xFFF), data);
    }

    @Override public void ppuA12(boolean high) {
        if (a12Fn != null) run(a12Fn, high ? 1 : 0, 0);
    }

    @Override public double audioOutput() { return audioLevel; }

    @Override public Cartridge.MirrorMode mirrorMode() {
        int[] page = new int[4];
        for (int i = 0; i < 4; i++) {
            int p = 0x20 + i * 4;
            if (ppuChip[p] != C_CIRAM) return Cartridge.MirrorMode.FOUR_SCREEN;
            page[i] = ppuOff[p] >> 10;
        }
        int a = page[0], b = page[1], c = page[2], d = page[3];
        if (a == 0 && b == 0 && c == 1 && d == 1) return Cartridge.MirrorMode.HORIZONTAL;
        if (a == 0 && b == 1 && c == 0 && d == 1) return Cartridge.MirrorMode.VERTICAL;
        if (a == 0 && b == 0 && c == 0 && d == 0) return Cartridge.MirrorMode.SINGLE_SCREEN_LOW;
        if (a == 1 && b == 1 && c == 1 && d == 1) return Cartridge.MirrorMode.SINGLE_SCREEN_HIGH;
        return Cartridge.MirrorMode.FOUR_SCREEN;
    }

    //---- state ------------------------------------------------------------------------
    @Override public void saveState(DataOutputStream out) throws IOException {
        for (int i = 0; i < varNames.size(); i++) out.writeInt(g[i]);
        for (int[] a : arrays) for (int v : a) out.writeInt(v);
        for (MapperScript.Chip c : ownedRam) out.write(c.data);
        for (int p = 0x40; p < CPU_PAGES; p++) { out.writeByte(cpuChip[p]); out.writeInt(cpuOff[p]); out.writeBoolean(cpuWr[p]); }
        for (int p = 0; p < PPU_PAGES; p++) { out.writeByte(ppuChip[p]); out.writeInt(ppuOff[p]); out.writeBoolean(ppuWr[p]); }
        out.writeDouble(audioLevel);
    }

    @Override public void loadState(DataInputStream in) throws IOException {
        for (int i = 0; i < varNames.size(); i++) g[i] = in.readInt();
        for (int[] a : arrays) for (int i = 0; i < a.length; i++) a[i] = in.readInt();
        for (MapperScript.Chip c : ownedRam) in.readFully(c.data);
        for (int p = 0x40; p < CPU_PAGES; p++) {
            cpuChip[p] = in.readByte(); cpuOff[p] = in.readInt(); cpuWr[p] = in.readBoolean();
            cpuMem[p] = cpuChip[p] < 0 ? null : chips.get(cpuChip[p]).data;
        }
        for (int p = 0; p < PPU_PAGES; p++) {
            ppuChip[p] = in.readByte(); ppuOff[p] = in.readInt(); ppuWr[p] = in.readBoolean();
            ppuMem[p] = ppuChip[p] < 0 ? null : chips.get(ppuChip[p]).data;
        }
        audioLevel = in.readDouble();
    }

    //---- debug / Precise Tracing --------------------------------------------------------
    @Override public int[] debugPrgBanks() {
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) {
            int p = 0x80 + i * 0x20;
            out[i] = cpuChip[p] == C_PRG_ROM ? cpuOff[p] / 8192 : -1;
        }
        return out;
    }

    @Override public String[] debugPrgNotes() {
        String[] notes = new String[4];
        for (int i = 0; i < 4; i++) {
            int p = 0x80 + i * 0x20;
            if (cpuChip[p] == C_PRG_ROM) notes[i] = "";
            else if (cpuChip[p] < 0) notes[i] = "  (nothing mapped)";
            else notes[i] = String.format("  (not ROM: %s +$%X)", chips.get(cpuChip[p]).name, cpuOff[p]);
        }
        return notes;
    }

    @Override public int[] debugChrBanks() {
        int[] out = new int[8];
        for (int i = 0; i < 8; i++) out[i] = ppuOff[i * 4] / 1024;
        return out;
    }

    @Override public String describeWrite(int addr, int data) {
        MapperScript.Handler[] hs = cpuWriteH[addr >> 8];
        boolean handled = false;
        if (hs != null) for (MapperScript.Handler h : hs) if (addr >= h.lo && addr <= h.hi) handled = true;
        int p = addr >> 8;
        if (cpuWr[p]) return String.format("Write to %s +$%X", chips.get(cpuChip[p]).name, cpuOff[p] + (addr & 0xFF));
        if (handled) return String.format("%s: register $%04X = %s", program.name != null ? program.name : "Board", addr, hex2(data));
        return cpuMem[p] != null ? "Write to " + chips.get(cpuChip[p]).name + ": ignored" : null;
    }

    //Every variable the file declared, so its registers show up in Precise Tracing without any extra script
    @Override public String describeState() {
        StringBuilder sb = new StringBuilder();
        if (fault != null) sb.append("SCRIPT ERROR (").append(faultCount).append("x): ").append(fault).append('\n');
        int col = 0;
        for (int i = 0; i < varNames.size(); i++) {
            String s = String.format("%s=%s  ", varNames.get(i), hexOf(g[i]));
            if (col + s.length() > 100) { sb.append('\n'); col = 0; }
            sb.append(s);
            col += s.length();
        }
        if (col > 0) sb.append('\n');
        for (int i = 0; i < arrays.size(); i++) {
            int[] a = arrays.get(i);
            sb.append(arrayNames.get(i)).append(": ");
            for (int k = 0; k < a.length && k < 32; k++) sb.append(hexOf(a[k])).append(' ');
            if (a.length > 32) sb.append("...");
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String hexOf(int v) { return v < 0 ? String.valueOf(v) : String.format("$%02X", v); }
}
