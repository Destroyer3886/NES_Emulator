import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

//Mapper 9 (MMC2, PNROM: Punch-Out!!) and mapper 10 (MMC4, FJROM/FKROM: Fire Emblem, Famicom
//Wars): two 4KB CHR windows, each with $FD/$FE bank registers chosen by a latch the PPU flips
//when it fetches tile $FD/$FE from that window (MMC2's $0000 latch only on $0FD8/$0FE8, all
//others on $xFD8-$xFDF/$xFE8-$xFEF), taking effect after the triggering fetch. PRG: MMC2 8KB
//switchable at $8000 with the last 24KB fixed; MMC4 16KB switchable, last 16KB fixed, 8KB PRG
//RAM at $6000.
class MapperMMC2 extends Mapper {
    private final boolean mmc4;
    private int prgReg = 0;
    private int chrFD0 = 0, chrFE0 = 0, chrFD1 = 0, chrFE1 = 0;
    private boolean latch0FE = false, latch1FE = false;
    private int mirrorReg = 0;

    MapperMMC2(boolean mmc4) { this.mmc4 = mmc4; }

    @Override public String name() { return mmc4 ? "FxROM (MMC4)" : "PxROM (MMC2)"; }

    @Override public void reset() {
        prgReg = 0; chrFD0 = chrFE0 = chrFD1 = chrFE1 = 0;
        latch0FE = latch1FE = false;
        mirrorReg = 0;
        apply();
    }

    private void apply() {
        if (mmc4) {
            setPrg16k(0, prgReg & 0x0F);
            setPrg16k(1, -1);
        } else {
            setPrg8k(0, prgReg & 0x0F);
            setPrg8k(1, -3);
            setPrg8k(2, -2);
            setPrg8k(3, -1);
        }
        setChr4k(0, latch0FE ? chrFE0 : chrFD0);
        setChr4k(1, latch1FE ? chrFE1 : chrFD1);
        setMirroring((mirrorReg & 0x01) != 0 ? Cartridge.MirrorMode.HORIZONTAL : Cartridge.MirrorMode.VERTICAL);
    }

    @Override protected void writeRegister(int addr, int data) {
        switch (addr & 0xF000) {
            case 0xA000: prgReg = data; break;
            case 0xB000: chrFD0 = data & 0x1F; break;
            case 0xC000: chrFE0 = data & 0x1F; break;
            case 0xD000: chrFD1 = data & 0x1F; break;
            case 0xE000: chrFE1 = data & 0x1F; break;
            case 0xF000: mirrorReg = data; break;
            default: return; //$8000-$9FFF: nothing on either chip
        }
        apply();
    }

    @Override public int chrRead(int addr) {
        int value = chrLookup(addr);
        boolean changed = false;
        if (addr < 0x1000) {
            if (mmc4 ? (addr >= 0x0FD8 && addr <= 0x0FDF) : addr == 0x0FD8) { changed = latch0FE; latch0FE = false; }
            else if (mmc4 ? (addr >= 0x0FE8 && addr <= 0x0FEF) : addr == 0x0FE8) { changed = !latch0FE; latch0FE = true; }
        } else {
            if (addr >= 0x1FD8 && addr <= 0x1FDF) { changed = latch1FE; latch1FE = false; }
            else if (addr >= 0x1FE8 && addr <= 0x1FEF) { changed = !latch1FE; latch1FE = true; }
        }
        if (changed) apply();
        return value;
    }

    @Override public String[] debugPrgNotes() {
        return mmc4 ? new String[]{"  switchable", "  switchable", "  fixed (last)", "  fixed (last)"}
                : new String[]{"  switchable", "  fixed (last-2)", "  fixed (last-1)", "  fixed (last)"};
    }
    @Override public String describeWrite(int addr, int data) {
        String chip = mmc4 ? "MMC4" : "MMC2";
        switch (addr & 0xF000) {
            case 0xA000: return String.format("%s PRG bank = %d", chip, data & 0x0F);
            case 0xB000: return String.format("%s CHR $0000 bank when latch 0 = $FD: %d", chip, data & 0x1F);
            case 0xC000: return String.format("%s CHR $0000 bank when latch 0 = $FE: %d", chip, data & 0x1F);
            case 0xD000: return String.format("%s CHR $1000 bank when latch 1 = $FD: %d", chip, data & 0x1F);
            case 0xE000: return String.format("%s CHR $1000 bank when latch 1 = $FE: %d", chip, data & 0x1F);
            case 0xF000: return String.format("%s mirroring: %s", chip, (data & 1) != 0 ? "horizontal" : "vertical");
            default: return "Write to $8000-$9FFF: no register there on the " + chip;
        }
    }
    @Override public String describeState() {
        return String.format("PRG %d  CHR FD0 %d FE0 %d FD1 %d FE1 %d  latches: 0=%s 1=%s%n", prgReg & 0x0F, chrFD0, chrFE0, chrFD1, chrFE1,
                latch0FE ? "$FE" : "$FD", latch1FE ? "$FE" : "$FD");
    }

    @Override public void saveState(DataOutputStream out) throws IOException {
        super.saveState(out);
        out.writeInt(prgReg); out.writeInt(chrFD0); out.writeInt(chrFE0); out.writeInt(chrFD1); out.writeInt(chrFE1);
        out.writeBoolean(latch0FE); out.writeBoolean(latch1FE); out.writeInt(mirrorReg);
    }
    @Override public void loadState(DataInputStream in) throws IOException {
        super.loadState(in);
        prgReg = in.readInt(); chrFD0 = in.readInt(); chrFE0 = in.readInt(); chrFD1 = in.readInt(); chrFE1 = in.readInt();
        latch0FE = in.readBoolean(); latch1FE = in.readBoolean(); mirrorReg = in.readInt();
    }
}
