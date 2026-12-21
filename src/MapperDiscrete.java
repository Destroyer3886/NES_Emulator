import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

//Nintendo's discrete-logic boards: a 74-series latch (or nothing) clocked only from /ROMSEL
//and R/W, so the ROM is still enabled during writes and the latch captures (data AND ROM byte).
//NES 2.0 submapper 1 = no bus conflicts, 2 = conflicts; submapper 0 defaults to the licensed board.

//Mapper 0: NROM-128/NROM-256 (and Family BASIC's NROM with 2-8KB of work RAM)
class MapperNROM extends Mapper {
    //NROM-368 (homebrew): 46KB of PRG visible at $4800-$FFFF; the image stores it as three 16KB units laid
    //over $4000-$FFFF, of which the console's own registers hide the first 2KB.
    private boolean nrom368() { return prgRom.length == 49152; }
    @Override public String name() { return nrom368() ? "NROM-368" : prgRom.length > 16384 ? "NROM-256" : "NROM-128"; }
    @Override public int cpuRead(int addr) {
        if (nrom368()) return addr >= 0x4800 ? prgRom[addr - 0x4000] & 0xFF : -1;
        return super.cpuRead(addr);
    }
    @Override public void reset() {
        if (nrom368()) { for (int i = 0; i < 4; i++) prgOffset[i] = 0x4000 + i * 8192; }
        else {
            setPrg16k(0, 0);
            setPrg16k(1, 1); //wraps to bank 0 on NROM-128, mirroring $8000 at $C000
        }
        setChr8k(0);
        setMirroring(cart.headerMirroring());
    }
    @Override public String describeWrite(int addr, int data) { return "Write to PRG ROM: ignored on NROM"; }
}

//Mappers 2 (UNROM/UOROM), 94 (UN1ROM) and 180 (UNROM variant, Crazy Climber):
//16KB PRG bank select, CHR RAM.
class MapperUxROM extends Mapper {
    private final int id;
    private int bank = 0;
    MapperUxROM(int id) { this.id = id; }

    @Override public String name() {
        switch (id) {
            case 94: return "UN1ROM";
            case 180: return "UNROM (reversed, mapper 180)";
            default: return prgRom.length > 131072 ? "UOROM" : "UNROM";
        }
    }
    private boolean busConflicts() { return submapper != 1; } //all three Nintendo boards have them

    @Override public void reset() {
        bank = 0;
        setChr8k(0);
        setMirroring(cart.headerMirroring());
        apply();
    }
    private void apply() {
        if (id == 180) { setPrg16k(0, 0); setPrg16k(1, bank); }
        else { setPrg16k(0, bank); setPrg16k(1, -1); }
    }
    @Override protected void writeRegister(int addr, int data) {
        if (busConflicts()) data = busConflict(addr, data);
        bank = id == 94 ? (data >> 2) & 0x07 : data & 0x0F;
        apply();
    }
    @Override public String[] debugPrgNotes() {
        return id == 180 ? new String[]{"  fixed (first)", "  fixed (first)", "  switchable", "  switchable"}
                : new String[]{"  switchable", "  switchable", "  fixed (last)", "  fixed (last)"};
    }
    @Override public String describeWrite(int addr, int data) {
        int eff = busConflicts() ? busConflict(addr, data) : data;
        String conflict = eff != data ? String.format(" (bus conflict with ROM byte %s -> %s)", hex2(prgRom[prgOffset[(addr >> 13) & 3] + (addr & 0x1FFF)]), hex2(eff)) : "";
        return String.format("%s PRG bank select = %d%s", name(), id == 94 ? (eff >> 2) & 7 : eff & 0x0F, conflict);
    }
    @Override public void saveState(DataOutputStream out) throws IOException { super.saveState(out); out.writeInt(bank); }
    @Override public void loadState(DataInputStream in) throws IOException { super.loadState(in); bank = in.readInt(); }
}

//Mapper 3 (CNROM) and 185 (CNROM with the CHR-disable copy protection): 8KB CHR bank
//select, fixed 32KB PRG.
class MapperCNROM extends Mapper {
    private final boolean protection;
    private int latch = 0;
    private boolean chrEnabled = true;
    MapperCNROM(boolean protection) { this.protection = protection; }

    @Override public String name() { return protection ? "CNROM (CHR-disable protection, mapper 185)" : "CNROM"; }
    private boolean busConflicts() { return submapper != 1; }

    @Override public void reset() {
        latch = 0;
        chrEnabled = !protection; //a mapper-185 game must write the "right" value first
        setPrg32k(0);
        setChr8k(0);
        setMirroring(cart.headerMirroring());
    }
    @Override protected void writeRegister(int addr, int data) {
        if (busConflicts()) data = busConflict(addr, data);
        latch = data;
        setChr8k(data & 0x03);
        if (protection) {
            //Security diodes compare two data bits against the board wiring: NES 2.0 submappers 4-7
            //give the pattern, submapper 0 uses a heuristic that covers every known cartridge.
            if (submapper >= 4 && submapper <= 7) chrEnabled = (data & 0x03) == (submapper - 4);
            else chrEnabled = (data & 0x0F) != 0 && data != 0x13;
        }
    }
    @Override public int chrRead(int addr) { return chrEnabled ? chrLookup(addr) : 0xFF; } //disabled ROM: PPU open bus
    @Override public int chrPeek(int addr) { return chrEnabled ? chrLookup(addr) : 0xFF; }
    @Override public String describeWrite(int addr, int data) {
        int eff = busConflicts() ? busConflict(addr, data) : data;
        String s = String.format("CNROM CHR bank select = %d", eff & 3);
        if (eff != data) s += String.format(" (bus conflict: wrote %s, ROM byte %s)", hex2(data), hex2(prgRom[prgOffset[(addr >> 13) & 3] + (addr & 0x1FFF)]));
        if (protection) s += chrEnabled ? "; CHR enabled" : "; CHR disabled by protection";
        return s;
    }
    @Override public String describeState() { return String.format("Latch %s%s%n", hex2(latch), protection ? (chrEnabled ? ", CHR enabled" : ", CHR DISABLED") : ""); }
    @Override public void saveState(DataOutputStream out) throws IOException { super.saveState(out); out.writeInt(latch); out.writeBoolean(chrEnabled); }
    @Override public void loadState(DataInputStream in) throws IOException { super.loadState(in); latch = in.readInt(); chrEnabled = in.readBoolean(); }
}

//Mapper 7: AMROM/ANROM/AOROM, 32KB PRG bank select + single-screen nametable select. Only some
//revisions have bus conflicts and no licensed game depends on them, so they're emulated only
//for NES 2.0 submapper 2.
class MapperAxROM extends Mapper {
    private int latch = 0;
    @Override public String name() { return prgRom.length > 131072 ? "AOROM" : "ANROM/AMROM"; }
    @Override public void reset() {
        latch = 0;
        setPrg32k(0);
        setChr8k(0);
        setMirroring(Cartridge.MirrorMode.SINGLE_SCREEN_LOW);
    }
    @Override protected void writeRegister(int addr, int data) {
        if (submapper == 2) data = busConflict(addr, data);
        latch = data;
        setPrg32k(data & 0x0F);
        setMirroring((data & 0x10) != 0 ? Cartridge.MirrorMode.SINGLE_SCREEN_HIGH : Cartridge.MirrorMode.SINGLE_SCREEN_LOW);
    }
    @Override public String describeWrite(int addr, int data) {
        return String.format("AxROM: 32KB PRG bank %d, nametable %s", data & 0x0F, (data & 0x10) != 0 ? "$2400 (upper)" : "$2000 (lower)");
    }
    @Override public String describeState() { return String.format("Latch %s%n", hex2(latch)); }
    @Override public void saveState(DataOutputStream out) throws IOException { super.saveState(out); out.writeInt(latch); }
    @Override public void loadState(DataInputStream in) throws IOException { super.loadState(in); latch = in.readInt(); }
}

//Mapper 13: CPROM (Videomation). 32KB fixed PRG, 16KB CHR RAM: $0000-$0FFF fixed to the
//first 4KB, $1000-$1FFF selects one of four 4KB pages.
class MapperCPROM extends Mapper {
    private int latch = 0;
    @Override public String name() { return "CPROM"; }
    @Override public void reset() {
        latch = 0;
        setPrg32k(0);
        setChr4k(0, 0);
        setChr4k(1, 0);
        setMirroring(cart.headerMirroring());
    }
    @Override protected void writeRegister(int addr, int data) {
        if (submapper != 1) data = busConflict(addr, data);
        latch = data;
        setChr4k(1, data & 0x03);
    }
    @Override public String describeWrite(int addr, int data) { return String.format("CPROM: $1000-$1FFF = CHR RAM page %d", data & 3); }
    @Override public String describeState() { return String.format("Latch %s%n", hex2(latch)); }
    @Override public void saveState(DataOutputStream out) throws IOException { super.saveState(out); out.writeInt(latch); }
    @Override public void loadState(DataInputStream in) throws IOException { super.loadState(in); latch = in.readInt(); }
}

//Mapper 34: Nintendo's BNROM (32KB PRG latch at $8000-$FFFF, CHR RAM, bus conflicts) and AVE's
//NINA-001 (CHR ROM, PRG RAM, registers at $7FFD-$7FFF inside the RAM). NES 2.0 submapper
//1 = NINA-001, 2 = BNROM; otherwise CHR ROM presence tells them apart.
class MapperBNROM extends Mapper {
    private boolean nina;
    private int prgBank = 0, chr0 = 0, chr1 = 0;
    @Override public String name() { return nina ? "NINA-001 (mapper 34)" : "BNROM"; }
    @Override void init(Cartridge cart) {
        super.init(cart);
        nina = submapper == 1 || (submapper == 0 && !chrIsRam);
    }
    @Override public void reset() {
        prgBank = chr0 = chr1 = 0;
        setMirroring(cart.headerMirroring());
        apply();
    }
    private void apply() {
        setPrg32k(prgBank);
        if (nina) { setChr4k(0, chr0); setChr4k(1, chr1); } else setChr8k(0);
    }
    @Override protected void writeRegister(int addr, int data) {
        if (nina) return; //NINA-001 has no registers in ROM space
        data = busConflict(addr, data);
        prgBank = data & 0x03;
        apply();
    }
    @Override protected void writePrgRam(int addr, int data) {
        super.writePrgRam(addr, data);
        if (!nina) return;
        switch (addr) {
            case 0x7FFD: prgBank = data & 0x01; apply(); break;
            case 0x7FFE: chr0 = data & 0x0F; apply(); break;
            case 0x7FFF: chr1 = data & 0x0F; apply(); break;
            default: break;
        }
    }
    @Override public String describeWrite(int addr, int data) {
        if (nina) {
            if (addr == 0x7FFD) return String.format("NINA-001: 32KB PRG bank %d (also stored in PRG RAM)", data & 1);
            if (addr == 0x7FFE) return String.format("NINA-001: $0000-$0FFF = CHR 4KB bank %d (also stored in PRG RAM)", data & 0x0F);
            if (addr == 0x7FFF) return String.format("NINA-001: $1000-$1FFF = CHR 4KB bank %d (also stored in PRG RAM)", data & 0x0F);
            return addr >= 0x8000 ? "Write to PRG ROM: ignored on NINA-001" : null;
        }
        if (addr >= 0x8000) return String.format("BNROM: 32KB PRG bank %d", busConflict(addr, data) & 3);
        return null;
    }
    @Override public String describeState() { return nina ? String.format("PRG %d, CHR %d/%d%n", prgBank, chr0, chr1) : String.format("PRG bank %d%n", prgBank); }
    @Override public void saveState(DataOutputStream out) throws IOException { super.saveState(out); out.writeInt(prgBank); out.writeInt(chr0); out.writeInt(chr1); }
    @Override public void loadState(DataInputStream in) throws IOException { super.loadState(in); prgBank = in.readInt(); chr0 = in.readInt(); chr1 = in.readInt(); }
}

//Mapper 66: GNROM/MHROM. One latch: bits 4-5 pick a 32KB PRG bank, bits 0-1 an 8KB
//CHR bank. Bus conflicts on the Nintendo boards.
class MapperGxROM extends Mapper {
    private int latch = 0;
    @Override public String name() { return prgRom.length <= 65536 && chrMem.length <= 16384 ? "MHROM" : "GNROM"; }
    @Override public void reset() {
        latch = 0;
        setPrg32k(0);
        setChr8k(0);
        setMirroring(cart.headerMirroring());
    }
    @Override protected void writeRegister(int addr, int data) {
        if (submapper != 1) data = busConflict(addr, data);
        latch = data;
        setPrg32k((data >> 4) & 0x03);
        setChr8k(data & 0x03);
    }
    @Override public String describeWrite(int addr, int data) {
        int eff = submapper != 1 ? busConflict(addr, data) : data;
        return String.format("GxROM: 32KB PRG bank %d, 8KB CHR bank %d%s", (eff >> 4) & 3, eff & 3, eff != data ? " (after bus conflict)" : "");
    }
    @Override public String describeState() { return String.format("Latch %s%n", hex2(latch)); }
    @Override public void saveState(DataOutputStream out) throws IOException { super.saveState(out); out.writeInt(latch); }
    @Override public void loadState(DataInputStream in) throws IOException { super.loadState(in); latch = in.readInt(); }
}
