import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

//Boards outside Nintendo's own catalogue that the test-ROM collection in res/Emulator Tests depends on.

//Mapper 11: Color Dreams. One latch over $8000-$FFFF: bits 0-1 pick a 32KB PRG bank, bits 4-7 an
//8KB CHR bank. The 74LS377 sits on the bus with the ROM still enabled, so writes suffer bus conflicts.
class MapperColorDreams extends Mapper {
    private int latch = 0;
    @Override public String name() { return "Color Dreams (mapper 11)"; }
    @Override public void reset() {
        latch = 0;
        setPrg32k(0);
        setChr8k(0);
        setMirroring(cart.headerMirroring());
    }
    @Override protected void writeRegister(int addr, int data) {
        if (submapper != 1) data = busConflict(addr, data);
        latch = data;
        setPrg32k(data & 0x03);
        setChr8k((data >> 4) & 0x0F);
    }
    @Override public String describeWrite(int addr, int data) {
        int eff = submapper != 1 ? busConflict(addr, data) : data;
        return String.format("Color Dreams: 32KB PRG bank %d, 8KB CHR bank %d%s", eff & 3, (eff >> 4) & 0x0F, eff != data ? " (after bus conflict)" : "");
    }
    @Override public String describeState() { return String.format("Latch %s%n", hex2(latch)); }
    @Override public void saveState(DataOutputStream out) throws IOException { super.saveState(out); out.writeInt(latch); }
    @Override public void loadState(DataInputStream in) throws IOException { super.loadState(in); latch = in.readInt(); }
}

//Mapper 22: Konami VRC2a. Two switchable 8KB PRG banks at $8000/$A000 (the last two banks are fixed above
//them), eight 1KB CHR banks each written as a low and a high nibble, and a mirroring bit. On this board
//revision the register address lines are swapped (CPU A1 drives the chip's A0 and vice versa) and the
//chip's lowest CHR bank output is left unconnected, so every CHR bank number is used shifted right by one.
class MapperVRC2a extends Mapper {
    private int prg0 = 0, prg1 = 0, mirror = 0;
    private final int[] chr = new int[8];
    @Override public String name() { return "VRC2a (mapper 22)"; }
    @Override public void reset() {
        prg0 = prg1 = mirror = 0;
        java.util.Arrays.fill(chr, 0);
        apply();
    }
    private void apply() {
        setPrg8k(0, prg0);
        setPrg8k(1, prg1);
        setPrg8k(2, -2);
        setPrg8k(3, -1);
        for (int i = 0; i < 8; i++) setChr1k(i, chr[i] >> 1);
        setMirroring((mirror & 1) != 0 ? Cartridge.MirrorMode.HORIZONTAL : Cartridge.MirrorMode.VERTICAL);
    }
    @Override protected void writeRegister(int addr, int data) {
        int sub = ((addr & 2) >> 1) | ((addr & 1) << 1); //A0/A1 swapped
        switch (addr & 0xF000) {
            case 0x8000: prg0 = data & 0x1F; break;
            case 0x9000: mirror = data & 0x01; break; //VRC2 only latches bit 0
            case 0xA000: prg1 = data & 0x1F; break;
            case 0xB000: case 0xC000: case 0xD000: case 0xE000: {
                int idx = ((addr >> 12) - 0xB) * 2 + (sub >> 1);
                if ((sub & 1) == 0) chr[idx] = (chr[idx] & 0xF0) | (data & 0x0F);
                else chr[idx] = (chr[idx] & 0x0F) | ((data & 0x0F) << 4);
                break;
            }
            default: break;
        }
        apply();
    }
    @Override public String[] debugPrgNotes() { return new String[]{"  $8000 reg", "  $A000 reg", "  fixed (second last)", "  fixed (last)"}; }
    @Override public String describeState() {
        return String.format("PRG %d/%d, mirroring %s%nCHR regs %s%n", prg0, prg1, (mirror & 1) != 0 ? "horizontal" : "vertical", java.util.Arrays.toString(chr));
    }
    @Override public void saveState(DataOutputStream out) throws IOException {
        super.saveState(out);
        out.writeInt(prg0); out.writeInt(prg1); out.writeInt(mirror);
        for (int v : chr) out.writeInt(v);
    }
    @Override public void loadState(DataInputStream in) throws IOException {
        super.loadState(in);
        prg0 = in.readInt(); prg1 = in.readInt(); mirror = in.readInt();
        for (int i = 0; i < 8; i++) chr[i] = in.readInt();
    }
}

//Mapper 28: Action 53 (homebrew multicart board). A register-select latch at $5000-$5FFF chooses which
//of four registers a write to $8000-$FFFF reaches: $00 CHR RAM bank, $01 inner PRG bank, $80 mode
//(mirroring, PRG layout, outer bank size) and $81 outer PRG bank. 32KB of CHR RAM, no bus conflicts.
class MapperAction53 extends Mapper {
    private int select = 0, chrBank = 0, inner = 0, mode = 0, outer = 0;
    @Override public String name() { return "Action 53 (mapper 28)"; }
    @Override public void reset() {
        //Only the outer bank is guaranteed at power-on (all ones, so the last 16KB sits at $C000)
        select = 0; chrBank = 0; inner = 0x0F; mode = 0x0C; outer = 0x3F;
        apply();
    }
    private void apply() {
        setChr8k(chrBank & 0x03);
        int size = (mode >> 4) & 0x03;
        int mask = (2 << size) - 1; //inner bank bits that replace outer bank bits, in 16KB units
        int out16 = outer << 1;
        int lo, hi;
        switch ((mode >> 2) & 0x03) {
            case 2: //$8000 fixed to the outer bank's first 16KB, $C000 switchable
                lo = out16;
                hi = (out16 & ~mask) | (inner & mask);
                break;
            case 3: //$8000 switchable, $C000 fixed to the outer bank's last 16KB
                lo = (out16 & ~mask) | (inner & mask);
                hi = out16 | 1;
                break;
            default: //32KB banks
                lo = (out16 & ~mask) | ((inner << 1) & mask);
                hi = lo | 1;
                break;
        }
        setPrg16k(0, lo);
        setPrg16k(1, hi);
        switch (mode & 0x03) {
            case 0: setMirroring(Cartridge.MirrorMode.SINGLE_SCREEN_LOW); break;
            case 1: setMirroring(Cartridge.MirrorMode.SINGLE_SCREEN_HIGH); break;
            case 2: setMirroring(Cartridge.MirrorMode.VERTICAL); break;
            default: setMirroring(Cartridge.MirrorMode.HORIZONTAL); break;
        }
    }
    @Override public void cpuWrite(int addr, int data) {
        if (addr >= 0x5000 && addr <= 0x5FFF) { select = data & 0x81; return; }
        super.cpuWrite(addr, data);
    }
    @Override protected void writeRegister(int addr, int data) {
        switch (select) {
            case 0x00:
                chrBank = data & 0x03;
                if ((mode & 0x02) == 0) mode = (mode & ~0x01) | ((data >> 4) & 0x01); //one-screen select rides on bit 4
                break;
            case 0x01:
                inner = data & 0x0F;
                if ((mode & 0x02) == 0) mode = (mode & ~0x01) | ((data >> 4) & 0x01);
                break;
            case 0x80: mode = data & 0x3F; break;
            default: outer = data & 0x3F; break;
        }
        apply();
    }
    @Override public String describeWrite(int addr, int data) {
        if (addr >= 0x5000 && addr <= 0x5FFF) return String.format("Action 53: select register %s", hex2(data & 0x81));
        if (addr < 0x8000) return null;
        switch (select) {
            case 0x00: return String.format("Action 53: CHR RAM bank %d", data & 3);
            case 0x01: return String.format("Action 53: inner PRG bank %d", data & 0x0F);
            case 0x80: return String.format("Action 53: mode %s (mirroring %d, PRG mode %d, outer size %dKB)", hex2(data), data & 3, (data >> 2) & 3, 32 << ((data >> 4) & 3));
            default: return String.format("Action 53: outer PRG bank %d", data & 0x3F);
        }
    }
    @Override public String describeState() { return String.format("Select %s, CHR %d, inner %d, mode %s, outer %d%n", hex2(select), chrBank, inner, hex2(mode), outer); }
    @Override public void saveState(DataOutputStream out) throws IOException {
        super.saveState(out);
        out.writeInt(select); out.writeInt(chrBank); out.writeInt(inner); out.writeInt(mode); out.writeInt(outer);
    }
    @Override public void loadState(DataInputStream in) throws IOException {
        super.loadState(in);
        select = in.readInt(); chrBank = in.readInt(); inner = in.readInt(); mode = in.readInt(); outer = in.readInt();
    }
}
