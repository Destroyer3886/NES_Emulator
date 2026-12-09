import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

//Mapper 4: Nintendo MMC3 (TxROM) and the relatives sharing its register file ($8000 bank select:
//bits 0-2 target R0-R7, bit 6 PRG layout, bit 7 CHR layout; $8001 bank data, $A000 mirroring,
//$A001 PRG RAM protect, $C000 IRQ latch, $C001 IRQ reload, $E000 IRQ disable+ack, $E001 IRQ
//enable): submapper 1 = MMC6 (HKROM: 1KB internal RAM at $7000-$7FFF with per-512B read/write
//enables, $8000 bit 5 = RAM enable), submapper 4 = MMC3A (a reload to zero does not fire the
//IRQ), mapper 118 = TxSROM (CHR bank bit 7 drives CIRAM A10 per nametable, $A000 unused), mapper
//119 = TQROM (CHR bank bit 6 selects 8KB CHR RAM over the 64KB ROM per 1KB slot), mapper 206 =
//Namco 108 on DxROM (no mode bits, mirroring control, PRG RAM or IRQ).
class MapperMMC3 extends Mapper {
    private final int id;
    private boolean mmc6, revA;

    private int bankSelect = 0;
    private final int[] bankRegs = new int[8]; //R0-R7, raw values as last written
    private int mirrorReg = 0;
    private int ramProtect = 0; //$A001 as written
    private int irqLatch = 0;
    private int irqCounter = 0;
    private boolean irqReloadFlag = false;
    private boolean irqEnabled = false;
    //A12 edge filter: the counter only clocks on a rise that follows A12 sitting low across three
    //M2 (CPU) cycles, which is what keeps the 8-dot fetch pattern of a pattern table at $1000 from
    //clocking it 42 times a scanline.
    private static final int A12_LOW_M2_CYCLES = 3;
    private boolean a12High = false;
    private int a12LowM2 = A12_LOW_M2_CYCLES;

    //TQROM: which 1KB CHR slots currently point at the on-board CHR RAM
    private final boolean[] chrSlotRam = new boolean[8];
    private byte[] tqChrRam = new byte[0];

    MapperMMC3(int id) { this.id = id; }

    @Override void init(Cartridge cart) {
        super.init(cart);
        mmc6 = id == 4 && submapper == 1;
        //MMC3A and the MMC6 share the "old" IRQ behavior (blargg's 6-MMC6 test confirms it on HKROM)
        revA = id == 4 && (submapper == 4 || mmc6);
        if (id == 119) tqChrRam = new byte[8192];
    }

    @Override public String name() {
        switch (id) {
            case 118: return "TxSROM (MMC3, CHR-controlled mirroring)";
            case 119: return "TQROM (MMC3, CHR ROM + RAM)";
            case 206: return "DxROM (Namco 108)";
            default:
                if (mmc6) return "HKROM (MMC6)";
                if (revA) return "TxROM (MMC3A)";
                if (cart.fourScreen) return "TVROM/TR1ROM (MMC3, four-screen)";
                return prgRam.length > 0 ? "TKROM/TSROM (MMC3)" : "TLROM/TGROM (MMC3)";
        }
    }

    @Override public void reset() {
        bankSelect = 0;
        java.util.Arrays.fill(bankRegs, 0);
        mirrorReg = 0;
        ramProtect = 0;
        irqLatch = 0; irqCounter = 0; irqReloadFlag = false; irqEnabled = false;
        a12High = false; a12LowM2 = A12_LOW_M2_CYCLES;
        ramProtectNeverWritten = true;
        if (tqChrRam.length > 0) java.util.Arrays.fill(tqChrRam, (byte) 0);
        prgRamEnabled = true;
        prgRamWritable = true;
        apply();
    }

    private void apply() {
        //PRG: $A000-$BFFF is always R7; one of $8000/$C000 is R6 and the other is fixed
        //to the second-to-last bank (bankSelect bit 6); $E000-$FFFF is always the last bank.
        boolean swap = id != 206 && (bankSelect & 0x40) != 0;
        int r6 = bankRegs[6] & 0x3F, r7 = bankRegs[7] & 0x3F;
        setPrg8k(swap ? 2 : 0, r6);
        setPrg8k(1, r7);
        setPrg8k(swap ? 0 : 2, -2);
        setPrg8k(3, -1);

        //CHR: two 2KB windows (R0, R1) and four 1KB windows (R2-R5); bankSelect bit 7
        //swaps which half of $0000-$1FFF gets which.
        boolean invert = id != 206 && (bankSelect & 0x80) != 0;
        for (int slot = 0; slot < 8; slot++) {
            int seg = invert ? slot ^ 4 : slot;
            int bank;
            switch (seg) {
                case 0: bank = bankRegs[0] & 0xFE; break;
                case 1: bank = (bankRegs[0] & 0xFE) | 1; break;
                case 2: bank = bankRegs[1] & 0xFE; break;
                case 3: bank = (bankRegs[1] & 0xFE) | 1; break;
                default: bank = bankRegs[seg - 2]; break;
            }
            if (id == 119) {
                chrSlotRam[slot] = (bank & 0x40) != 0;
                if (chrSlotRam[slot]) chrOffset[slot] = (bank & 0x07) * 1024;
                else setChr1k(slot, bank & 0x3F);
            } else {
                setChr1k(slot, bank);
            }
        }

        //Nametables
        if (id == 118) {
            //CIRAM A10 comes from bit 7 of whichever CHR register serves the $0000-$0FFF
            //half in the current layout, so each logical nametable follows "its" register.
            if (!invert) {
                ntPage[0] = ntPage[1] = (bankRegs[0] >> 7) & 1;
                ntPage[2] = ntPage[3] = (bankRegs[1] >> 7) & 1;
            } else {
                for (int i = 0; i < 4; i++) ntPage[i] = (bankRegs[2 + i] >> 7) & 1;
            }
        } else if (cart.fourScreen || id == 206) {
            setMirroring(cart.headerMirroring());
        } else {
            setMirroring((mirrorReg & 0x01) != 0 ? Cartridge.MirrorMode.HORIZONTAL : Cartridge.MirrorMode.VERTICAL);
        }

        //PRG RAM
        if (!mmc6) {
            prgRamEnabled = (ramProtect & 0x80) != 0 || ramProtectNeverWritten;
            prgRamWritable = (ramProtect & 0x40) == 0;
        }
    }
    //Real MMC3 PRG RAM is enabled at power-on until $A001 says otherwise (the previous
    //implementation behaved this way and games depend on it)
    private boolean ramProtectNeverWritten = true;

    @Override protected void writeRegister(int addr, int data) {
        if (id == 206) {
            if (addr >= 0xA000) return; //Namco 108 decodes only $8000-$9FFF
            if ((addr & 1) == 0) bankSelect = data & 0x07; else bankRegs[bankSelect & 0x07] = data;
            apply();
            return;
        }
        switch (addr & 0xE001) {
            case 0x8000: bankSelect = data; break;
            case 0x8001: bankRegs[bankSelect & 0x07] = data; break;
            case 0xA000: mirrorReg = data; break;
            case 0xA001:
                if (mmc6 && (bankSelect & 0x20) == 0) return; //MMC6: ignored while RAM is disabled
                ramProtect = data; ramProtectNeverWritten = false; break;
            case 0xC000: irqLatch = data; break;
            case 0xC001: irqReloadFlag = true; break;
            case 0xE000:
                irqEnabled = false;
                if (cpu != null) cpu.clearMapperIRQ(); //writing here also acknowledges any pending IRQ
                break;
            case 0xE001: irqEnabled = true; break;
        }
        apply();
    }

    //---- PRG RAM: standard 8KB, or MMC6's 1KB with per-half read/write enables --------
    @Override public int cpuRead(int addr) {
        if (addr >= 0x8000) return super.cpuRead(addr);
        if (addr < 0x6000) return -1;
        if (!mmc6) return super.cpuRead(addr);
        if (addr < 0x7000 || (bankSelect & 0x20) == 0 || prgRam.length == 0) return -1;
        boolean upperHalf = (addr & 0x200) != 0;
        boolean readLo = (ramProtect & 0x20) != 0, readHi = (ramProtect & 0x80) != 0;
        boolean thisHalf = upperHalf ? readHi : readLo;
        if (!thisHalf) return (readLo || readHi) ? 0 : -1;
        return prgRam[(addr & 0x3FF) % prgRam.length] & 0xFF;
    }
    @Override protected void writePrgRam(int addr, int data) {
        if (!mmc6) { super.writePrgRam(addr, data); return; }
        if (addr < 0x7000 || (bankSelect & 0x20) == 0 || prgRam.length == 0) return;
        boolean upperHalf = (addr & 0x200) != 0;
        boolean writeOk = upperHalf ? (ramProtect & 0x40) != 0 : (ramProtect & 0x10) != 0;
        if (writeOk) prgRam[(addr & 0x3FF) % prgRam.length] = (byte) data;
    }

    //---- TQROM CHR ROM/RAM split ---------------------------------------------------
    @Override protected int chrLookup(int addr) {
        int slot = (addr >> 10) & 7;
        if (id == 119 && chrSlotRam[slot]) return tqChrRam[chrOffset[slot] + (addr & 0x3FF)] & 0xFF;
        return super.chrLookup(addr);
    }
    @Override public void chrWrite(int addr, int data) {
        int slot = (addr >> 10) & 7;
        if (id == 119) {
            if (chrSlotRam[slot]) tqChrRam[chrOffset[slot] + (addr & 0x3FF)] = (byte) data;
            return;
        }
        super.chrWrite(addr, data);
    }

    //---- scanline counter ----------------------------------------------------------
    @Override public void cpuClock() {
        if (!a12High && a12LowM2 < A12_LOW_M2_CYCLES) a12LowM2++;
    }

    @Override public void ppuA12(boolean high) {
        if (high == a12High) return;
        a12High = high;
        if (!high) { a12LowM2 = 0; return; }
        if (a12LowM2 >= A12_LOW_M2_CYCLES) clockIrqCounter();
    }

    private void clockIrqCounter() {
        if (id == 206) return;
        int before = irqCounter;
        boolean forcedReload = irqReloadFlag;
        if (irqCounter == 0 || irqReloadFlag) {
            irqCounter = irqLatch;
            irqReloadFlag = false;
        } else {
            irqCounter--;
        }
        //MMC3B/C: IRQ whenever the counter is zero after a clock (a latch of 0 fires every scanline).
        //MMC3A/MMC6: only when it actually counted down to 0 or a $C001 reload loaded a 0, not when
        //an already-zero counter reloads 0 again (blargg's 6-MMC3_alt / 6-MMC6 tests).
        boolean fire = revA ? ((before > 0 || forcedReload) && irqCounter == 0) : irqCounter == 0;
        if (fire && irqEnabled && cpu != null) cpu.raiseMapperIRQ();
    }

    //---- debug ---------------------------------------------------------------------
    @Override public String[] debugPrgNotes() {
        boolean swap = id != 206 && (bankSelect & 0x40) != 0;
        return new String[]{swap ? "  fixed (second-last)" : "  R6", "  R7", swap ? "  R6" : "  fixed (second-last)", "  fixed (last)"};
    }
    private String regMeaning(int r) {
        switch (r) {
            case 0: return "2KB CHR at " + ((bankSelect & 0x80) != 0 ? "$1000" : "$0000");
            case 1: return "2KB CHR at " + ((bankSelect & 0x80) != 0 ? "$1800" : "$0800");
            case 2: case 3: case 4: case 5: return "1KB CHR at $" + Integer.toHexString(((bankSelect & 0x80) != 0 ? 0x0000 : 0x1000) + (r - 2) * 0x400).toUpperCase();
            case 6: return "8KB PRG at " + ((bankSelect & 0x40) != 0 ? "$C000" : "$8000");
            default: return "8KB PRG at $A000";
        }
    }
    @Override public String describeWrite(int addr, int data) {
        String chip = id == 206 ? "Namco 108" : mmc6 ? "MMC6" : "MMC3";
        if (id == 206 && addr >= 0xA000) return "Write above $9FFF: no register there on the Namco 108";
        switch (addr & 0xE001) {
            case 0x8000: return String.format("%s bank select: next $8001 write targets R%d; PRG mode %d ($%s swappable), CHR mode %d%s", chip, data & 7, (data >> 6) & 1, (data & 0x40) != 0 ? "C000" : "8000", (data >> 7) & 1,
                    mmc6 ? ((data & 0x20) != 0 ? ", RAM enabled" : ", RAM disabled") : "");
            case 0x8001: return String.format("%s bank data: R%d = %s (%s)%s", chip, bankSelect & 7, hex2(data), regMeaning(bankSelect & 7),
                    id == 119 && (bankSelect & 7) < 6 ? ((data & 0x40) != 0 ? " -> CHR RAM" : " -> CHR ROM") : id == 118 && (bankSelect & 7) < 6 ? String.format(" -> nametable page %d", (data >> 7) & 1) : "");
            case 0xA000: return id == 118 ? "MMC3 mirroring register: ignored on TxSROM (CHR bank bit 7 drives mirroring)" : "MMC3 mirroring: " + ((data & 1) != 0 ? "horizontal" : "vertical") + (cart.fourScreen ? " (ignored: four-screen board)" : "");
            case 0xA001:
                if (mmc6) return String.format("MMC6 RAM protect: $7000-$71FF read %s/write %s, $7200-$73FF read %s/write %s", on(data & 0x20), on(data & 0x10), on(data & 0x80), on(data & 0x40));
                return String.format("MMC3 PRG RAM: %s, %s", (data & 0x80) != 0 ? "enabled" : "disabled", (data & 0x40) != 0 ? "write-protected" : "writable");
            case 0xC000: return String.format("MMC3 IRQ latch = %d (scanlines until IRQ after reload)", data);
            case 0xC001: return "MMC3 IRQ reload: counter reloads from latch on next A12 rise";
            case 0xE000: return "MMC3 IRQ disabled (and any pending mapper IRQ acknowledged)";
            case 0xE001: return "MMC3 IRQ enabled";
            default: return null;
        }
    }
    private static String on(int v) { return v != 0 ? "on" : "off"; }
    @Override public String describeState() {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("R0-R7: %02X %02X %02X %02X %02X %02X %02X %02X   bank select $%02X%n", bankRegs[0], bankRegs[1], bankRegs[2], bankRegs[3], bankRegs[4], bankRegs[5], bankRegs[6], bankRegs[7], bankSelect));
        if (id != 206) sb.append(String.format("IRQ: latch %d, counter %d, %s%s%n", irqLatch, irqCounter, irqEnabled ? "enabled" : "disabled", irqReloadFlag ? ", reload pending" : ""));
        if (id == 119) {
            sb.append("CHR slots: ");
            for (int i = 0; i < 8; i++) sb.append(chrSlotRam[i] ? "RAM " : "ROM ");
            sb.append('\n');
        }
        return sb.toString();
    }

    @Override public void saveState(DataOutputStream out) throws IOException {
        super.saveState(out);
        out.writeInt(bankSelect);
        for (int r : bankRegs) out.writeInt(r);
        out.writeInt(mirrorReg); out.writeInt(ramProtect); out.writeBoolean(ramProtectNeverWritten);
        out.writeInt(irqLatch); out.writeInt(irqCounter); out.writeBoolean(irqReloadFlag); out.writeBoolean(irqEnabled);
        out.writeBoolean(a12High); out.writeInt(a12LowM2);
        for (boolean b : chrSlotRam) out.writeBoolean(b);
        out.writeInt(tqChrRam.length);
        out.write(tqChrRam);
    }
    @Override public void loadState(DataInputStream in) throws IOException {
        super.loadState(in);
        bankSelect = in.readInt();
        for (int i = 0; i < 8; i++) bankRegs[i] = in.readInt();
        mirrorReg = in.readInt(); ramProtect = in.readInt(); ramProtectNeverWritten = in.readBoolean();
        irqLatch = in.readInt(); irqCounter = in.readInt(); irqReloadFlag = in.readBoolean(); irqEnabled = in.readBoolean();
        a12High = in.readBoolean(); a12LowM2 = in.readInt();
        for (int i = 0; i < 8; i++) chrSlotRam[i] = in.readBoolean();
        int n = in.readInt();
        if (n != tqChrRam.length) tqChrRam = new byte[n];
        in.readFully(tqChrRam);
    }
}
