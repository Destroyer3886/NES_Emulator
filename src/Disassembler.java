import java.io.File;
import java.io.IOException;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;

//Static disassembler: turns the loaded .nes image into a ca65 project that assembles back to the
//identical file. Starting at the RESET/NMI/IRQ vectors it follows every path the program counter
//can take (both sides of each branch, into subroutines and back out) and writes what it reaches
//as instructions; every byte it never reaches stays a .byte, which is what keeps the rebuild
//byte-exact even where the tracer could not see.
//
//Bank switching is followed by constant propagation: A/X/Y (and N/Z/C where they come from
//constants) are tracked along each path, writes to the mapper's registers update a model of which
//PRG bank sits in which CPU slot, and subroutines are analysed per calling state so that
//"LDA #bank / JSR SwitchBank / JSR $8000" lands in the right bank. A jump whose bank cannot be
//determined is left as a raw address. Three jump-table idioms are recognised: a .word table
//inline after a JSR to a dispatcher that pops its return address, a table loaded with abs,X/Y
//before JMP (ind), and the push-push-RTS trick.
final class Disassembler {
    interface Listener {
        void progress(int percent);
        void fileCreated(File file, long bytes);
        void message(String text);
    }

    //---- 6502 opcode table -----------------------------------------------------------
    private static final int IMP = 0, ACC = 1, IMM = 2, ZP = 3, ZPX = 4, ZPY = 5, ABS = 6, ABX = 7, ABY = 8, IND = 9, IZX = 10, IZY = 11, REL = 12;
    private static final int[] LEN = {1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 2, 2, 2};
    private static final String[] MNEM = new String[256];
    private static final int[] MODE = new int[256];
    private static final boolean[] OFFICIAL = new boolean[256];
    private static final boolean[] JAM = new boolean[256];

    static {
        String official =
                "00BRK0 01ORAa 05ORA3 06ASL3 08PHP0 09ORA2 0AASL1 0DORA6 0EASL6 "
                + "10BPLc 11ORAb 15ORA4 16ASL4 18CLC0 19ORA8 1DORA7 1EASL7 "
                + "20JSR6 21ANDa 24BIT3 25AND3 26ROL3 28PLP0 29AND2 2AROL1 2CBIT6 2DAND6 2EROL6 "
                + "30BMIc 31ANDb 35AND4 36ROL4 38SEC0 39AND8 3DAND7 3EROL7 "
                + "40RTI0 41EORa 45EOR3 46LSR3 48PHA0 49EOR2 4ALSR1 4CJMP6 4DEOR6 4ELSR6 "
                + "50BVCc 51EORb 55EOR4 56LSR4 58CLI0 59EOR8 5DEOR7 5ELSR7 "
                + "60RTS0 61ADCa 65ADC3 66ROR3 68PLA0 69ADC2 6AROR1 6CJMP9 6DADC6 6EROR6 "
                + "70BVSc 71ADCb 75ADC4 76ROR4 78SEI0 79ADC8 7DADC7 7EROR7 "
                + "81STAa 84STY3 85STA3 86STX3 88DEY0 8ATXA0 8CSTY6 8DSTA6 8ESTX6 "
                + "90BCCc 91STAb 94STY4 95STA4 96STX5 98TYA0 99STA8 9ATXS0 9DSTA7 "
                + "A0LDY2 A1LDAa A2LDX2 A4LDY3 A5LDA3 A6LDX3 A8TAY0 A9LDA2 AATAX0 ACLDY6 ADLDA6 AELDX6 "
                + "B0BCSc B1LDAb B4LDY4 B5LDA4 B6LDX5 B8CLV0 B9LDA8 BATSX0 BCLDY7 BDLDA7 BELDX8 "
                + "C0CPY2 C1CMPa C4CPY3 C5CMP3 C6DEC3 C8INY0 C9CMP2 CADEX0 CCCPY6 CDCMP6 CEDEC6 "
                + "D0BNEc D1CMPb D5CMP4 D6DEC4 D8CLD0 D9CMP8 DDCMP7 DEDEC7 "
                + "E0CPX2 E1SBCa E4CPX3 E5SBC3 E6INC3 E8INX0 E9SBC2 EANOP0 ECCPX6 EDSBC6 EEINC6 "
                + "F0BEQc F1SBCb F5SBC4 F6INC4 F8SED0 F9SBC8 FDSBC7 FEINC7";
        for (String t : official.split(" ")) {
            int op = Integer.parseInt(t.substring(0, 2), 16);
            MNEM[op] = t.substring(2, 5);
            MODE[op] = Character.digit(t.charAt(5), 16);
            OFFICIAL[op] = true;
        }
        //Unofficial opcodes: only their lengths matter for tracing; they are written as .byte
        //with the mnemonic in a comment, because ca65 does not assemble them by default.
        String[] group = {"SLO", "RLA", "SRE", "RRA", "SAX", "LAX", "DCP", "ISC"};
        String[] immB = {"ANC", "ANC", "ALR", "ARR", "XAA", "LAX", "AXS", "SBC"};
        for (int op = 0; op < 256; op++) {
            if (OFFICIAL[op]) continue;
            int lo = op & 0x0F, hi = op >> 4;
            boolean odd = (hi & 1) != 0;
            String g = group[op >> 5];
            String name = "NOP";
            int mode = IMP;
            if (op == 0x80) mode = IMM;
            else if (lo == 0x2) {
                if (hi == 0x8 || hi == 0xC || hi == 0xE) mode = IMM;
                else { name = "JAM"; JAM[op] = true; }
            } else if (lo == 0x3) { name = op == 0x93 ? "SHA" : g; mode = odd ? IZY : IZX; }
            else if (lo == 0x4) mode = odd ? ZPX : ZP;
            else if (lo == 0x7) { name = g; mode = !odd ? ZP : (op == 0x97 || op == 0xB7) ? ZPY : ZPX; }
            else if (lo == 0x9) mode = IMM;
            else if (lo == 0xA) mode = IMP;
            else if (lo == 0xB) {
                if (odd) { name = op == 0x9B ? "TAS" : op == 0xBB ? "LAS" : g; mode = ABY; }
                else { name = immB[hi >> 1]; mode = IMM; }
            } else if (lo == 0xC) { name = op == 0x9C ? "SHY" : "NOP"; mode = op == 0x0C ? ABS : ABX; }
            else if (lo == 0xE) { name = "SHX"; mode = ABY; }
            else if (lo == 0xF) { name = op == 0x9F ? "SHA" : g; mode = !odd ? ABS : (op == 0x9F || op == 0xBF) ? ABY : ABX; }
            MNEM[op] = name;
            MODE[op] = mode;
        }
    }

    //---- mapper families (how PRG banking is modelled) ------------------------------------
    private static final int F_FIXED = 0, F_UXROM = 1, F_UN1ROM = 2, F_U180 = 3, F_MMC1 = 4, F_MMC3 = 5, F_MMC5 = 6,
            F_AXROM = 7, F_BNROM = 8, F_NINA = 9, F_GXROM = 10, F_MMC2 = 11, F_MMC4 = 12;
    private static final int EXT = 5; //mapper register tracking words appended to each bank map

    private static final int SOFT_BUDGET = 2_000_000; //states before constants stop being tracked
    private static final int HARD_BUDGET = 5_000_000; //states before the trace gives up
    private static final int CTX_PRECISE = 32, CTX_MAX = 512; //calling states kept per subroutine
    private static final int PRECISE_VISITS = 96; //visits to one instruction before its constants are dropped
    private static final int MAX_CELLS = 6, MAX_ROUNDS = 4;
    private static final int FN_POPS_RETURN = 1, FN_IND_JMP = 2;

    private final File romFile;
    private final File projectDir;
    private final Listener listener;

    //ROM image, split the way the file is laid out
    private byte[] header, trainer, prg, chr, trailing;
    private int mapperId, submapper, family;
    private int bankSize, nBanks, nSlots, chrBankSize;
    private long romCrc;

    //trace results
    private boolean[] code;                                    //an instruction starts at this PRG offset
    private final HashMap<Integer, int[]> refs = new HashMap<>(); //instruction offset -> PRG offsets it refers to
    private final HashSet<Integer> refTargets = new HashSet<>();
    private final HashMap<Integer, Ptr> ptrs = new HashMap<>();   //pointer-table bytes
    private final HashMap<Integer, List<String>> mainNames = new HashMap<>();
    private final HashMap<Integer, String> vectorNames = new HashMap<>();
    private final HashSet<Integer> unresolvedAt = new HashSet<>();
    private int[][] slotUse;                                   //[bank][slot] how often the bank was seen at that slot
    private boolean[] seenTop;
    private int[] precise;

    //trace machinery
    private final ArrayList<int[]> msList = new ArrayList<>();
    private final HashMap<IntBuffer, Integer> msIndex = new HashMap<>();
    private int initialMs;
    private int[] baseMap;                                     //power-on bank map, before RAM cells are appended
    //RAM bytes found feeding a bank register ("current bank" variables). Their constant values
    //are tracked alongside the bank map, and the trace is rerun whenever a new one turns up.
    private final ArrayList<Integer> cells = new ArrayList<>();
    private final HashMap<Integer, Integer> cellIndex = new HashMap<>();
    private final HashSet<Integer> pendingCells = new HashSet<>();
    private int srcA = -1, srcX = -1, srcY = -1;               //RAM address each register was last loaded from
    private final ArrayDeque<Item> work = new ArrayDeque<>();
    private final LongSet visited = new LongSet();
    private final ArrayList<Ctx> ctxs = new ArrayList<>();
    private final HashMap<CtxKey, Ctx> ctxIndex = new HashMap<>();
    private final HashMap<Integer, Integer> ctxPerEntry = new HashMap<>();
    private final HashMap<Integer, Integer> fnFlags = new HashMap<>();
    private final ArrayList<JsrSite> jsrSites = new ArrayList<>();
    private final HashSet<Long> jsrSiteKeys = new HashSet<>();
    private final HashSet<Long> tablesDone = new HashSet<>();
    private long steps;
    private boolean degraded, gaveUp;

    //layout
    private int[] origin;        //CPU address each bank is assembled at
    private byte[] kind;         //0 data, 1 instruction start, 2 inside an instruction
    private boolean[] needLabel;

    private int filesDone, filesTotal;

    private static final class Ptr {
        final int type;   //0 word, 1 low byte, 2 high byte
        final int adj;    //1 for RTS-trick tables (stored address is target-1)
        final int target; //PRG offset
        Ptr(int type, int adj, int target) { this.type = type; this.adj = adj; this.target = target; }
    }

    private static final class Item {
        int pc, a, x, y, z, n, c, ms, depth, ctx, h1 = -1, h2 = -1, sa = -1, sx = -1, sy = -1;
        Item(int pc, int a, int x, int y, int ms, int depth, int ctx) {
            this.pc = pc & 0xFFFF; this.a = a; this.x = x; this.y = y; this.ms = ms; this.depth = depth; this.ctx = ctx;
            z = n = c = -1;
        }
    }

    private record CtxKey(int entry, int a, int x, int y, int ms) {}
    private record Caller(int retPc, int ctx, int depth, int slot, int bank) {}
    private record JsrSite(int retPc, int ms, int ctx, int depth, int callee) {}

    //One subroutine under one calling state; exits are the states it was seen returning with.
    private static final class Ctx {
        int id, entry, a, x, y, ms;
        boolean root, started;
        final ArrayList<Caller> callers = new ArrayList<>();
        final HashSet<Caller> callerSet = new HashSet<>();
        final ArrayList<int[]> exits = new ArrayList<>();
        final HashSet<Long> exitSet = new HashSet<>();
    }

    //Open-addressing set of 64-bit state hashes
    private static final class LongSet {
        private long[] table = new long[1 << 16];
        private int size;
        void clear() { table = new long[1 << 16]; size = 0; }
        boolean add(long v) {
            if (v == 0) v = 1;
            if (size * 2 >= table.length) grow();
            int mask = table.length - 1;
            int i = (int) (v ^ (v >>> 29)) & mask;
            while (table[i] != 0) {
                if (table[i] == v) return false;
                i = (i + 1) & mask;
            }
            table[i] = v;
            size++;
            return true;
        }
        private void grow() {
            long[] old = table;
            table = new long[old.length * 2];
            size = 0;
            for (long v : old) if (v != 0) add(v);
        }
    }

    Disassembler(File romFile, File projectDir, Listener listener) {
        this.romFile = romFile;
        this.projectDir = projectDir;
        this.listener = listener;
    }

    //The folder a ROM's project goes in: the ROM's name without its extension
    static String projectFolderName(File rom) {
        String name = rom.getName().replaceFirst("\\.[^.]*$", "").replaceAll("[\\\\/:*?\"<>|]", "_").replaceAll("[. ]+$", "");
        return name.isEmpty() ? "ROM" : name;
    }

    void run() throws IOException {
        loadRom();
        listener.progress(1);
        trace();
        listener.progress(60);
        layout();
        writeProject();
        listener.progress(100);
    }

    //==== ROM loading =================================================================

    private void loadRom() throws IOException {
        byte[] file = Files.readAllBytes(romFile.toPath());
        if (file.length < 16 || file[0] != 'N' || file[1] != 'E' || file[2] != 'S' || file[3] != 0x1A) {
            throw new IOException("Not a valid iNES ROM file");
        }
        CRC32 crc = new CRC32();
        crc.update(file);
        romCrc = crc.getValue();

        Cartridge cart = new Cartridge(romFile); //header rules and the power-on bank layout come from the emulator itself
        mapperId = cart.getMapperID();
        submapper = cart.getSubmapper();

        int flags6 = file[6] & 0xFF, flags7 = file[7] & 0xFF;
        boolean nes20 = (flags7 & 0x0C) == 0x08;
        long prgSize, chrSize;
        if (nes20) {
            prgSize = nes20Size(file[4] & 0xFF, file[9] & 0x0F, 16384);
            chrSize = nes20Size(file[5] & 0xFF, (file[9] & 0xF0) >> 4, 8192);
        } else {
            prgSize = (long) (file[4] & 0xFF) * 16384;
            chrSize = (long) (file[5] & 0xFF) * 8192;
        }
        int pos = 16;
        header = Arrays.copyOfRange(file, 0, 16);
        int trainerLen = (flags6 & 0x04) != 0 ? Math.min(512, file.length - pos) : 0;
        trainer = Arrays.copyOfRange(file, pos, pos + trainerLen);
        pos += trainerLen;
        int prgLen = (int) Math.min(prgSize, file.length - pos);
        prg = Arrays.copyOfRange(file, pos, pos + prgLen);
        pos += prgLen;
        int chrLen = (int) Math.min(chrSize, file.length - pos);
        chr = Arrays.copyOfRange(file, pos, pos + chrLen);
        pos += chrLen;
        trailing = Arrays.copyOfRange(file, pos, file.length);
        if (prg.length < 8) throw new IOException("The ROM has no PRG data to disassemble");

        boolean nina = mapperId == 34 && (submapper == 1 || (submapper == 0 && chr.length > 0));
        switch (mapperId) {
            case 2: family = F_UXROM; bankSize = 16384; break;
            case 94: family = F_UN1ROM; bankSize = 16384; break;
            case 180: family = F_U180; bankSize = 16384; break;
            case 1: case 155: family = F_MMC1; bankSize = 16384; break;
            case 4: case 118: case 119: case 206: family = F_MMC3; bankSize = 8192; break;
            case 5: family = F_MMC5; bankSize = 8192; break;
            case 7: family = F_AXROM; bankSize = 32768; break;
            case 34: family = nina ? F_NINA : F_BNROM; bankSize = 32768; break;
            case 66: family = F_GXROM; bankSize = 32768; break;
            case 9: family = F_MMC2; bankSize = 8192; break;
            case 10: family = F_MMC4; bankSize = 16384; break;
            case 105: family = F_FIXED; bankSize = 16384; break;
            default: family = F_FIXED; bankSize = 32768; break;
        }
        chrBankSize = 8192; //one .chr file = both pattern tables, everything the PPU can see at once
        while (bankSize > prg.length && bankSize > 1) bankSize >>= 1;
        nBanks = (prg.length + bankSize - 1) / bankSize;
        nSlots = 32768 / bankSize;

        //Power-on bank layout. Only slots the board hard-wires count as known; a switchable slot
        //is unknown until the program is seen writing its register.
        int[] m = new int[nSlots + EXT];
        int[] emu = cart.debugPrgBanks();
        for (int s = 0; s < nSlots; s++) {
            int addr = 0x8000 + s * bankSize;
            long off = (long) emu[(addr >> 13) & 3] * 8192 + (addr & 0x1FFF);
            m[s] = (int) ((off % ((long) nBanks * bankSize)) / bankSize);
        }
        long romLen = (long) nBanks * bankSize;
        switch (family) {
            case F_UXROM: case F_UN1ROM: unknownRegion(m, 0x8000, 0x4000); break;
            case F_U180: unknownRegion(m, 0xC000, 0x4000); break;
            case F_MMC4: unknownRegion(m, 0x8000, 0x4000); break;
            case F_MMC2: unknownRegion(m, 0x8000, 0x2000); break;
            case F_MMC1:
                unknownRegion(m, 0x8000, 0x4000);
                m[nSlots + 2] = 1; m[nSlots + 3] = 3; m[nSlots + 4] = -1;
                break;
            case F_MMC3:
                m[nSlots] = -1; m[nSlots + 1] = 0; m[nSlots + 2] = -1; m[nSlots + 3] = -1;
                mmc3Rebuild(m);
                break;
            case F_MMC5:
                m[nSlots] = 3; m[nSlots + 1] = -1; m[nSlots + 2] = -1; m[nSlots + 3] = -1; m[nSlots + 4] = 0xFF;
                mmc5Rebuild(m);
                break;
            default: break;
        }
        if (romLen > Integer.MAX_VALUE) throw new IOException("PRG ROM too large");
        baseMap = m;

        listener.message(String.format("%s: mapper %d (%s), PRG %dKB in %d bank%s of %dKB, CHR %s",
                romFile.getName(), mapperId, cart.getBoardName(), prg.length / 1024, nBanks, nBanks == 1 ? "" : "s", bankSize / 1024,
                chr.length == 0 ? "RAM (nothing to export)" : (chr.length / 1024) + "KB"));
    }

    private static long nes20Size(int lsb, int msb, int unit) {
        if (msb == 0x0F) {
            int exp = lsb >> 2, mul = (lsb & 3) * 2 + 1;
            return (1L << exp) * mul;
        }
        return (long) ((msb << 8) | lsb) * unit;
    }

    //==== bank map model ================================================================

    private int intern(int[] m) {
        IntBuffer key = IntBuffer.wrap(m);
        Integer id = msIndex.get(key);
        if (id != null) return id;
        msList.add(m);
        msIndex.put(key, msList.size() - 1);
        return msList.size() - 1;
    }

    private int slotOf(int addr) { return (addr - 0x8000) / bankSize; }

    //CPU address -> PRG offset under a bank map, or -1 (RAM, registers, or a slot whose bank is unknown)
    private int resolve(int[] m, int addr) {
        if (addr < 0x8000 || addr > 0xFFFF) return -1;
        int bank = m[slotOf(addr)];
        if (bank < 0) return -1;
        int off = bank * bankSize + (addr & (bankSize - 1));
        return off < prg.length ? off : -1;
    }

    private void mapRegion(int[] m, int cpu, int size, long romOff) {
        long romLen = (long) nBanks * bankSize;
        for (int k = 0; k < size; k += bankSize) {
            m[slotOf(cpu + k)] = (int) (Math.floorMod(romOff + k, romLen) / bankSize);
        }
    }

    private void unknownRegion(int[] m, int cpu, int size) {
        for (int k = 0; k < size; k += bankSize) m[slotOf(cpu + k)] = -1;
    }

    private void setRegion(int[] m, int cpu, int size, int bank, int unit) {
        if (bank < 0) unknownRegion(m, cpu, size);
        else mapRegion(m, cpu, size, (long) bank * unit);
    }

    private int patch(int ms, int slot, int bank) {
        int[] m = msList.get(ms);
        if (m[slot] == bank) return ms;
        m = m.clone();
        m[slot] = bank;
        return intern(m);
    }

    private void mmc3Rebuild(int[] m) {
        long last = (long) nBanks * bankSize - 0x2000;
        int mode = m[nSlots + 1], r6 = m[nSlots + 2], r7 = m[nSlots + 3];
        setRegion(m, 0xA000, 0x2000, r7, 0x2000);
        if (mode == 0) {
            setRegion(m, 0x8000, 0x2000, r6, 0x2000);
            mapRegion(m, 0xC000, 0x2000, last - 0x2000);
        } else {
            mapRegion(m, 0x8000, 0x2000, last - 0x2000);
            setRegion(m, 0xC000, 0x2000, r6, 0x2000);
        }
        mapRegion(m, 0xE000, 0x2000, last);
    }

    private void mmc1Rebuild(int[] m) {
        if (prg.length > 262144) return; //SUROM-class: the outer bank lives in a CHR register; not modelled
        int mode = m[nSlots + 3], reg = m[nSlots + 4];
        if (mode <= 1) setRegion(m, 0x8000, 0x8000, reg < 0 ? -1 : reg & 0x0E, 0x4000);
        else if (mode == 2) { mapRegion(m, 0x8000, 0x4000, 0); setRegion(m, 0xC000, 0x4000, reg, 0x4000); }
        else { setRegion(m, 0x8000, 0x4000, reg, 0x4000); mapRegion(m, 0xC000, 0x4000, (long) nBanks * bankSize - 0x4000); }
    }

    private void mmc5Rebuild(int[] m) {
        int mode = m[nSlots];
        int r4 = mmc5Rom(m[nSlots + 1], false), r5 = mmc5Rom(m[nSlots + 2], false), r6 = mmc5Rom(m[nSlots + 3], false), r7 = mmc5Rom(m[nSlots + 4], true);
        switch (mode) {
            case 0: setRegion(m, 0x8000, 0x8000, r7 < 0 ? -1 : r7 & 0x7C, 0x2000); break;
            case 1:
                setRegion(m, 0x8000, 0x4000, r5 < 0 ? -1 : r5 & 0x7E, 0x2000);
                setRegion(m, 0xC000, 0x4000, r7 < 0 ? -1 : r7 & 0x7E, 0x2000);
                break;
            case 2:
                setRegion(m, 0x8000, 0x4000, r5 < 0 ? -1 : r5 & 0x7E, 0x2000);
                setRegion(m, 0xC000, 0x2000, r6, 0x2000);
                setRegion(m, 0xE000, 0x2000, r7, 0x2000);
                break;
            default:
                setRegion(m, 0x8000, 0x2000, r4, 0x2000);
                setRegion(m, 0xA000, 0x2000, r5, 0x2000);
                setRegion(m, 0xC000, 0x2000, r6, 0x2000);
                setRegion(m, 0xE000, 0x2000, r7, 0x2000);
                break;
        }
    }

    //MMC5 bank register -> ROM bank, or -1 when unknown or when it selects RAM (bit 7 clear)
    private static int mmc5Rom(int v, boolean alwaysRom) {
        if (v < 0) return -1;
        if (!alwaysRom && (v & 0x80) == 0) return -1;
        return v & 0x7F;
    }

    //Discrete boards: the latch sees data AND the ROM byte at the written address
    private int busConflict(int[] m, int addr, boolean exact, int val, boolean applies) {
        if (val < 0 || !applies || !exact) return val;
        int off = resolve(m, addr);
        return off < 0 ? val : val & (prg[off] & 0xFF);
    }

    //Effect of a CPU write on the bank map. val is -1 when the value is not a known constant;
    //exact is false when the address was indexed by an unknown register.
    private int applyWrite(int msId, int addr, boolean exact, int val, int pc) {
        int[] old = msList.get(msId);
        int[] m = old.clone();
        int e = nSlots;
        switch (family) {
            case F_UXROM: case F_UN1ROM: case F_U180: {
                if (addr < 0x8000) return msId;
                int v = busConflict(old, addr, exact, val, submapper != 1);
                int bank = v < 0 ? -1 : family == F_UN1ROM ? (v >> 2) & 7 : v & 0x0F;
                setRegion(m, family == F_U180 ? 0xC000 : 0x8000, 0x4000, bank, 0x4000);
                break;
            }
            case F_AXROM: {
                if (addr < 0x8000) return msId;
                int v = busConflict(old, addr, exact, val, submapper == 2);
                setRegion(m, 0x8000, 0x8000, v < 0 ? -1 : v & 0x0F, 0x8000);
                break;
            }
            case F_BNROM: {
                if (addr < 0x8000) return msId;
                int v = busConflict(old, addr, exact, val, true);
                setRegion(m, 0x8000, 0x8000, v < 0 ? -1 : v & 0x03, 0x8000);
                break;
            }
            case F_GXROM: {
                if (addr < 0x8000) return msId;
                int v = busConflict(old, addr, exact, val, submapper != 1);
                setRegion(m, 0x8000, 0x8000, v < 0 ? -1 : (v >> 4) & 0x03, 0x8000);
                break;
            }
            case F_NINA: {
                if (exact ? addr != 0x7FFD : (addr > 0x7FFD || addr < 0x7F00)) return msId;
                setRegion(m, 0x8000, 0x8000, val < 0 || !exact ? -1 : val & 1, 0x8000);
                break;
            }
            case F_MMC2: case F_MMC4: {
                if (addr < 0xA000 || addr > 0xAFFF) return msId;
                int size = family == F_MMC2 ? 0x2000 : 0x4000;
                setRegion(m, 0x8000, size, val < 0 ? -1 : val & 0x0F, size);
                break;
            }
            case F_MMC3: {
                if (addr < 0x8000 || addr > 0x9FFF) return msId;
                int mask = mapperId == 206 ? 0x0F : 0x3F;
                if (!exact) { m[e] = -1; m[e + 2] = -1; m[e + 3] = -1; }
                else if ((addr & 1) == 0) {
                    if (val >= 0) { m[e] = val & 7; if (mapperId != 206) m[e + 1] = (val >> 6) & 1; }
                    else m[e] = -1;
                } else {
                    if (m[e] < 0) { m[e + 2] = -1; m[e + 3] = -1; }
                    else if (m[e] == 6) m[e + 2] = val < 0 ? -1 : val & mask;
                    else if (m[e] == 7) m[e + 3] = val < 0 ? -1 : val & mask;
                }
                mmc3Rebuild(m);
                break;
            }
            case F_MMC1: {
                if (addr < 0x8000) return msId;
                //e: shift value, e+1: bits received, e+2: all bits known, e+3: PRG mode, e+4: PRG register
                if (val < 0) { m[e + 2] = 0; m[e + 1]++; }
                else if ((val & 0x80) != 0) { m[e] = 0; m[e + 1] = 0; m[e + 2] = 1; m[e + 3] = 3; mmc1Rebuild(m); }
                else { m[e] |= (val & 1) << m[e + 1]; m[e + 1]++; }
                if (m[e + 1] >= 5) {
                    int reg = exact ? (addr >> 13) & 3 : -1;
                    boolean known = m[e + 2] != 0;
                    if (reg == 0) { if (known) m[e + 3] = (m[e] >> 2) & 3; }
                    else if (reg == 3) m[e + 4] = known ? m[e] & 0x0F : -1;
                    else if (reg < 0) m[e + 4] = -1;
                    m[e] = 0; m[e + 1] = 0; m[e + 2] = 1;
                    mmc1Rebuild(m);
                }
                break;
            }
            case F_MMC5: {
                if (addr < 0x5100 || addr > 0x5117) return msId;
                if (!exact) { m[e + 1] = m[e + 2] = m[e + 3] = m[e + 4] = -1; }
                else if (addr == 0x5100) { if (val >= 0) m[e] = val & 3; }
                else if (addr >= 0x5114) m[e + 1 + (addr - 0x5114)] = val;
                else return msId;
                mmc5Rebuild(m);
                break;
            }
            default: return msId;
        }
        //A program that swaps out the bank it is running from continues in the new bank; when the
        //new bank is unknown, assume the same one (such code is normally duplicated in every bank).
        if (pc >= 0x8000) {
            int slot = slotOf(pc);
            if (m[slot] < 0) m[slot] = old[slot];
        }
        return intern(m);
    }

    //Would a write to this address change PRG banking (as opposed to CHR, mirroring, IRQ...)?
    private boolean isBankWrite(int[] m, int addr) {
        switch (family) {
            case F_FIXED: return false;
            case F_NINA: return addr == 0x7FFD;
            case F_MMC2: case F_MMC4: return addr >= 0xA000 && addr <= 0xAFFF;
            case F_MMC3: return addr >= 0x8000 && addr <= 0x9FFF && ((addr & 1) == 0 || m[nSlots] < 0 || m[nSlots] >= 6);
            case F_MMC1: return addr >= 0xE000 || (addr >= 0x8000 && addr <= 0x9FFF);
            case F_MMC5: return addr == 0x5100 || (addr >= 0x5114 && addr <= 0x5117);
            default: return addr >= 0x8000;
        }
    }

    //==== tracing =====================================================================

    private void trace() {
        for (int round = 1; ; round++) {
            traceOnce();
            pendingCells.removeIf(cellIndex::containsKey);
            if (pendingCells.isEmpty() || round >= MAX_ROUNDS || cells.size() >= MAX_CELLS || gaveUp) break;
            for (int addr : new java.util.TreeSet<>(pendingCells)) {
                if (cells.size() >= MAX_CELLS) break;
                cellIndex.put(addr, cells.size());
                cells.add(addr);
            }
            pendingCells.clear();
        }

        int codeBytes = 0, instructions = 0;
        for (int o = 0; o < prg.length; o++) {
            if (code[o]) { instructions++; codeBytes += LEN[MODE[prg[o] & 0xFF]]; }
        }
        unresolvedAt.removeIf(refs::containsKey);
        listener.message(String.format("Traced %,d instructions (%,d of %,d PRG bytes, %d%%)%s",
                instructions, Math.min(codeBytes, prg.length), prg.length, (int) (100L * Math.min(codeBytes, prg.length) / prg.length),
                unresolvedAt.isEmpty() ? "" : String.format("; %,d jumps into a bank that could not be determined", unresolvedAt.size())));
    }

    private void traceOnce() {
        code = new boolean[prg.length];
        slotUse = new int[nBanks][nSlots];
        seenTop = new boolean[nBanks];
        precise = new int[prg.length];
        refs.clear(); refTargets.clear(); ptrs.clear(); mainNames.clear(); vectorNames.clear(); unresolvedAt.clear();
        msList.clear(); msIndex.clear(); work.clear(); visited.clear();
        ctxs.clear(); ctxIndex.clear(); ctxPerEntry.clear(); fnFlags.clear();
        jsrSites.clear(); jsrSiteKeys.clear(); tablesDone.clear();
        steps = 0; degraded = false; gaveUp = false;
        int[] first = Arrays.copyOf(baseMap, nSlots + EXT + cells.size());
        Arrays.fill(first, nSlots + EXT, first.length, -1);
        initialMs = intern(first);

        int top = msList.get(initialMs)[nSlots - 1];
        if (top < 0) top = nBanks - 1;
        seenTop[top] = true;
        seedVectors(top, true);

        long lastReport = 0;
        while (true) {
            while (!work.isEmpty()) {
                if (steps >= HARD_BUDGET) { gaveUp = true; work.clear(); break; }
                if (!degraded && steps >= SOFT_BUDGET) {
                    degraded = true;
                    listener.message("Note: very large state space; constants are no longer tracked for the rest of the trace.");
                }
                step(work.pop());
                if (steps - lastReport >= 20000) {
                    lastReport = steps;
                    listener.progress(1 + (int) (58 * (1 - Math.exp(-steps / 250000.0))));
                }
            }
            if (gaveUp || !postPass()) break;
        }
        if (System.getProperty("disasm.debug") != null) {
            HashMap<Integer, Integer> perEntry = new HashMap<>();
            for (Ctx c : ctxs) perEntry.merge(c.entry, 1, Integer::sum);
            StringBuilder sb = new StringBuilder("cells=" + cells + " steps=" + steps + " ctxs=" + ctxs.size() + " ms=" + msList.size() + " top entries:");
            perEntry.entrySet().stream().sorted((p, q) -> q.getValue() - p.getValue()).limit(8)
                    .forEach(en -> sb.append(String.format(" %05X x%d", en.getKey(), en.getValue())));
            listener.message(sb.toString());
        }
        if (gaveUp) listener.message("Note: trace budget reached; some reachable code may have been left as data.");
    }

    private void seedVectors(int bank, boolean primary) {
        int base = Math.min((bank + 1) * bankSize, prg.length) - 6;
        if (base < bank * bankSize) return;
        int ms = patch(initialMs, nSlots - 1, bank);
        int[] m = msList.get(ms);
        String[] names = {"NMI", "RESET", "IRQ"};
        for (int i = 0; i < 3; i++) {
            if (i == 1 && !primary) continue;
            int at = base + i * 2;
            int addr = (prg[at] & 0xFF) | ((prg[at + 1] & 0xFF) << 8);
            int tOff = resolve(m, addr);
            if (tOff < 0) continue;
            if ((i != 1 || !primary) && !plausibleCode(tOff)) continue; //unused IRQ vectors often point at junk
            ptrs.putIfAbsent(at, new Ptr(0, 0, tOff));
            refTargets.add(tOff);
            if (primary) {
                mainNames.computeIfAbsent(tOff, k -> new ArrayList<>()).add(names[i]);
                vectorNames.put(at, names[i]);
            }
            Ctx root = newCtx(tOff, -1, -1, -1, ms);
            root.root = true;
            root.started = true;
            work.push(new Item(addr, -1, -1, -1, ms, 0, root.id));
        }
    }

    private Ctx newCtx(int entry, int a, int x, int y, int ms) {
        Ctx c = new Ctx();
        c.id = ctxs.size();
        c.entry = entry; c.a = a; c.x = x; c.y = y; c.ms = ms;
        ctxs.add(c);
        return c;
    }

    //The context for calling `entry` in this state, generalised once a subroutine has been
    //seen with too many different constant arguments. Null = stop making new ones.
    private Ctx ctxFor(int entry, int a, int x, int y, int ms) {
        CtxKey key = new CtxKey(entry, a, x, y, ms);
        Ctx c = ctxIndex.get(key);
        if (c != null) return c;
        int count = ctxPerEntry.getOrDefault(entry, 0);
        if ((count >= CTX_PRECISE || degraded) && (a >= 0 || x >= 0 || y >= 0)) return ctxFor(entry, -1, -1, -1, ms);
        if (count >= CTX_MAX) return null;
        ctxPerEntry.put(entry, count + 1);
        c = newCtx(entry, a, x, y, ms);
        ctxIndex.put(key, c);
        return c;
    }

    //Looks like code: a short straight-line decode reaches a return or jump without meeting an
    //unofficial opcode or BRK. Used to vet guessed jump-table entries.
    private boolean plausibleCode(int off) {
        int bankEnd = Math.min((off / bankSize + 1) * bankSize, prg.length);
        for (int i = 0; i < 24; i++) {
            if (off >= bankEnd) return false;
            if (code[off]) return true;
            int op = prg[off] & 0xFF;
            if (!OFFICIAL[op] || op == 0x00) return false;
            int len = LEN[MODE[op]];
            if (off + len > bankEnd) return false;
            if (op == 0x60 || op == 0x40 || op == 0x4C || op == 0x6C || op == 0x20) return true; //a JSR may be followed by inline data
            off += len;
        }
        return true;
    }

    private void addRef(int from, int target, int viaAddr) {
        int[] cur = refs.get(from);
        if (cur == null) refs.put(from, new int[]{target});
        else {
            boolean have = false;
            for (int t : cur) if (t == target) { have = true; break; }
            if (!have && cur.length < 8) {
                int[] grown = Arrays.copyOf(cur, cur.length + 1);
                grown[cur.length] = target;
                refs.put(from, grown);
            }
        }
        refTargets.add(target);
        if (viaAddr >= 0x8000 && viaAddr <= 0xFFFF) slotUse[target / bankSize][slotOf(viaAddr)]++;
    }

    private static int nz(int v, boolean wantZ) {
        if (v < 0) return -1;
        return wantZ ? (v == 0 ? 1 : 0) : (v >> 7) & 1;
    }

    private void step(Item it) {
        int[] m = msList.get(it.ms);
        int pc = it.pc;
        if (pc < 0x8000) return; //code in RAM cannot be disassembled statically
        int slot = slotOf(pc);
        int bank = m[slot];
        if (bank < 0) return;
        int off = bank * bankSize + (pc & (bankSize - 1));
        if (off >= prg.length) return;
        //Constants only matter for following bank switches, so they are dropped on boards without
        //PRG banking and at program points that keep arriving with yet another set of values.
        if (degraded || family == F_FIXED || ++precise[off] > PRECISE_VISITS) { it.a = it.x = it.y = it.z = it.n = it.c = -1; }

        long k1 = off | ((long) (it.a + 1) << 24) | ((long) (it.x + 1) << 33) | ((long) (it.y + 1) << 42)
                | ((long) it.depth << 51) | ((long) slot << 55) | ((long) (it.z + 1) << 57) | ((long) (it.n + 1) << 59) | ((long) (it.c + 1) << 61);
        long k2 = (it.ctx & 0xFFFFFFFFL) | ((long) it.ms << 32);
        long h = (k1 * 0x9E3779B97F4A7C15L) ^ Long.rotateLeft(k2 * 0xC2B2AE3D27D4EB4FL, 31);
        h ^= h >>> 32;
        h *= 0xD6E8FEB86659FD93L;
        h ^= h >>> 32;
        if (!visited.add(h)) return;
        steps++;

        int op = prg[off] & 0xFF;
        int mode = MODE[op];
        int len = LEN[mode];
        int bankEnd = Math.min((bank + 1) * bankSize, prg.length);
        if (off + len > bankEnd || JAM[op]) return;
        code[off] = true;
        slotUse[bank][slot]++;
        int top = m[nSlots - 1];
        if (top >= 0 && !seenTop[top]) { seenTop[top] = true; seedVectors(top, false); }

        int operand = len == 2 ? prg[off + 1] & 0xFF : len == 3 ? (prg[off + 1] & 0xFF) | ((prg[off + 2] & 0xFF) << 8) : 0;
        int a = it.a, x = it.x, y = it.y, z = it.z, n = it.n, c = it.c, ms = it.ms, depth = it.depth;
        int h1 = it.h1, h2 = it.h2;
        srcA = it.sa; srcX = it.sx; srcY = it.sy;
        Ctx ctx = ctxs.get(it.ctx);
        String mn = MNEM[op];

        if (!OFFICIAL[op]) {
            if (!mn.equals("NOP")) a = x = y = z = n = c = -1;
            push(pc + len, a, x, y, z, n, c, ms, depth, it.ctx, h1, h2);
            return;
        }

        switch (op) {
            case 0x00: case 0x40: return; //BRK, RTI
            case 0x4C: { //JMP abs
                int tOff = resolve(m, operand);
                if (tOff < 0) { if (operand >= 0x8000) unresolvedAt.add(off); return; }
                addRef(off, tOff, operand);
                push(operand, a, x, y, z, n, c, ms, depth, it.ctx, h1, h2);
                return;
            }
            case 0x6C: { //JMP (ind)
                fnFlags.merge(ctx.entry, FN_IND_JMP, (p, q) -> p | q);
                int pOff = resolve(m, operand);
                if (pOff >= 0 && pOff + 1 < prg.length) {
                    int t = (prg[pOff] & 0xFF) | ((prg[pOff + 1] & 0xFF) << 8);
                    int tOff = resolve(m, t);
                    addRef(off, pOff, operand);
                    if (tOff >= 0) {
                        ptrs.putIfAbsent(pOff, new Ptr(0, 0, tOff));
                        refTargets.add(tOff);
                        slotUse[tOff / bankSize][slotOf(t)]++;
                        push(t, a, x, y, z, n, c, ms, depth, it.ctx, -1, -1);
                    }
                } else if (operand < 0x8000) {
                    jumpTable(h1, h2, false, 0, ms, depth, it.ctx);
                }
                return;
            }
            case 0x20: { //JSR
                int tOff = resolve(m, operand);
                Ctx callee = tOff < 0 ? null : ctxFor(tOff, a, x, y, ms);
                if (tOff >= 0) addRef(off, tOff, operand);
                else if (operand >= 0x8000) unresolvedAt.add(off);
                if (callee == null) { //unknown routine: assume it returns, with nothing known about the registers
                    srcA = srcX = srcY = -1;
                    push(pc + 3, -1, -1, -1, -1, -1, -1, ms, depth, it.ctx, -1, -1);
                    return;
                }
                Caller caller = new Caller((pc + 3) & 0xFFFF, it.ctx, depth, slot, bank);
                if (callee.callerSet.add(caller)) {
                    callee.callers.add(caller);
                    for (int i = 0; i < callee.exits.size(); i++) pushReturn(caller, callee.exits.get(i));
                }
                if (!callee.started) {
                    callee.started = true;
                    Item entry = new Item(operand, callee.a, callee.x, callee.y, callee.ms, 0, callee.id);
                    entry.sa = srcA; entry.sx = srcX; entry.sy = srcY;
                    work.push(entry);
                }
                long siteKey = ((long) off << 40) ^ ((long) ms << 20) ^ it.ctx ^ ((long) depth << 60);
                if (jsrSiteKeys.add(siteKey)) jsrSites.add(new JsrSite((pc + 3) & 0xFFFF, ms, it.ctx, depth, tOff));
                return;
            }
            case 0x60: { //RTS
                if (depth >= 2) { //two bytes pushed in this routine: the RTS is really a jump
                    if (h1 >= 0 && h2 >= 0) jumpTable(h1, h2, true, 1, ms, depth - 2, it.ctx);
                    return;
                }
                if (ctx.root) return;
                long key = (a + 1) | ((long) (x + 1) << 9) | ((long) (y + 1) << 18) | ((long) ms << 27);
                if (ctx.exitSet.add(key)) {
                    int[] exit = {a, x, y, ms};
                    ctx.exits.add(exit);
                    for (int i = 0; i < ctx.callers.size(); i++) pushReturn(ctx.callers.get(i), exit);
                }
                return;
            }
            default: break;
        }

        if (mode == REL) {
            int target = (pc + 2 + (byte) operand) & 0xFFFF;
            int tOff = resolve(m, target);
            if (tOff >= 0) addRef(off, tOff, target);
            int flag;
            boolean want;
            switch (op) {
                case 0x10: flag = n; want = false; break;
                case 0x30: flag = n; want = true; break;
                case 0x90: flag = c; want = false; break;
                case 0xB0: flag = c; want = true; break;
                case 0xD0: flag = z; want = false; break;
                case 0xF0: flag = z; want = true; break;
                default: flag = -1; want = false; break; //BVC/BVS: overflow is not tracked
            }
            boolean taken = flag < 0 || (flag == 1) == want;
            boolean fallsThrough = flag < 0 || (flag == 1) != want;
            if (fallsThrough) push(pc + 2, a, x, y, z, n, c, ms, depth, it.ctx, h1, h2);
            if (taken) push(target, a, x, y, z, n, c, ms, depth, it.ctx, h1, h2);
            return;
        }

        //Memory operands: ROM references become labels, register writes update the bank map
        if (mode == ABS || mode == ABX || mode == ABY) {
            boolean store = mn.equals("STA") || mn.equals("STX") || mn.equals("STY");
            boolean rmw = mn.equals("INC") || mn.equals("DEC") || mn.equals("ASL") || mn.equals("LSR") || mn.equals("ROL") || mn.equals("ROR");
            if (store || rmw) {
                int index = mode == ABX ? x : mode == ABY ? y : 0;
                boolean exact = index >= 0;
                int addr = exact ? (operand + index) & 0xFFFF : operand;
                int val;
                if (store) {
                    val = mn.equals("STA") ? a : mn.equals("STX") ? x : y;
                    int src = mn.equals("STA") ? srcA : mn.equals("STX") ? srcX : srcY;
                    if (val < 0 && src >= 0 && isBankWrite(m, addr)) pendingCells.add(src);
                } else {
                    //a read-modify-write puts the old value on the bus first; MMC1 games reset the
                    //mapper this way (INC on a ROM byte with bit 7 set)
                    int romOff = exact ? resolve(m, addr) : -1;
                    val = family == F_MMC1 && romOff >= 0 ? prg[romOff] & 0xFF : -1;
                }
                ms = applyWrite(ms, addr, exact, val, pc);
            } else {
                int tOff = resolve(m, operand);
                if (tOff >= 0) {
                    addRef(off, tOff, operand);
                    if (op == 0xBD || op == 0xB9 || op == 0xBC || op == 0xBE) { h1 = h2; h2 = tOff; }
                }
            }
        }

        //RAM operands: remember where a register was loaded from, and keep the tracked cells current
        int memVal = -1, memSrc = -1;
        boolean zpMode = mode == ZP || mode == ZPX || mode == ZPY;
        if (zpMode || ((mode == ABS || mode == ABX || mode == ABY) && operand < 0x8000)) {
            int index = mode == ZP || mode == ABS ? 0 : mode == ZPX || mode == ABX ? x : y;
            boolean writes = mn.equals("STA") || mn.equals("STX") || mn.equals("STY") || mn.equals("INC") || mn.equals("DEC")
                    || mn.equals("ASL") || mn.equals("LSR") || mn.equals("ROL") || mn.equals("ROR");
            if (index >= 0) {
                int addr = zpMode ? (operand + index) & 0xFF : (operand + index) & 0xFFFF;
                if (addr < 0x2000) addr &= 0x7FF;
                Integer ci = cellIndex.get(addr);
                if (!writes) {
                    if (index == 0 && (mode == ZP || mode == ABS) && (addr < 0x800 || (addr >= 0x6000 && addr < 0x8000))) memSrc = addr;
                    if (ci != null) memVal = msList.get(ms)[nSlots + EXT + ci];
                } else if (ci != null) {
                    int old = msList.get(ms)[nSlots + EXT + ci];
                    int v;
                    switch (mn) {
                        case "STA": v = a; break;
                        case "STX": v = x; break;
                        case "STY": v = y; break;
                        case "INC": v = old < 0 ? -1 : (old + 1) & 0xFF; break;
                        case "DEC": v = old < 0 ? -1 : (old - 1) & 0xFF; break;
                        default: v = -1; break;
                    }
                    ms = patch(ms, nSlots + EXT + ci, v);
                }
            } else if (writes) { //indexed by an unknown register: any tracked cell in reach is no longer known
                for (int i = 0; i < cells.size(); i++) {
                    int d = cells.get(i) - (operand < 0x2000 ? operand & 0x7FF : operand);
                    if (d >= 0 && d < 256) ms = patch(ms, nSlots + EXT + i, -1);
                }
            }
        }

        boolean imm = mode == IMM;
        switch (mn) {
            case "LDA": a = imm ? operand : memVal; srcA = memSrc; z = nz(a, true); n = nz(a, false); break;
            case "LDX": x = imm ? operand : memVal; srcX = memSrc; z = nz(x, true); n = nz(x, false); break;
            case "LDY": y = imm ? operand : memVal; srcY = memSrc; z = nz(y, true); n = nz(y, false); break;
            case "TAX": x = a; srcX = srcA; z = nz(x, true); n = nz(x, false); break;
            case "TAY": y = a; srcY = srcA; z = nz(y, true); n = nz(y, false); break;
            case "TXA": a = x; srcA = srcX; z = nz(a, true); n = nz(a, false); break;
            case "TYA": a = y; srcA = srcY; z = nz(a, true); n = nz(a, false); break;
            case "TSX": x = -1; srcX = -1; z = n = -1; break;
            case "INX": x = x < 0 ? -1 : (x + 1) & 0xFF; srcX = -1; z = nz(x, true); n = nz(x, false); break;
            case "DEX": x = x < 0 ? -1 : (x - 1) & 0xFF; srcX = -1; z = nz(x, true); n = nz(x, false); break;
            case "INY": y = y < 0 ? -1 : (y + 1) & 0xFF; srcY = -1; z = nz(y, true); n = nz(y, false); break;
            case "DEY": y = y < 0 ? -1 : (y - 1) & 0xFF; srcY = -1; z = nz(y, true); n = nz(y, false); break;
            case "AND": a = imm && a >= 0 ? a & operand : imm && operand == 0 ? 0 : -1; z = nz(a, true); n = nz(a, false); break;
            case "ORA": a = imm && a >= 0 ? a | operand : imm && operand == 0xFF ? 0xFF : -1; z = nz(a, true); n = nz(a, false); break;
            case "EOR": a = imm && a >= 0 ? a ^ operand : -1; z = nz(a, true); n = nz(a, false); break;
            case "ASL":
                if (mode == ACC) { srcA = -1; c = a < 0 ? -1 : a >> 7; a = a < 0 ? -1 : (a << 1) & 0xFF; z = nz(a, true); n = nz(a, false); }
                else z = n = c = -1;
                break;
            case "LSR":
                if (mode == ACC) { c = a < 0 ? -1 : a & 1; a = a < 0 ? -1 : a >> 1; z = nz(a, true); n = nz(a, false); }
                else z = n = c = -1;
                break;
            case "ROL":
                if (mode == ACC && a >= 0 && c >= 0) { int r = ((a << 1) | c) & 0xFF; c = a >> 7; a = r; }
                else { if (mode == ACC) a = -1; c = -1; }
                z = mode == ACC ? nz(a, true) : -1; n = mode == ACC ? nz(a, false) : -1;
                break;
            case "ROR":
                if (mode == ACC && a >= 0 && c >= 0) { int r = (a >> 1) | (c << 7); c = a & 1; a = r; }
                else { if (mode == ACC) a = -1; c = -1; }
                z = mode == ACC ? nz(a, true) : -1; n = mode == ACC ? nz(a, false) : -1;
                break;
            case "ADC": case "SBC": a = -1; srcA = -1; z = n = c = -1; break;
            case "CMP": case "CPX": case "CPY": {
                int r = mn.equals("CMP") ? a : mn.equals("CPX") ? x : y;
                if (imm && r >= 0) { z = r == operand ? 1 : 0; c = r >= operand ? 1 : 0; n = ((r - operand) >> 7) & 1; }
                else z = n = c = -1;
                break;
            }
            case "INC": case "DEC": case "BIT": z = n = -1; break;
            case "CLC": c = 0; break;
            case "SEC": c = 1; break;
            case "PHA": case "PHP": depth = Math.min(depth + 1, 7); break;
            case "PLA": case "PLP":
                if (mn.equals("PLA")) { a = -1; srcA = -1; z = n = -1; } else z = n = c = -1;
                if (depth == 0) fnFlags.merge(ctx.entry, FN_POPS_RETURN, (p, q) -> p | q); //pulling its own return address
                else depth--;
                break;
            default: break; //stores, NOP, flag sets that are not tracked, TXS
        }
        push(pc + len, a, x, y, z, n, c, ms, depth, it.ctx, h1, h2);
    }

    private void push(int pc, int a, int x, int y, int z, int n, int c, int ms, int depth, int ctx, int h1, int h2) {
        Item it = new Item(pc, a, x, y, ms, depth, ctx);
        it.z = z; it.n = n; it.c = c; it.h1 = h1; it.h2 = h2;
        it.sa = srcA; it.sx = srcX; it.sy = srcY;
        work.push(it);
    }

    private void pushReturn(Caller caller, int[] exit) {
        int ms = exit[3];
        //If the routine left the caller's own slot unknown, assume it put the caller's bank back
        if (msList.get(ms)[caller.slot] < 0) ms = patch(ms, caller.slot, caller.bank);
        work.push(new Item(caller.retPc, exit[0], exit[1], exit[2], ms, caller.depth, caller.ctx));
    }

    //A computed jump whose address came from the last two abs,X / abs,Y table loads: either one
    //table of words (the loads are the same table or one byte apart) or split low/high tables.
    private void jumpTable(int h1, int h2, boolean firstIsHigh, int adj, int ms, int depth, int ctx) {
        if (h1 < 0 || h2 < 0) return;
        if (Math.abs(h1 - h2) <= 1) {
            wordTable(Math.min(h1, h2), ms, adj, depth, ctx);
            return;
        }
        int lo = h2, hi = h1;
        if (!firstIsHigh && splitTable(h1, h2, ms, adj, depth, ctx, true) > splitTable(h2, h1, ms, adj, depth, ctx, true)) { lo = h1; hi = h2; }
        splitTable(lo, hi, ms, adj, depth, ctx, false);
    }

    private void wordTable(int base, int ms, int adj, int depth, int ctx) {
        if (base < 0 || !tablesDone.add(((long) base << 32) ^ ((long) ms << 8) ^ adj ^ ((long) ctx << 44))) return;
        int[] m = msList.get(ms);
        int bank = base / bankSize;
        int limit = Math.min((bank + 1) * bankSize, prg.length);
        for (int p = base, count = 0; p + 1 < limit && count < 256; p += 2, count++) {
            if (code[p] || code[p + 1]) break;
            if (p > base && (refTargets.contains(p) || refTargets.contains(p + 1))) break; //something else starts here
            int t = (((prg[p] & 0xFF) | ((prg[p + 1] & 0xFF) << 8)) + adj) & 0xFFFF;
            int tOff = resolve(m, t);
            if (tOff < 0 || !plausibleCode(tOff)) break;
            Ptr existing = ptrs.get(p);
            if (existing != null && existing.type != 0) break;
            ptrs.putIfAbsent(p, new Ptr(0, adj, tOff));
            slotUse[tOff / bankSize][slotOf(t)]++;
            work.push(new Item(t, -1, -1, -1, ms, depth, ctx));
            if (tOff / bankSize == bank && tOff > p + 1 && tOff < limit) limit = tOff; //a table cannot run into its own targets
        }
    }

    private int splitTable(int lo, int hi, int ms, int adj, int depth, int ctx, boolean dryRun) {
        if (!dryRun && !tablesDone.add(((long) lo << 40) ^ ((long) hi << 16) ^ ((long) ms << 4) ^ adj ^ ((long) ctx << 50) ^ Long.MIN_VALUE)) return 0;
        int[] m = msList.get(ms);
        int max = Math.min(Math.abs(lo - hi), 256);
        max = Math.min(max, Math.min((lo / bankSize + 1) * bankSize, prg.length) - lo);
        max = Math.min(max, Math.min((hi / bankSize + 1) * bankSize, prg.length) - hi);
        int count = 0;
        for (int i = 0; i < max; i++) {
            if (code[lo + i] || code[hi + i]) break;
            if (i > 0 && (refTargets.contains(lo + i) || refTargets.contains(hi + i))) break;
            int t = (((prg[lo + i] & 0xFF) | ((prg[hi + i] & 0xFF) << 8)) + adj) & 0xFFFF;
            int tOff = resolve(m, t);
            if (tOff < 0 || !plausibleCode(tOff)) break;
            count++;
            if (dryRun) continue;
            ptrs.putIfAbsent(lo + i, new Ptr(1, adj, tOff));
            ptrs.putIfAbsent(hi + i, new Ptr(2, adj, tOff));
            slotUse[tOff / bankSize][slotOf(t)]++;
            work.push(new Item(t, -1, -1, -1, ms, depth, ctx));
        }
        return count;
    }

    //Once the worklist runs dry: read the inline jump tables behind calls to dispatcher routines,
    //and continue after any call whose routine was never seen returning.
    private boolean postPass() {
        boolean more = false;
        for (int i = 0; i < jsrSites.size(); i++) {
            JsrSite site = jsrSites.get(i);
            int[] m = msList.get(site.ms);
            int retOff = resolve(m, site.retPc);
            if (retOff < 0) continue;
            int flags = fnFlags.getOrDefault(site.callee, 0);
            int before = work.size();
            if ((flags & FN_POPS_RETURN) != 0) {
                if ((flags & FN_IND_JMP) != 0) wordTable(retOff, site.ms, 0, site.depth, site.ctx);
            } else if (!code[retOff]) {
                work.push(new Item(site.retPc, -1, -1, -1, site.ms, site.depth, site.ctx));
            }
            if (work.size() > before) more = true;
        }
        return more;
    }

    //==== layout: bank origins, instruction boundaries, labels ============================

    private int originAddr(int off) { return origin[off / bankSize] + off % bankSize; }

    private void layout() {
        origin = new int[nBanks];
        int[] init = msList.get(initialMs);
        for (int b = 0; b < nBanks; b++) {
            int best = -1, bestUse = 0;
            for (int s = 0; s < nSlots; s++) {
                if (slotUse[b][s] > bestUse) { bestUse = slotUse[b][s]; best = s; }
            }
            if (best < 0) {
                for (int s = nSlots - 1; s >= 0 && best < 0; s--) if (init[s] == b) best = s;
            }
            if (best < 0) best = defaultSlot(b);
            origin[b] = 0x8000 + best * bankSize;
        }

        //Where two decoded instructions overlap (e.g. the "BIT abs" skip trick) the outer one
        //gives way: its first byte becomes data so the inner one keeps its label.
        kind = new byte[prg.length];
        for (int b = 0; b < nBanks; b++) {
            int end = Math.min((b + 1) * bankSize, prg.length);
            int o = b * bankSize;
            while (o < end) {
                if (code[o]) {
                    int len = LEN[MODE[prg[o] & 0xFF]];
                    boolean broken = false;
                    for (int k = 1; k < len; k++) if (code[o + k]) { broken = true; break; }
                    if (!broken) {
                        kind[o] = 1;
                        for (int k = 1; k < len; k++) kind[o + k] = 2;
                        o += len;
                        continue;
                    }
                }
                o++;
            }
        }

        needLabel = new boolean[prg.length];
        for (int o : mainNames.keySet()) needLabel[o] = true;
        for (int o = 0; o < prg.length; o++) {
            if (kind[o] != 1) continue;
            int t = operandTarget(o);
            if (t >= 0) needLabel[t] = true;
        }
        for (Map.Entry<Integer, Ptr> e : ptrs.entrySet()) {
            int t = ptrTarget(e.getKey(), e.getValue());
            if (t >= 0) needLabel[t] = true;
        }
    }

    private int defaultSlot(int b) {
        boolean last = b == nBanks - 1;
        switch (family) {
            case F_UXROM: case F_UN1ROM: case F_MMC1: case F_MMC4: return last ? nSlots - 1 : 0;
            case F_U180: return b == 0 ? 0 : nSlots - 1;
            case F_MMC3: return last ? 3 : b == nBanks - 2 ? 2 : b & 1;
            case F_MMC5: return last ? 3 : b & 1;
            case F_MMC2: return b >= nBanks - 3 ? 3 - (nBanks - 1 - b) : 0;
            default: return 0;
        }
    }

    //The PRG offset an instruction's operand may be written as a label for, or -1. The label
    //must evaluate to exactly the address in the original bytes, so a target only qualifies when
    //its bank is assembled at the slot the instruction addressed it through.
    private int operandTarget(int o) {
        int op = prg[o] & 0xFF;
        if (!OFFICIAL[op]) return -1;
        int mode = MODE[op];
        if (mode != ABS && mode != ABX && mode != ABY && mode != IND && mode != REL) return -1;
        int[] targets = refs.get(o);
        if (targets == null) return -1;
        int want = mode == REL ? (originAddr(o) + 2 + prg[o + 1]) & 0xFFFF : (prg[o + 1] & 0xFF) | ((prg[o + 2] & 0xFF) << 8);
        for (int t : targets) {
            if (mode == REL && t / bankSize != o / bankSize) continue; //a relative branch cannot be linked across segments
            if (kind[t] != 2 && originAddr(t) == want) return t;
        }
        return -1;
    }

    private boolean ptrUsable(int p, Ptr ptr) {
        if (kind[p] != 0) return false;
        if (ptr.type == 0) {
            if (p + 1 >= prg.length || (p + 1) / bankSize != p / bankSize || kind[p + 1] != 0) return false;
            Ptr next = ptrs.get(p + 1);
            if (next != null) return false;
        }
        return true;
    }

    private int ptrTarget(int p, Ptr ptr) {
        if (!ptrUsable(p, ptr) || kind[ptr.target] == 2) return -1;
        int addr = originAddr(ptr.target);
        if (ptr.type == 0) {
            int stored = (prg[p] & 0xFF) | ((prg[p + 1] & 0xFF) << 8);
            return ((stored + ptr.adj) & 0xFFFF) == addr ? ptr.target : -1;
        }
        int want = (addr - ptr.adj) & 0xFFFF;
        int stored = prg[p] & 0xFF;
        return stored == (ptr.type == 1 ? want & 0xFF : want >> 8) ? ptr.target : -1;
    }

    private String labelName(int off) {
        List<String> main = mainNames.get(off);
        if (main != null) return main.get(0);
        return String.format("PRG%02d_%04X", off / bankSize, originAddr(off));
    }

    //==== output ======================================================================

    private static String hex2(int v) { return String.format("$%02X", v & 0xFF); }
    private static String hex4(int v) { return String.format("$%04X", v & 0xFFFF); }

    private String instructionText(int o) {
        int op = prg[o] & 0xFF;
        int mode = MODE[op];
        String mn = MNEM[op];
        int b1 = LEN[mode] > 1 ? prg[o + 1] & 0xFF : 0;
        int word = LEN[mode] > 2 ? b1 | ((prg[o + 2] & 0xFF) << 8) : 0;
        if (!OFFICIAL[op] || op == 0x00) {
            StringBuilder sb = new StringBuilder(".byte ").append(hex2(op));
            for (int k = 1; k < LEN[mode]; k++) sb.append(", ").append(hex2(prg[o + k]));
            return pad(sb.toString()) + "; " + (op == 0x00 ? "BRK" : mn + " (unofficial opcode)");
        }
        int t = operandTarget(o);
        String label = t >= 0 ? labelName(t) : null;
        switch (mode) {
            case IMP: return mn;
            case ACC: return mn + " A";
            case IMM: return mn + " #" + hex2(b1);
            case ZP: return mn + " " + hex2(b1);
            case ZPX: return mn + " " + hex2(b1) + ",X";
            case ZPY: return mn + " " + hex2(b1) + ",Y";
            case IZX: return mn + " (" + hex2(b1) + ",X)";
            case IZY: return mn + " (" + hex2(b1) + "),Y";
            case IND: return mn + " (" + (label != null ? label : hex4(word)) + ")";
            case REL: {
                if (label != null) return mn + " " + label;
                //no label can express this target (it lies in another bank or mid-instruction)
                return pad(".byte " + hex2(op) + ", " + hex2(b1)) + "; " + mn + " " + hex4(originAddr(o) + 2 + (byte) b1);
            }
            default: {
                boolean flow = op == 0x4C || op == 0x20;
                String target;
                if (label != null) target = label;
                else if (word < 0x100 && !flow) target = "a:" + hex4(word); //keep the 3-byte absolute encoding
                else target = hex4(word);
                String text = mn + " " + target + (mode == ABX ? ",X" : mode == ABY ? ",Y" : "");
                if (flow && label == null && word >= 0x8000) text = pad(text) + "; bank could not be determined";
                return text;
            }
        }
    }

    private static String pad(String s) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < 28) sb.append(' ');
        return sb.append(' ').toString();
    }

    private String bankText(int b) {
        String nl = System.lineSeparator();
        int start = b * bankSize, end = Math.min(start + bankSize, prg.length);
        StringBuilder sb = new StringBuilder(bankSize * 6);
        String name = String.format("PRG%02d", b);
        sb.append("; ").append("-".repeat(70)).append(nl);
        sb.append(String.format("; %s   CPU %s-%s   PRG ROM offset $%05X-$%05X", name, hex4(origin[b]), hex4(origin[b] + (end - start) - 1), start, end - 1)).append(nl);
        sb.append("; ").append("-".repeat(70)).append(nl).append(nl);
        sb.append(".segment \"").append(name).append('"').append(nl);

        StringBuilder data = new StringBuilder();
        int dataCount = 0;
        boolean blank = true; //a blank line was just written
        int o = start;
        while (o < end) {
            if (needLabel[o]) {
                if (dataCount > 0) { sb.append(data).append(nl); data.setLength(0); dataCount = 0; }
                if (!blank) sb.append(nl);
                List<String> main = mainNames.get(o);
                if (main != null) for (String s : main) sb.append(s).append(':').append(nl);
                else sb.append(labelName(o)).append(':').append(nl);
                blank = false;
            }
            if (kind[o] == 1) {
                if (dataCount > 0) { sb.append(data).append(nl); data.setLength(0); dataCount = 0; }
                int op = prg[o] & 0xFF;
                sb.append("    ").append(instructionText(o)).append(nl);
                blank = false;
                if (op == 0x60 || op == 0x40 || op == 0x4C || op == 0x6C || op == 0x00) { sb.append(nl); blank = true; }
                o += LEN[MODE[op]];
                continue;
            }
            Ptr ptr = ptrs.get(o);
            if (ptr != null && ptrUsable(o, ptr) && !(ptr.type == 0 && needLabel[o + 1])) {
                int t = ptrTarget(o, ptr);
                if (t >= 0) {
                    if (dataCount > 0) { sb.append(data).append(nl); data.setLength(0); dataCount = 0; }
                    String label = vectorNames.containsKey(o) ? vectorNames.get(o) : labelName(t);
                    String expr = ptr.adj != 0 ? label + "-" + ptr.adj : label;
                    if (ptr.type == 0) sb.append("    .word ").append(expr).append(nl);
                    else sb.append("    .byte ").append(ptr.type == 1 ? '<' : '>').append(ptr.adj != 0 ? "(" + expr + ")" : expr).append(nl);
                    blank = false;
                    o += ptr.type == 0 ? 2 : 1;
                    continue;
                }
            }
            if (dataCount == 0) data.append("    .byte ");
            else data.append(", ");
            data.append(hex2(prg[o]));
            dataCount++;
            blank = false;
            o++;
            if (dataCount == 16) { sb.append(data).append(nl); data.setLength(0); dataCount = 0; }
        }
        if (dataCount > 0) sb.append(data).append(nl);
        return sb.toString();
    }

    private void writeFile(File file, byte[] bytes) throws IOException {
        Files.write(file.toPath(), bytes);
        filesDone++;
        listener.fileCreated(file, bytes.length);
        listener.progress(60 + (int) (39L * filesDone / Math.max(filesTotal, 1)));
    }

    private void writeText(File file, String text) throws IOException {
        writeFile(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private void writeProject() throws IOException {
        String nl = System.lineSeparator();
        File prgDir = new File(projectDir, "PRG");
        File gfxDir = new File(projectDir, "Graphics");
        Files.createDirectories(prgDir.toPath());
        Files.createDirectories(gfxDir.toPath());

        String title = projectFolderName(romFile);
        String base = title.replaceAll("[^A-Za-z0-9_-]+", "_").replaceAll("^_+|_+$", "");
        if (base.isEmpty()) base = "rom";
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

        int chrBanks = chr.length == 0 ? 0 : (chr.length + chrBankSize - 1) / chrBankSize;
        filesTotal = nBanks + chrBanks + 4 + (trainer.length > 0 ? 1 : 0) + (trailing.length > 0 ? 1 : 0);

        for (int b = 0; b < nBanks; b++) {
            writeText(new File(prgDir, String.format("PRG%02d.asm", b)), bankText(b));
        }
        String chrFormat = "CHR%0" + Math.max(2, String.valueOf(Math.max(chrBanks - 1, 0)).length()) + "d.chr";
        for (int b = 0; b < chrBanks; b++) {
            int from = b * chrBankSize;
            writeFile(new File(gfxDir, String.format(chrFormat, b)), Arrays.copyOfRange(chr, from, Math.min(from + chrBankSize, chr.length)));
        }
        if (trainer.length > 0) writeFile(new File(projectDir, "trainer.bin"), trainer);
        if (trailing.length > 0) writeFile(new File(projectDir, "trailing.bin"), trailing);

        //---- main source: header, the PRG banks in ROM order, then the graphics ----
        //CHR is linked in 8KB pages so no segment outgrows the 6502's 64KB address space.
        int chrPages = (chr.length + 8191) / 8192;
        StringBuilder main = new StringBuilder();
        main.append("; ").append(title).append(nl);
        main.append("; Disassembled by NES Emulator from \"").append(romFile.getName()).append("\" (CRC32 ").append(String.format("%08X", romCrc)).append(")").append(nl);
        main.append("; Build with ").append(windows ? "build.bat" : "./build.sh").append(" - see README.txt").append(nl).append(nl);
        main.append(".segment \"HEADER\"").append(nl).append("    .byte ");
        for (int i = 0; i < header.length; i++) main.append(i > 0 ? ", " : "").append(hex2(header[i]));
        main.append(nl).append(nl);
        if (trainer.length > 0) main.append(".segment \"TRAINER\"").append(nl).append("    .incbin \"trainer.bin\"").append(nl).append(nl);
        for (int b = 0; b < nBanks; b++) main.append(String.format(".include \"PRG/PRG%02d.asm\"", b)).append(nl);
        for (int page = 0; page < chrPages; page++) {
            main.append(nl).append(String.format(".segment \"CHRPAGE%02d\"", page)).append(nl);
            int pageEnd = Math.min((page + 1) * 8192, chr.length);
            for (int from = page * 8192; from < pageEnd; from += chrBankSize) {
                main.append("    .incbin \"Graphics/").append(String.format(chrFormat, from / chrBankSize)).append('"').append(nl);
            }
        }
        if (trailing.length > 0) main.append(nl).append(".segment \"TRAILING\"").append(nl).append("    .incbin \"trailing.bin\"").append(nl);
        writeText(new File(projectDir, base + ".asm"), main.toString());

        //---- linker configuration ----
        StringBuilder mem = new StringBuilder(), seg = new StringBuilder();
        cfgArea(mem, seg, "HEADER", 0, header.length, nl);
        if (trainer.length > 0) cfgArea(mem, seg, "TRAINER", 0x7000, trainer.length, nl);
        for (int b = 0; b < nBanks; b++) {
            cfgArea(mem, seg, String.format("PRG%02d", b), origin[b], Math.min(bankSize, prg.length - b * bankSize), nl);
        }
        for (int page = 0; page < chrPages; page++) {
            cfgArea(mem, seg, String.format("CHRPAGE%02d", page), 0, Math.min(8192, chr.length - page * 8192), nl);
        }
        if (trailing.length > 0) cfgArea(mem, seg, "TRAILING", 0, trailing.length, nl);
        StringBuilder cfg = new StringBuilder();
        cfg.append("# ld65 linker configuration for \"").append(title).append('"').append(nl);
        cfg.append("# Lays the segments out in the order they appear in the .nes file: iNES header,").append(nl);
        cfg.append("# each PRG bank at the CPU address it runs from, then the CHR graphics.").append(nl).append(nl);
        cfg.append("MEMORY {").append(nl).append(mem).append("}").append(nl).append(nl);
        cfg.append("SEGMENTS {").append(nl).append(seg).append("}").append(nl);
        writeText(new File(projectDir, base + ".cfg"), cfg.toString());

        //---- build script for the OS the emulator is running on ----
        File script;
        if (windows) {
            script = new File(projectDir, "build.bat");
            String s = String.join("\r\n",
                    "@echo off",
                    "rem Assembles " + base + ".asm back into " + base + ".nes with ca65/ld65 (the cc65 suite).",
                    "setlocal",
                    "cd /d \"%~dp0\"",
                    "if exist \"%CC65_HOME%\\bin\\ca65.exe\" set \"PATH=%CC65_HOME%\\bin;%PATH%\"",
                    "where ca65 >nul 2>nul",
                    "if errorlevel 1 goto missing",
                    "ca65 \"" + base + ".asm\" -o \"" + base + ".o\"",
                    "if errorlevel 1 goto failed",
                    "ld65 -C \"" + base + ".cfg\" \"" + base + ".o\" -o \"" + base + ".nes\"",
                    "if errorlevel 1 goto failed",
                    "del \"" + base + ".o\"",
                    "echo.",
                    "echo Built " + base + ".nes",
                    "goto done",
                    ":missing",
                    "echo ca65 was not found. Install cc65 and add its bin folder to PATH,",
                    "echo or set CC65_HOME to the cc65 folder. See README.txt.",
                    "goto done",
                    ":failed",
                    "echo.",
                    "echo Build FAILED.",
                    ":done",
                    "pause",
                    "");
            writeFile(script, s.getBytes(StandardCharsets.UTF_8));
        } else {
            script = new File(projectDir, "build.sh");
            String s = String.join("\n",
                    "#!/bin/sh",
                    "# Assembles " + base + ".asm back into " + base + ".nes with ca65/ld65 (the cc65 suite).",
                    "cd \"$(dirname \"$0\")\" || exit 1",
                    "if [ -n \"$CC65_HOME\" ] && [ -x \"$CC65_HOME/bin/ca65\" ]; then PATH=\"$CC65_HOME/bin:$PATH\"; fi",
                    "if ! command -v ca65 >/dev/null 2>&1; then",
                    "    echo \"ca65 was not found. Install cc65 (see README.txt).\"",
                    "    exit 1",
                    "fi",
                    "ca65 \"" + base + ".asm\" -o \"" + base + ".o\" || { echo \"Build FAILED.\"; exit 1; }",
                    "ld65 -C \"" + base + ".cfg\" \"" + base + ".o\" -o \"" + base + ".nes\" || { echo \"Build FAILED.\"; exit 1; }",
                    "rm -f \"" + base + ".o\"",
                    "echo \"Built " + base + ".nes\"",
                    "");
            writeFile(script, s.getBytes(StandardCharsets.UTF_8));
            script.setExecutable(true, false);
        }

        writeText(new File(projectDir, "README.txt"), readme(title, base, windows, chrBanks, nl));
    }

    private static void cfgArea(StringBuilder mem, StringBuilder seg, String name, int start, int size, String nl) {
        mem.append(String.format("    %-10s start = $%04X, size = $%04X, type = ro, file = %%O, fill = yes, fillval = $FF;", name + ":", start, size)).append(nl);
        seg.append(String.format("    %-10s load = %s, type = ro;", name + ":", name)).append(nl);
    }

    private String readme(String title, String base, boolean windows, int chrBanks, String nl) {
        String script = windows ? "build.bat" : "build.sh";
        List<String> t = new ArrayList<>();
        t.add(title + " - disassembly");
        t.add("=".repeat(Math.max(title.length() + 14, 20)));
        t.add("");
        t.add("Generated by NES Emulator from \"" + romFile.getName() + "\".");
        t.add(String.format("Original file: %,d bytes, CRC32 %08X. Building this project reproduces it byte for byte.",
                header.length + trainer.length + prg.length + chr.length + trailing.length, romCrc));
        t.add("");
        t.add("WHAT IS IN THIS FOLDER");
        t.add("----------------------");
        t.add("  " + base + ".asm     Main source file: iNES header, then includes everything below.");
        t.add("  " + base + ".cfg     Linker configuration for ld65 (where each bank goes in the ROM).");
        t.add("  " + script + "      Build script for " + (windows ? "Windows" : "macOS / Linux") + ".");
        t.add(String.format("  PRG%s           The program, one .asm file per %dKB PRG bank (PRG00.asm ... PRG%02d.asm).", File.separator, bankSize / 1024, nBanks - 1));
        t.add(chrBanks > 0
                ? String.format("  Graphics%s      The tile graphics in 8KB .chr files: two pattern tables each, a full PPU load (%d file%s).", File.separator, chrBanks, chrBanks == 1 ? "" : "s")
                : "  Graphics" + File.separator + "      Empty: this game uses CHR RAM, its graphics are inside the PRG data.");
        if (trainer.length > 0) t.add("  trainer.bin    The 512-byte trainer from the original file.");
        if (trailing.length > 0) t.add("  trailing.bin   Extra bytes that followed the ROM data in the original file.");
        t.add("");
        t.add("1. INSTALL CA65 (part of the cc65 suite)");
        t.add("----------------------------------------");
        if (windows) {
            t.add("  a. Download the Windows snapshot from https://cc65.github.io (\"Windows Snapshot\"),");
            t.add("     or from https://sourceforge.net/projects/cc65/files/cc65-snapshot-win32.zip");
            t.add("  b. Extract the zip to a folder such as C:\\cc65 (so that C:\\cc65\\bin\\ca65.exe exists).");
            t.add("  c. Add C:\\cc65\\bin to your PATH: Start > \"Edit the system environment variables\" >");
            t.add("     Environment Variables > Path > Edit > New > C:\\cc65\\bin. Open a new terminal afterwards.");
            t.add("     (Alternatively set an environment variable CC65_HOME=C:\\cc65; build.bat looks there too.)");
            t.add("  d. Check it: open Command Prompt and run   ca65 --version");
        } else {
            t.add("  macOS (Homebrew):        brew install cc65");
            t.add("  Debian / Ubuntu:         sudo apt install cc65");
            t.add("  Fedora:                  sudo dnf install cc65");
            t.add("  Arch:                    sudo pacman -S cc65");
            t.add("  From source:             https://github.com/cc65/cc65  (make, then add its bin folder to PATH)");
            t.add("  Check it:                ca65 --version");
        }
        t.add("");
        t.add("2. INSTALL THE .CFG FILE");
        t.add("------------------------");
        t.add("  Copy " + base + ".cfg into the \"cfg\" folder of your cc65 installation:");
        if (windows) {
            t.add("      C:\\cc65\\cfg\\" + base + ".cfg        (the cfg folder sits next to cc65's bin folder)");
        } else {
            t.add("      /usr/share/cc65/cfg/" + base + ".cfg                 (Linux packages)");
            t.add("      $(brew --prefix)/share/cc65/cfg/" + base + ".cfg     (Homebrew)");
            t.add("      <cc65 folder>/cfg/" + base + ".cfg                   (built from source)");
        }
        t.add("  ld65 searches the current folder first and its own cfg folder second, so the build also");
        t.add("  works with the copy that is already here. If you edit the layout, edit the copy ld65 finds");
        t.add("  first (the one in this folder, if you leave it here).");
        t.add("");
        t.add("3. COMPILE THE ROM");
        t.add("------------------");
        if (windows) t.add("  Double-click build.bat (or run it from a terminal in this folder).");
        else t.add("  In a terminal in this folder:   ./build.sh      (run  chmod +x build.sh  first if needed)");
        t.add("  It runs these two commands and leaves " + base + ".nes in this folder:");
        t.add("");
        t.add("      ca65 " + base + ".asm -o " + base + ".o");
        t.add("      ld65 -C " + base + ".cfg " + base + ".o -o " + base + ".nes");
        t.add("");
        t.add("READING THE SOURCE");
        t.add("------------------");
        t.add("  * RESET, NMI and IRQ are the three entry points named by the vectors at $FFFA-$FFFF.");
        t.add("  * Every other label is PRGbb_AAAA: bb is the PRG bank (decimal, counting from 00) and AAAA");
        t.add("    the CPU address of the first byte it marks. PRG02_B124 is address $B124 in bank PRG02.");
        t.add("  * The disassembler started at the vectors and followed every path the program counter can");
        t.add("    take. Bytes it reached are instructions; everything else is kept as .byte data. Data can");
        t.add("    still be code that is only reached through a computed jump the tracer could not follow.");
        t.add("  * An operand left as a plain address with the comment \"bank could not be determined\" is a");
        t.add("    jump into switchable memory where the bank mapped at that moment is not known statically.");
        t.add("  * Unofficial opcodes are written as .byte with the mnemonic in a comment, because ca65 does");
        t.add("    not assemble them by default.");
        t.add("  * Addresses are written exactly as in the ROM. Before moving code around, turn the raw");
        t.add("    addresses and .byte pointer data that refer to it into labels, or they will go stale.");
        t.add("");
        return String.join(nl, t);
    }

    //Command-line entry for testing: java Disassembler <rom.nes> <output folder>
    public static void main(String[] args) throws IOException {
        if (args.length < 2) { System.err.println("usage: Disassembler <rom.nes> <output folder>"); return; }
        File rom = new File(args[0]);
        File out = new File(args[1], projectFolderName(rom));
        Files.createDirectories(out.toPath());
        long t0 = System.currentTimeMillis();
        final int[] files = {0};
        new Disassembler(rom, out, new Listener() {
            @Override public void progress(int percent) {}
            @Override public void fileCreated(File file, long bytes) { files[0]++; }
            @Override public void message(String text) { System.out.println(text); }
        }).run();
        System.out.println(files[0] + " files written to " + out + " in " + (System.currentTimeMillis() - t0) + " ms");
    }
}
