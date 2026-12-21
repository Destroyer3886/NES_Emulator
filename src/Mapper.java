import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

//Base class for every board: owns the register state and decides which physical ROM/RAM byte
//(if any) answers each bus access, via four 8KB PRG slots and eight 1KB CHR slots whose bank
//numbers wrap to the ROM size like real address lines. cpuRead()/cpuPeek() return -1 for open
//bus, and only the *Read methods may have side effects (PCM sampling, IRQ acks, CHR latches,
//scanline detection) - the *Peek variants are for debug viewers.
public abstract class Mapper {
    protected Cartridge cart;
    protected CPU cpu;
    protected byte[] prgRom;
    protected byte[] chrMem;      //CHR ROM, or CHR RAM when chrIsRam
    protected boolean chrIsRam;
    protected byte[] prgRam;      //may be zero-length when the board has no work RAM
    protected int submapper;

    //Byte offsets into prgRom for each 8KB CPU slot, and into chrMem for each 1KB PPU slot
    protected final int[] prgOffset = new int[4];
    protected final int[] chrOffset = new int[8];
    //Physical 1KB nametable page for each logical table: 0/1 are the console's CIRAM, 2/3 the
    //extra 2KB on a four-screen board.
    protected final int[] ntPage = {0, 1, 0, 1};

    protected boolean prgRamEnabled = true;
    protected boolean prgRamWritable = true;
    protected int prgRamOffset = 0; //bank offset for the $6000-$7FFF window

    void init(Cartridge cart) {
        this.cart = cart;
        this.prgRom = cart.prgRom;
        this.chrMem = cart.chrMem;
        this.chrIsRam = cart.chrIsRam;
        this.prgRam = cart.prgRam;
        this.submapper = cart.submapper;
        setMirroring(cart.headerMirroring());
    }

    public void connectCPU(CPU cpu) { this.cpu = cpu; }

    //Power-on state: registers to their documented (or conventional) reset values and
    //the PRG/CHR slot tables rebuilt from them.
    public abstract void reset();

    //Reset button. The cartridge connector carries no reset line, so nearly every board keeps its state;
    //only boards that detect the CPU's reset sequence themselves react.
    public void softReset() {}

    //The cartridge is being taken out: let go of anything outside the emulation (network connections)
    public void powerOff() {}

    //True for boards that also answer reads below $4020 (inside the console's own register area)
    public boolean watchesIoArea() { return false; }

    public abstract String name();

    //---- bank helpers --------------------------------------------------------------
    protected static int wrap(int bank, int count) {
        if (count <= 0) return 0;
        if ((count & (count - 1)) == 0) return bank & (count - 1);
        return ((bank % count) + count) % count;
    }
    protected int prgCount8k() { return prgRom.length / 8192; }
    protected int prgCount16k() { return prgRom.length / 16384; }
    protected int prgCount32k() { return Math.max(prgRom.length / 32768, 1); }
    protected int chrCount1k() { return chrMem.length / 1024; }

    protected void setPrg8k(int slot, int bank) { prgOffset[slot] = wrap(bank, prgCount8k()) * 8192; }
    protected void setPrg16k(int half, int bank) {
        int b = wrap(bank, prgCount16k()) * 16384;
        prgOffset[half * 2] = b;
        prgOffset[half * 2 + 1] = b + 8192;
    }
    protected void setPrg32k(int bank) {
        int b = wrap(bank, prgCount32k()) * 32768;
        for (int i = 0; i < 4; i++) prgOffset[i] = (b + i * 8192) % Math.max(prgRom.length, 1);
    }
    protected void setChr1k(int slot, int bank) { chrOffset[slot] = wrap(bank, chrCount1k()) * 1024; }
    protected void setChr2k(int slot2k, int bank) {
        int b = wrap(bank, chrMem.length / 2048) * 2048;
        chrOffset[slot2k * 2] = b;
        chrOffset[slot2k * 2 + 1] = b + 1024;
    }
    protected void setChr4k(int half, int bank) {
        int b = wrap(bank, chrMem.length / 4096) * 4096;
        for (int i = 0; i < 4; i++) chrOffset[half * 4 + i] = b + i * 1024;
    }
    protected void setChr8k(int bank) {
        int b = wrap(bank, chrMem.length / 8192) * 8192;
        for (int i = 0; i < 8; i++) chrOffset[i] = (b + i * 1024) % Math.max(chrMem.length, 1);
    }

    protected void setMirroring(Cartridge.MirrorMode m) {
        switch (m) {
            case HORIZONTAL: ntPage[0] = 0; ntPage[1] = 0; ntPage[2] = 1; ntPage[3] = 1; break;
            case VERTICAL: ntPage[0] = 0; ntPage[1] = 1; ntPage[2] = 0; ntPage[3] = 1; break;
            case SINGLE_SCREEN_LOW: ntPage[0] = ntPage[1] = ntPage[2] = ntPage[3] = 0; break;
            case SINGLE_SCREEN_HIGH: ntPage[0] = ntPage[1] = ntPage[2] = ntPage[3] = 1; break;
            case FOUR_SCREEN: ntPage[0] = 0; ntPage[1] = 1; ntPage[2] = 2; ntPage[3] = 3; break;
        }
    }

    //Best-fit mirroring summary for display and the Precise Tracing diff; per-table boards
    //(TxSROM, MMC5) may fit no mode, reported as FOUR_SCREEN.
    public Cartridge.MirrorMode mirrorMode() {
        int a = ntPage[0], b = ntPage[1], c = ntPage[2], d = ntPage[3];
        if (a == 0 && b == 0 && c == 1 && d == 1) return Cartridge.MirrorMode.HORIZONTAL;
        if (a == 0 && b == 1 && c == 0 && d == 1) return Cartridge.MirrorMode.VERTICAL;
        if (a == 0 && b == 0 && c == 0 && d == 0) return Cartridge.MirrorMode.SINGLE_SCREEN_LOW;
        if (a == 1 && b == 1 && c == 1 && d == 1) return Cartridge.MirrorMode.SINGLE_SCREEN_HIGH;
        return Cartridge.MirrorMode.FOUR_SCREEN;
    }

    //---- CPU side ------------------------------------------------------------------
    public int cpuRead(int addr) {
        if (addr >= 0x8000) return prgRom[prgOffset[(addr >> 13) & 3] + (addr & 0x1FFF)] & 0xFF;
        if (addr >= 0x6000 && prgRam.length > 0 && prgRamEnabled) return prgRam[prgRamIndex(addr)] & 0xFF;
        return -1;
    }
    public int cpuPeek(int addr) { return cpuRead(addr); }

    protected int prgRamIndex(int addr) { return (prgRamOffset + (addr & 0x1FFF)) % prgRam.length; }

    public void cpuWrite(int addr, int data) {
        if (addr >= 0x8000) writeRegister(addr, data & 0xFF);
        else if (addr >= 0x6000) writePrgRam(addr, data & 0xFF);
    }
    protected void writePrgRam(int addr, int data) {
        if (prgRam.length > 0 && prgRamEnabled && prgRamWritable) prgRam[prgRamIndex(addr)] = (byte) data;
    }
    //$8000-$FFFF writes: the mapper's own registers (discrete boards decode only R/W + /ROMSEL)
    protected void writeRegister(int addr, int data) {}

    //Discrete-board bus conflict: the ROM is still enabled during the write, so the latch sees
    //data AND the ROM byte (the ROM wins on zeros).
    protected int busConflict(int addr, int data) {
        return data & (prgRom[prgOffset[(addr >> 13) & 3] + (addr & 0x1FFF)] & 0xFF);
    }

    //Writes to $2000-$3FFF, seen by boards that snoop the CPU bus for PPU register
    //writes (MMC5 watches PPUCTRL/PPUMASK).
    public void cpuBusSnoop(int addr, int data) {}
    //One CPU (M2) cycle elapsed - for boards with cycle-counting timers or audio.
    public void cpuClock() {}

    //---- PPU side ------------------------------------------------------------------
    protected int chrLookup(int addr) { return chrMem[chrOffset[(addr >> 10) & 7] + (addr & 0x3FF)] & 0xFF; }
    public int chrRead(int addr) { return chrLookup(addr); }
    public int chrPeek(int addr) { return chrLookup(addr); }
    public void chrWrite(int addr, int data) {
        if (chrIsRam) chrMem[chrOffset[(addr >> 10) & 7] + (addr & 0x3FF)] = (byte) data;
    }

    protected int ntIndex(int addr) { return ntPage[(addr >> 10) & 3] * 1024 + (addr & 0x3FF); }
    //Nametable space ($2000-$2FFF). ciram is the PPU's own 4KB nametable RAM.
    public int ntRead(int addr, byte[] ciram) { return ciram[ntIndex(addr)] & 0xFF; }
    public int ntPeek(int addr, byte[] ciram) { return ciram[ntIndex(addr)] & 0xFF; }
    public void ntWrite(int addr, int data, byte[] ciram) { ciram[ntIndex(addr)] = (byte) data; }

    //PPU address line A12 changed level (MMC3-style scanline counters). See PPU.setBusA12().
    public void ppuA12(boolean high) {}

    //Expansion audio, on the same scale as APU.getOutputSample()'s 0..~1 output
    public double audioOutput() { return 0.0; }

    //---- state (TAS greenzone snapshots) --------------------------------------------
    public void saveState(DataOutputStream out) throws IOException {
        for (int v : prgOffset) out.writeInt(v);
        for (int v : chrOffset) out.writeInt(v);
        for (int v : ntPage) out.writeInt(v);
        out.writeBoolean(prgRamEnabled);
        out.writeBoolean(prgRamWritable);
        out.writeInt(prgRamOffset);
    }
    public void loadState(DataInputStream in) throws IOException {
        for (int i = 0; i < 4; i++) prgOffset[i] = in.readInt();
        for (int i = 0; i < 8; i++) chrOffset[i] = in.readInt();
        for (int i = 0; i < 4; i++) ntPage[i] = in.readInt();
        prgRamEnabled = in.readBoolean();
        prgRamWritable = in.readBoolean();
        prgRamOffset = in.readInt();
    }

    //---- debug / Precise Tracing ----------------------------------------------------
    //8KB PRG ROM bank index behind each CPU slot (-1 = PRG RAM or unmapped)
    public int[] debugPrgBanks() {
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) out[i] = prgOffset[i] / 8192;
        return out;
    }
    //1KB CHR bank index behind each PPU slot
    public int[] debugChrBanks() {
        int[] out = new int[8];
        for (int i = 0; i < 8; i++) out[i] = chrOffset[i] / 1024;
        return out;
    }
    //Per-slot annotation for the bank table ("fixed (last)", "R6", ...)
    public String[] debugPrgNotes() { return new String[]{"", "", "", ""}; }
    //One-line explanation of what a CPU write to a mapper register does, or null
    public String describeWrite(int addr, int data) { return null; }
    //Free-form register dump appended below the bank table
    public String describeState() { return ""; }

    protected static String hex2(int v) { return String.format("$%02X", v & 0xFF); }
}
