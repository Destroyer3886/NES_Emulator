import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

//Mapper 1: Nintendo MMC1 (SxROM family) and mapper 155 (MMC1A, whose PRG RAM can't be disabled
//by the PRG register): a serial chip where five $8000-$FFFF writes shift in one bit each (the
//fifth latching into the register picked by address bits 14-13), bit 7 resets the shifter and
//forces PRG mode 3, and writes on consecutive CPU cycles are ignored after the first (RMW
//instructions write twice; Bill & Ted's Excellent Video Game Adventure needs this). The CHR
//registers' upper bits also drive SNROM's PRG RAM /CE (bit 4), SUROM/SXROM's PRG A18 (bit 4) and
//SOROM/SXROM's PRG RAM bank (bits 2-3), taken from whichever CHR register PPU A12 currently
//selects, so the mapper follows A12 from its own PPU-side reads (Bregalad's mmc1_a12 test uses
//the SNROM WRAM disable as a sprite-fetch detector).
class MapperMMC1 extends Mapper {
    private final boolean mmc1a;

    private int shift = 0, shiftCount = 0;
    private int control = 0x0C, chr0 = 0, chr1 = 0, prg = 0;
    private boolean ppuA12 = false; //level of PPU A12 at the last CHR/nametable fetch
    private long lastWriteCycle = -10;

    MapperMMC1(boolean mmc1a) { this.mmc1a = mmc1a; }

    @Override public String name() {
        if (mmc1a) return "MMC1A (mapper 155)";
        if (prgRom.length >= 524288) return prgRam.length >= 32768 ? "SXROM (MMC1)" : "SUROM (MMC1)";
        if (chrIsRam) {
            if (prgRam.length >= 16384) return "SOROM (MMC1)";
            return prgRam.length > 0 ? "SNROM (MMC1)" : "SGROM (MMC1)";
        }
        return prgRam.length > 0 ? "SKROM (MMC1)" : "SLROM (MMC1)";
    }

    @Override public void reset() {
        shift = 0; shiftCount = 0;
        control = 0x0C; chr0 = 0; chr1 = 0; prg = 0;
        ppuA12 = false;
        lastWriteCycle = -10;
        apply();
    }

    @Override protected void writeRegister(int addr, int data) {
        long cycle = cpu != null ? cpu.totalCycles : 0;
        boolean consecutive = cycle == lastWriteCycle + 1;
        lastWriteCycle = cycle;
        if (consecutive) return;

        if ((data & 0x80) != 0) {
            shift = 0; shiftCount = 0;
            control |= 0x0C;
            apply();
            return;
        }
        shift |= (data & 0x01) << shiftCount;
        shiftCount++;
        if (shiftCount < 5) return;
        int value = shift & 0x1F;
        switch ((addr >> 13) & 0x03) {
            case 0: control = value; break;
            case 1: chr0 = value; break;
            case 2: chr1 = value; break;
            default: prg = value; break;
        }
        shift = 0; shiftCount = 0;
        apply();
    }

    private boolean chr4kMode() { return (control & 0x10) != 0; }
    //The register whose upper bits reach the PRG/RAM address lines right now
    private int extraBitsReg() { return chr4kMode() && ppuA12 ? chr1 : chr0; }

    //Every PPU-side read tells the chip where A12 sits; when that flips the selected CHR
    //register, the PRG RAM enable / PRG A18 / RAM bank outputs follow immediately.
    private void noteA12(boolean a12) {
        if (a12 == ppuA12) return;
        ppuA12 = a12;
        if (chr4kMode() && ((chr0 ^ chr1) & 0x1C) != 0) apply();
    }
    @Override public int chrRead(int addr) { noteA12((addr & 0x1000) != 0); return chrLookup(addr); }
    @Override public int ntRead(int addr, byte[] ciram) { noteA12(false); return super.ntRead(addr, ciram); }
    private boolean has512kPrg() { return prgRom.length >= 524288; }

    private void apply() {
        switch (control & 0x03) {
            case 0: setMirroring(Cartridge.MirrorMode.SINGLE_SCREEN_LOW); break;
            case 1: setMirroring(Cartridge.MirrorMode.SINGLE_SCREEN_HIGH); break;
            case 2: setMirroring(Cartridge.MirrorMode.VERTICAL); break;
            default: setMirroring(Cartridge.MirrorMode.HORIZONTAL); break;
        }

        int extra = extraBitsReg();
        int prgBase16 = has512kPrg() && (extra & 0x10) != 0 ? 16 : 0;
        int ramBanks = prgRam.length / 8192;
        if (ramBanks >= 4) prgRamOffset = ((extra >> 2) & 0x03) * 8192;
        else if (ramBanks == 2) prgRamOffset = ((extra >> 3) & 0x01) * 8192;
        else prgRamOffset = 0;

        boolean ramDisabledByChr = chrIsRam && !has512kPrg() && ramBanks == 1 && (extra & 0x10) != 0; //SNROM
        boolean ramDisabledByPrg = !mmc1a && (prg & 0x10) != 0;
        prgRamEnabled = !ramDisabledByChr && !ramDisabledByPrg;
        prgRamWritable = true;

        int bank = prg & 0x0F;
        switch ((control >> 2) & 0x03) {
            case 0: case 1: {
                int b = (bank & 0x0E) | prgBase16;
                setPrg16k(0, b);
                setPrg16k(1, b + 1);
                break;
            }
            case 2:
                setPrg16k(0, prgBase16);
                setPrg16k(1, prgBase16 | bank);
                break;
            default:
                setPrg16k(0, prgBase16 | bank);
                setPrg16k(1, prgBase16 | 0x0F);
                break;
        }

        if (chr4kMode()) {
            setChr4k(0, chr0);
            setChr4k(1, chr1);
        } else {
            setChr8k(chr0 >> 1);
        }
    }

    @Override public String[] debugPrgNotes() {
        switch ((control >> 2) & 0x03) {
            case 0: case 1: return new String[]{"  32KB switch", "  32KB switch", "  32KB switch", "  32KB switch"};
            case 2: return new String[]{"  fixed (first)", "  fixed (first)", "  switchable", "  switchable"};
            default: return new String[]{"  switchable", "  switchable", "  fixed (last)", "  fixed (last)"};
        }
    }

    @Override public String describeWrite(int addr, int data) {
        long cycle = cpu != null ? cpu.totalCycles : 0;
        if ((data & 0x80) != 0) return "MMC1 reset: shift register cleared, PRG mode forced to 3 (fixed last bank at $C000)";
        String reg;
        switch ((addr >> 13) & 3) {
            case 0: reg = "control"; break;
            case 1: reg = "CHR bank 0"; break;
            case 2: reg = "CHR bank 1"; break;
            default: reg = "PRG bank"; break;
        }
        //shiftCount has already advanced when this runs after the write
        if (shiftCount == 0) {
            switch ((addr >> 13) & 3) {
                case 0: return String.format("MMC1 control = %s: mirroring %s, PRG mode %d, CHR %s", hex2(control),
                        new String[]{"1-screen low", "1-screen high", "vertical", "horizontal"}[control & 3], (control >> 2) & 3, chr4kMode() ? "4KB" : "8KB");
                case 1: return String.format("MMC1 CHR bank 0 = %s%s", hex2(chr0), extraNote(chr0));
                case 2: return String.format("MMC1 CHR bank 1 = %s%s", hex2(chr1), extraNote(chr1));
                default: return String.format("MMC1 PRG bank = %d%s", prg & 0x0F, mmc1a ? "" : ((prg & 0x10) != 0 ? ", PRG RAM disabled" : ", PRG RAM enabled"));
            }
        }
        return String.format("MMC1 serial write bit %d (%d of 5) toward %s register", data & 1, shiftCount, reg);
    }
    private String extraNote(int v) {
        if (has512kPrg()) return (v & 0x10) != 0 ? " (PRG upper 256KB)" : " (PRG lower 256KB)";
        if (chrIsRam && prgRam.length == 8192) return (v & 0x10) != 0 ? " (bit 4: PRG RAM disabled)" : "";
        if (prgRam.length > 8192) return String.format(" (PRG RAM bank %d)", prgRamOffset / 8192);
        return "";
    }

    @Override public String describeState() {
        return String.format("control %s  chr0 %s  chr1 %s  prg %s  shift %d bits%s%n", hex2(control), hex2(chr0), hex2(chr1), hex2(prg), shiftCount,
                prgRam.length > 0 ? (prgRamEnabled ? "  PRG RAM on" : "  PRG RAM off") : "");
    }

    @Override public void saveState(DataOutputStream out) throws IOException {
        super.saveState(out);
        out.writeInt(shift); out.writeInt(shiftCount);
        out.writeInt(control); out.writeInt(chr0); out.writeInt(chr1); out.writeInt(prg);
        out.writeBoolean(ppuA12); out.writeLong(lastWriteCycle);
    }
    @Override public void loadState(DataInputStream in) throws IOException {
        super.loadState(in);
        shift = in.readInt(); shiftCount = in.readInt();
        control = in.readInt(); chr0 = in.readInt(); chr1 = in.readInt(); prg = in.readInt();
        ppuA12 = in.readBoolean(); lastWriteCycle = in.readLong();
    }

    //Accessors for the NES-EVENT subclass
    protected int control() { return control; }
    protected int chr0() { return chr0; }
    protected int prgReg() { return prg; }
}

//Mapper 105: NES-EVENT (Nintendo World Championships 1990), an MMC1 whose CHR register drives a
//PRG latch and a 30-bit cycle counter: bit 4 = 1 holds the counter at zero and clears the IRQ,
//bit 3 = 0 selects 32KB banking in the first 128KB (bits 1-2), 1 normal MMC1 banking in the
//second 128KB. The IRQ fires after (dip | 0x10) << 25 cycles (~5.3 minutes at the default DIP
//of 4), and the board is locked to the first 32KB until bit 4 has been seen set then cleared.
class MapperEvent extends MapperMMC1 {
    private int dipSwitches = 4;
    private int initState = 0; //0 = waiting for bit 4 set, 1 = waiting for it cleared, 2 = running
    private int irqCounter = 0;
    private boolean irqPending = false;

    MapperEvent() { super(false); }
    @Override public String name() { return "NES-EVENT (MMC1 + timer)"; }

    @Override public void reset() {
        initState = 0; irqCounter = 0; irqPending = false;
        super.reset();
        applyEvent();
        if (cpu != null) cpu.clearMapperIRQ();
    }

    @Override protected void writeRegister(int addr, int data) {
        super.writeRegister(addr, data);
        int r = chr0();
        if (initState == 0 && (r & 0x10) != 0) initState = 1;
        else if (initState == 1 && (r & 0x10) == 0) initState = 2;
        if ((r & 0x10) != 0) { irqCounter = 0; irqPending = false; if (cpu != null) cpu.clearMapperIRQ(); }
        applyEvent();
    }

    private void applyEvent() {
        int r = chr0();
        setChr8k(0);
        if (initState != 2) { setPrg32k(0); return; }
        if ((r & 0x08) == 0) {
            setPrg32k((r >> 1) & 0x03);
        } else {
            int bank = prgReg() & 0x07;
            switch ((control() >> 2) & 0x03) {
                case 0: case 1: setPrg16k(0, 8 | (bank & 0x06)); setPrg16k(1, 8 | (bank & 0x06) | 1); break;
                case 2: setPrg16k(0, 8); setPrg16k(1, 8 | bank); break;
                default: setPrg16k(0, 8 | bank); setPrg16k(1, 8 | 7); break;
            }
        }
    }

    @Override public void cpuClock() {
        if ((chr0() & 0x10) != 0) return;
        irqCounter++;
        if (!irqPending && irqCounter >= ((dipSwitches | 0x10) << 25)) {
            irqPending = true;
            if (cpu != null) cpu.raiseMapperIRQ();
        }
    }

    @Override public String describeState() {
        return super.describeState() + String.format("EVENT: init %d, timer %d / %d, IRQ %s, DIP %d%n", initState, irqCounter, (dipSwitches | 0x10) << 25, irqPending ? "pending" : "clear", dipSwitches);
    }
    @Override public void saveState(DataOutputStream out) throws IOException {
        super.saveState(out);
        out.writeInt(initState); out.writeInt(irqCounter); out.writeBoolean(irqPending);
    }
    @Override public void loadState(DataInputStream in) throws IOException {
        super.loadState(in);
        initState = in.readInt(); irqCounter = in.readInt(); irqPending = in.readBoolean();
        applyEvent();
        if (cpu != null) { if (irqPending) cpu.raiseMapperIRQ(); else cpu.clearMapperIRQ(); }
    }
}
