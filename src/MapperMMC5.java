import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

//Mapper 5: Nintendo MMC5 (ExROM family: EKROM/ELROM/ETROM/EWROM - Castlevania III, Just Breed...):
//PRG in 8/16/32KB modes with PRG RAM mappable anywhere in $6000-$DFFF using the real boards'
//chip-select wiring, CHR in 1/2/4/8KB modes with an "A" set ($5120-$5127) for sprite fetches and
//a "B" set ($5128-$512B) for background in 8x16 mode (last-written set otherwise), 1KB ExRAM as
//nametable / per-tile extended attributes / CPU RAM, a fill-mode nametable, vertical split
//screen, an 8x8 multiplier and two pulses plus PCM audio. Its scanline counter and everything
//else that watches the PPU is driven purely from PPU bus reads like the real chip: a scanline
//starts on the three consecutive reads of one nametable address at the end of every rendered
//line, and "in frame" times out after 3 CPU cycles without a PPU read.
class MapperMMC5 extends Mapper {
    //$5100-$5107
    private int prgMode = 3, chrMode = 3, ramProtect1 = 0, ramProtect2 = 0, exRamMode = 0, ntMapping = 0, fillTile = 0, fillAttr = 0;
    //$5113-$5117
    private int ramBank = 0;
    private final int[] prgBank = {0, 0, 0, 0xFF};
    //$5120-$512B, $5130 (bank values stored with the $5130 upper bits already applied)
    private final int[] chrA = new int[8];
    private final int[] chrB = new int[4];
    private int chrUpper = 0;
    private boolean lastChrWasA = true;
    private boolean chrSetA = true;
    //$5200-$5202
    private int splitCtrl = 0, splitScroll = 0, splitBank = 0;
    //$5203-$5204
    private int irqCompare = 0;
    private boolean irqEnabled = false, irqPending = false, inFrame = false, needInFrame = false;
    private int scanlineCounter = 0;
    private int ppuIdleCounter = 0;
    private int lastPpuAddr = -1;
    private int ntRepeatCount = 0;
    private int fetchCount = 0; //PPU reads since the last detected scanline start (4 per tile)
    //$5205-$5206
    private int mulA = 0, mulB = 0;
    //Snooped PPU registers
    private int ppuCtrl = 0, ppuMask = 0;
    //Extended-attribute / split working state
    private int exAttrTile = 0, exAttrChrBank = 0;
    private boolean splitInRegion = false;
    private int splitTile = 0;

    private final byte[] exRam = new byte[1024];

    //Resolved PRG map: slot 0 = $6000, 1..4 = $8000/$A000/$C000/$E000
    private final boolean[] slotIsRam = new boolean[5];
    private final boolean[] slotOpen = new boolean[5]; //RAM selected on a chip the board doesn't have
    private final int[] slotOffset = new int[5];

    //Audio
    private final Pulse pulse1 = new Pulse(), pulse2 = new Pulse();
    private boolean pcmReadMode = false, pcmIrqEnabled = false, pcmIrqFlag = false;
    private int pcmOutput = 0;
    private int frameDivider = 0;
    private boolean oddCycle = false;

    @Override public String name() {
        int ram = prgRam.length;
        String board = ram == 0 ? "ELROM" : ram <= 8192 ? "EKROM" : ram <= 16384 ? "ETROM" : ram <= 32768 ? "EWROM" : "ExROM (64KB RAM)";
        return board + " (MMC5)";
    }

    @Override public void reset() {
        prgMode = 3; chrMode = 3; ramProtect1 = 0; ramProtect2 = 0; exRamMode = 0; ntMapping = 0; fillTile = 0; fillAttr = 0;
        ramBank = 0;
        prgBank[0] = 0; prgBank[1] = 0; prgBank[2] = 0; prgBank[3] = 0xFF;
        java.util.Arrays.fill(chrA, 0);
        java.util.Arrays.fill(chrB, 0);
        chrUpper = 0; lastChrWasA = true; chrSetA = true;
        splitCtrl = 0; splitScroll = 0; splitBank = 0;
        irqCompare = 0; irqEnabled = false; irqPending = false; inFrame = false; needInFrame = false;
        scanlineCounter = 0; ppuIdleCounter = 0; lastPpuAddr = -1; ntRepeatCount = 0; fetchCount = 0;
        mulA = 0; mulB = 0;
        ppuCtrl = 0; ppuMask = 0;
        exAttrTile = 0; exAttrChrBank = 0; splitInRegion = false; splitTile = 0;
        java.util.Arrays.fill(exRam, (byte) 0);
        pulse1.reset(); pulse2.reset();
        pcmReadMode = false; pcmIrqEnabled = false; pcmIrqFlag = false; pcmOutput = 0;
        frameDivider = 0; oddCycle = false;
        applyPrg();
        applyChr();
        applyNt();
        if (cpu != null) cpu.clearMapperIRQ();
    }

    //---- PRG ------------------------------------------------------------------------
    private void mapRom(int slot, int bank8k) {
        slotIsRam[slot] = false; slotOpen[slot] = false;
        slotOffset[slot] = wrap(bank8k, prgCount8k()) * 8192;
    }
    private void mapRam(int slot, int bankBits) {
        slotIsRam[slot] = true; slotOpen[slot] = false;
        int b = bankBits & 0x07;
        int chips8k = prgRam.length / 8192;
        int index;
        switch (chips8k) {
            case 0: slotOpen[slot] = true; index = 0; break;
            case 1: if ((b & 0x04) != 0) slotOpen[slot] = true; index = 0; break;        //one 8KB chip on /CE "0": A13/A14 unused
            case 2: index = (b >> 2) & 1; break;                                          //ETROM: two 8KB chips, bit 2 = chip select
            case 3: case 4: if ((b & 0x04) != 0) slotOpen[slot] = true; index = b & 3; break; //EWROM: one 32KB chip on /CE "0"
            default: index = b; break;                                                    //64KB: everything populated
        }
        slotOffset[slot] = (index * 8192) % Math.max(prgRam.length, 1);
    }
    private void mapSlot(int slot, int reg) {
        if ((reg & 0x80) != 0) mapRom(slot, reg & 0x7F); else mapRam(slot, reg);
    }

    private void applyPrg() {
        mapRam(0, ramBank);
        switch (prgMode) {
            case 0:
                for (int i = 0; i < 4; i++) mapRom(1 + i, (prgBank[3] & 0x7C) | i);
                break;
            case 1:
                mapSlot(1, prgBank[1] & ~1);
                mapSlot(2, (prgBank[1] & ~1) | 1);
                mapRom(3, (prgBank[3] & 0x7E));
                mapRom(4, (prgBank[3] & 0x7E) | 1);
                break;
            case 2:
                mapSlot(1, prgBank[1] & ~1);
                mapSlot(2, (prgBank[1] & ~1) | 1);
                mapSlot(3, prgBank[2]);
                mapRom(4, prgBank[3] & 0x7F);
                break;
            default:
                mapSlot(1, prgBank[0]);
                mapSlot(2, prgBank[1]);
                mapSlot(3, prgBank[2]);
                mapRom(4, prgBank[3] & 0x7F);
                break;
        }
        for (int i = 0; i < 4; i++) prgOffset[i] = slotIsRam[1 + i] ? 0 : slotOffset[1 + i];
    }

    private boolean ramWritable() { return ramProtect1 == 2 && ramProtect2 == 1; }

    private int readSlot(int slot, int addr) {
        if (slotIsRam[slot]) return slotOpen[slot] ? -1 : prgRam[slotOffset[slot] + (addr & 0x1FFF)] & 0xFF;
        return prgRom[slotOffset[slot] + (addr & 0x1FFF)] & 0xFF;
    }

    @Override public int cpuRead(int addr) {
        if (addr >= 0x6000) {
            int slot = addr < 0x8000 ? 0 : 1 + ((addr - 0x8000) >> 13);
            int v = readSlot(slot, addr);
            //A fetch of the NMI vector ($FFFA/$FFFB) tells the chip the frame is over: it drops
            //"in frame", resets the scanline counter and acknowledges the scanline IRQ. Without
            //this a match that happened while the IRQ was disabled stays pending, and enabling
            //the IRQ during vblank fires it immediately instead of on the target scanline.
            if (addr == 0xFFFA || addr == 0xFFFB) {
                inFrame = false; needInFrame = false;
                scanlineCounter = 0;
                irqPending = false;
                ppuIdleCounter = 0; lastPpuAddr = -1; ntRepeatCount = 0;
                updateIrq();
                updateChrSet();
            }
            //PCM read mode: every CPU read of $8000-$BFFF is also a sample. A sample of 0
            //is dropped and raises the PCM IRQ flag instead.
            if (pcmReadMode && addr >= 0x8000 && addr <= 0xBFFF && v >= 0) {
                if (v == 0) { pcmIrqFlag = true; updateIrq(); } else pcmOutput = v;
            }
            return v;
        }
        if (addr >= 0x5C00) return exRamMode >= 2 ? exRam[addr & 0x3FF] & 0xFF : -1;
        switch (addr) {
            case 0x5010: {
                int v = (pcmIrqFlag ? 0x80 : 0) | (pcmReadMode ? 0x01 : 0);
                pcmIrqFlag = false;
                updateIrq();
                return v;
            }
            case 0x5015: return (pulse1.lengthCounter > 0 ? 1 : 0) | (pulse2.lengthCounter > 0 ? 2 : 0);
            case 0x5204: {
                int v = (irqPending ? 0x80 : 0) | (inFrame ? 0x40 : 0);
                irqPending = false;
                updateIrq();
                return v;
            }
            case 0x5205: return (mulA * mulB) & 0xFF;
            case 0x5206: return ((mulA * mulB) >> 8) & 0xFF;
            default: return -1;
        }
    }

    @Override public int cpuPeek(int addr) {
        if (addr >= 0x6000) return readSlot(addr < 0x8000 ? 0 : 1 + ((addr - 0x8000) >> 13), addr);
        if (addr >= 0x5C00) return exRamMode >= 2 ? exRam[addr & 0x3FF] & 0xFF : -1;
        switch (addr) {
            case 0x5010: return (pcmIrqFlag ? 0x80 : 0) | (pcmReadMode ? 0x01 : 0);
            case 0x5015: return (pulse1.lengthCounter > 0 ? 1 : 0) | (pulse2.lengthCounter > 0 ? 2 : 0);
            case 0x5204: return (irqPending ? 0x80 : 0) | (inFrame ? 0x40 : 0);
            case 0x5205: return (mulA * mulB) & 0xFF;
            case 0x5206: return ((mulA * mulB) >> 8) & 0xFF;
            default: return -1;
        }
    }

    @Override public void cpuWrite(int addr, int data) {
        if (addr >= 0x6000) {
            int slot = addr < 0x8000 ? 0 : 1 + ((addr - 0x8000) >> 13);
            if (slotIsRam[slot] && !slotOpen[slot] && ramWritable()) prgRam[slotOffset[slot] + (addr & 0x1FFF)] = (byte) data;
            return;
        }
        if (addr >= 0x5C00) {
            if (exRamMode == 3) return;                     //read-only in mode 3
            if (exRamMode <= 1 && !inFrame) data = 0;       //nametable modes: CPU may only write while the PPU is rendering
            exRam[addr & 0x3FF] = (byte) data;
            return;
        }
        if (addr >= 0x5000 && addr <= 0x5007) {
            (addr < 0x5004 ? pulse1 : pulse2).write(addr & 3, data);
            return;
        }
        if (addr >= 0x5120 && addr <= 0x5127) {
            chrA[addr - 0x5120] = data | (chrUpper << 8);
            lastChrWasA = true;
            updateChrSet();
            applyChr();
            return;
        }
        if (addr >= 0x5128 && addr <= 0x512B) {
            chrB[addr - 0x5128] = data | (chrUpper << 8);
            lastChrWasA = false;
            updateChrSet();
            applyChr();
            return;
        }
        switch (addr) {
            case 0x5010:
                pcmReadMode = (data & 0x01) != 0;
                pcmIrqEnabled = (data & 0x80) != 0;
                updateIrq();
                break;
            case 0x5011:
                if (!pcmReadMode) {
                    if (data == 0) { pcmIrqFlag = true; updateIrq(); } else pcmOutput = data;
                }
                break;
            case 0x5015:
                pulse1.setEnabled((data & 0x01) != 0);
                pulse2.setEnabled((data & 0x02) != 0);
                break;
            case 0x5100: prgMode = data & 0x03; applyPrg(); break;
            case 0x5101: chrMode = data & 0x03; applyChr(); break;
            case 0x5102: ramProtect1 = data & 0x03; break;
            case 0x5103: ramProtect2 = data & 0x03; break;
            case 0x5104: exRamMode = data & 0x03; break;
            case 0x5105: ntMapping = data; applyNt(); break;
            case 0x5106: fillTile = data; break;
            case 0x5107: fillAttr = data & 0x03; break;
            case 0x5113: ramBank = data & 0x07; applyPrg(); break;
            case 0x5114: case 0x5115: case 0x5116: case 0x5117:
                prgBank[addr - 0x5114] = data; applyPrg(); break;
            case 0x5130: chrUpper = data & 0x03; break;
            case 0x5200: splitCtrl = data; break;
            case 0x5201: splitScroll = data; break;
            case 0x5202: splitBank = data; break;
            case 0x5203: irqCompare = data; break;
            case 0x5204: irqEnabled = (data & 0x80) != 0; updateIrq(); break;
            case 0x5205: mulA = data; break;
            case 0x5206: mulB = data; break;
            default: break;
        }
    }

    @Override public void cpuBusSnoop(int addr, int data) {
        switch (addr & 0x2007) {
            case 0x2000:
                ppuCtrl = data;
                updateChrSet();
                break;
            case 0x2001:
                ppuMask = data;
                if ((data & 0x18) == 0) { //rendering off: the PPU stops fetching, so the frame is over
                    inFrame = false;
                    needInFrame = false;
                    updateChrSet();
                }
                break;
            default: break;
        }
    }

    @Override public void cpuClock() {
        if (ppuIdleCounter > 0) {
            if (--ppuIdleCounter == 0) {
                inFrame = false;
                needInFrame = false;
                updateChrSet();
            }
        }
        //Audio: pulse timers run at the APU rate (every other CPU cycle); envelopes and
        //length counters tick from the MMC5's own ~240Hz divider.
        oddCycle = !oddCycle;
        if (oddCycle) { pulse1.clockTimer(); pulse2.clockTimer(); }
        if (++frameDivider >= 7457) {
            frameDivider = 0;
            pulse1.clockFrame(); pulse2.clockFrame();
        }
    }

    private void updateIrq() {
        if (cpu == null) return;
        boolean line = (irqPending && irqEnabled) || (pcmIrqFlag && pcmIrqEnabled);
        if (line) cpu.raiseMapperIRQ(); else cpu.clearMapperIRQ();
    }

    //---- CHR ------------------------------------------------------------------------
    private boolean inSpriteFetchWindow() {
        int tile = fetchCount >> 2;
        return tile >= 32 && tile < 40;
    }
    private void updateChrSet() {
        boolean large = (ppuCtrl & 0x20) != 0;
        boolean a = (!large || !inFrame) ? lastChrWasA : inSpriteFetchWindow();
        if (a != chrSetA) { chrSetA = a; applyChr(); }
    }
    private void applyChr() {
        if (chrSetA) {
            switch (chrMode) {
                case 0: setChr8k(chrA[7]); break;
                case 1: setChr4k(0, chrA[3]); setChr4k(1, chrA[7]); break;
                case 2: setChr2k(0, chrA[1]); setChr2k(1, chrA[3]); setChr2k(2, chrA[5]); setChr2k(3, chrA[7]); break;
                default: for (int i = 0; i < 8; i++) setChr1k(i, chrA[i]); break;
            }
        } else {
            switch (chrMode) {
                case 0: setChr8k(chrB[3]); break;
                case 1: setChr4k(0, chrB[3]); setChr4k(1, chrB[3]); break;
                case 2: setChr2k(0, chrB[1]); setChr2k(1, chrB[3]); setChr2k(2, chrB[1]); setChr2k(3, chrB[3]); break;
                default: for (int i = 0; i < 4; i++) { setChr1k(i, chrB[i]); setChr1k(i + 4, chrB[i]); } break;
            }
        }
    }

    //---- nametables -----------------------------------------------------------------
    private void applyNt() {
        for (int i = 0; i < 4; i++) ntPage[i] = (ntMapping >> (i * 2)) & 3;
    }
    private int ntSelect(int addr) { return (ntMapping >> (((addr >> 10) & 3) * 2)) & 3; }
    private int ntLookup(int addr, byte[] ciram) {
        switch (ntSelect(addr)) {
            case 0: return ciram[addr & 0x3FF] & 0xFF;
            case 1: return ciram[0x400 | (addr & 0x3FF)] & 0xFF;
            case 2: return exRamMode <= 1 ? exRam[addr & 0x3FF] & 0xFF : 0;
            default: return (addr & 0x3FF) >= 0x3C0 ? (fillAttr & 3) * 0x55 : fillTile;
        }
    }
    @Override public void ntWrite(int addr, int data, byte[] ciram) {
        switch (ntSelect(addr)) {
            case 0: ciram[addr & 0x3FF] = (byte) data; break;
            case 1: ciram[0x400 | (addr & 0x3FF)] = (byte) data; break;
            case 2: if (exRamMode <= 1) exRam[addr & 0x3FF] = (byte) data; break;
            default: break; //fill mode: nothing to write to
        }
    }
    @Override public int ntPeek(int addr, byte[] ciram) { return ntLookup(addr, ciram); }
    @Override public int chrPeek(int addr) { return chrLookup(addr); }

    //---- the PPU bus watcher ----------------------------------------------------------
    @Override public int chrRead(int addr) { return ppuFetch(addr, null); }
    @Override public int ntRead(int addr, byte[] ciram) { return ppuFetch(addr, ciram); }

    private int ppuFetch(int addr, byte[] ciram) {
        boolean ntRegion = addr >= 0x2000;
        boolean ntTileFetch = ntRegion && (addr & 0x3FF) < 0x3C0;

        //A nametable tile fetch is where the chip latches "in frame" after a detected
        //scanline start, and re-evaluates which CHR set the next pattern fetches use.
        if (ntTileFetch) {
            if (!inFrame && needInFrame) { needInFrame = false; inFrame = true; }
            splitInRegion = false;
        }

        //Scanline start: the third consecutive read of one nametable address
        if (ntRegion) {
            if (addr == lastPpuAddr) ntRepeatCount++; else ntRepeatCount = 0;
            if (ntRepeatCount >= 2) {
                if (!inFrame && !needInFrame) {
                    needInFrame = true;
                    scanlineCounter = 0;
                } else {
                    scanlineCounter++;
                    if (scanlineCounter == irqCompare) { irqPending = true; updateIrq(); }
                }
                fetchCount = 0;
            }
        } else {
            ntRepeatCount = 0;
        }
        lastPpuAddr = addr;
        ppuIdleCounter = 3;

        int phase = fetchCount & 3;   //0 = nametable, 1 = attribute, 2 = pattern low, 3 = pattern high
        int tile = fetchCount >> 2;   //0-31 background, 32-39 sprites, 40-41 next line's prefetch
        fetchCount++;
        updateChrSet();

        if (inFrame && exRamMode <= 1) {
            boolean bgTile = tile < 32 || tile >= 40;

            if ((splitCtrl & 0x80) != 0) {
                int scrollY = (splitScroll + scanlineCounter) % 240;
                if (ntRegion) {
                    if (ntTileFetch && phase == 0) {
                        //Screen column of this fetch: the two tiles fetched at the end of the
                        //previous line are columns 0-1, so the dot-1 fetch is column 2.
                        int column = (tile + 2) % 42;
                        boolean rightSide = (splitCtrl & 0x40) != 0;
                        int delimiter = splitCtrl & 0x1F;
                        if (column <= 32 && (rightSide ? column >= delimiter : column < delimiter)) {
                            splitInRegion = true;
                            splitTile = ((scrollY & 0xF8) << 2) | column;
                            return exRam[splitTile] & 0xFF;
                        }
                        splitInRegion = false;
                    } else if (splitInRegion && phase == 1) {
                        return exRam[0x3C0 | ((splitTile & 0x380) >> 4) | ((splitTile & 0x1F) >> 2)] & 0xFF;
                    }
                } else if (splitInRegion) {
                    int bank = wrap(splitBank, Math.max(chrMem.length / 4096, 1));
                    return chrMem[bank * 4096 + (((addr & ~0x07) | (scrollY & 0x07)) & 0xFFF)] & 0xFF;
                }
            }

            if (exRamMode == 1 && bgTile) {
                if (phase == 0 && ntRegion) {
                    exAttrTile = addr & 0x3FF;
                } else if (phase == 1 && ntRegion) {
                    int v = exRam[exAttrTile] & 0xFF;
                    exAttrChrBank = (v & 0x3F) | (chrUpper << 6);
                    return ((v >> 6) & 3) * 0x55; //same palette in all four 2-bit groups
                } else if (phase >= 2 && !ntRegion) {
                    int bank = wrap(exAttrChrBank, Math.max(chrMem.length / 4096, 1));
                    return chrMem[bank * 4096 + (addr & 0xFFF)] & 0xFF;
                }
            }
        }

        if (ntRegion) return ntLookup(addr, ciram);
        return chrLookup(addr);
    }

    //---- audio ----------------------------------------------------------------------
    private static final int[] LENGTH_TABLE = {10, 254, 20, 2, 40, 4, 80, 6, 160, 8, 60, 10, 14, 12, 26, 14, 12, 16, 24, 18, 48, 20, 96, 22, 192, 24, 72, 26, 16, 28, 32, 30};
    private static final int[][] DUTY = {{0, 1, 0, 0, 0, 0, 0, 0}, {0, 1, 1, 0, 0, 0, 0, 0}, {0, 1, 1, 1, 1, 0, 0, 0}, {1, 0, 0, 1, 1, 1, 1, 1}};

    //A 2A03 pulse channel minus the sweep unit (so no muting of periods below 8)
    private static final class Pulse {
        int duty, volume, lengthCounter, period, timer, seq;
        boolean halt, constant, enabled, envStart;
        int envDivider, envDecay;

        void reset() { duty = volume = lengthCounter = period = timer = seq = 0; halt = constant = enabled = envStart = false; envDivider = envDecay = 0; }
        void write(int reg, int v) {
            switch (reg) {
                case 0: duty = v >> 6; halt = (v & 0x20) != 0; constant = (v & 0x10) != 0; volume = v & 0x0F; break;
                case 1: break; //no sweep unit
                case 2: period = (period & 0x700) | v; break;
                default:
                    period = (period & 0xFF) | ((v & 0x07) << 8);
                    if (enabled) lengthCounter = LENGTH_TABLE[v >> 3];
                    seq = 0;
                    envStart = true;
                    break;
            }
        }
        void setEnabled(boolean e) { enabled = e; if (!e) lengthCounter = 0; }
        void clockTimer() {
            if (timer == 0) { timer = period; seq = (seq + 1) & 7; } else timer--;
        }
        void clockFrame() {
            if (envStart) { envStart = false; envDecay = 15; envDivider = volume; }
            else if (envDivider == 0) { envDivider = volume; if (envDecay > 0) envDecay--; else if (halt) envDecay = 15; }
            else envDivider--;
            if (!halt && lengthCounter > 0) lengthCounter--;
        }
        int output() {
            if (lengthCounter == 0 || DUTY[duty][seq] == 0) return 0;
            return constant ? volume : envDecay;
        }
        void save(DataOutputStream out) throws IOException {
            out.writeInt(duty); out.writeInt(volume); out.writeInt(lengthCounter); out.writeInt(period); out.writeInt(timer); out.writeInt(seq);
            out.writeBoolean(halt); out.writeBoolean(constant); out.writeBoolean(enabled); out.writeBoolean(envStart);
            out.writeInt(envDivider); out.writeInt(envDecay);
        }
        void load(DataInputStream in) throws IOException {
            duty = in.readInt(); volume = in.readInt(); lengthCounter = in.readInt(); period = in.readInt(); timer = in.readInt(); seq = in.readInt();
            halt = in.readBoolean(); constant = in.readBoolean(); enabled = in.readBoolean(); envStart = in.readBoolean();
            envDivider = in.readInt(); envDecay = in.readInt();
        }
    }

    //Mixed with the same non-linear curves the 2A03 uses for its own pulses/DMC, which
    //puts the MMC5's channels on the same loudness scale as the console's.
    @Override public double audioOutput() {
        int p = pulse1.output() + pulse2.output();
        double pulseOut = p == 0 ? 0.0 : 95.88 / ((8128.0 / p) + 100.0);
        double pcmOut = pcmOutput == 0 ? 0.0 : 159.79 / (1.0 / ((pcmOutput / 2.0) / 22638.0) + 100.0);
        return pulseOut + pcmOut;
    }

    //---- debug ----------------------------------------------------------------------
    @Override public int[] debugPrgBanks() {
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) out[i] = slotIsRam[1 + i] ? (slotOpen[1 + i] ? -1 : slotOffset[1 + i] / 8192) : slotOffset[1 + i] / 8192;
        return out;
    }
    @Override public String[] debugPrgNotes() {
        String[] notes = new String[4];
        for (int i = 0; i < 4; i++) notes[i] = slotIsRam[1 + i] ? (slotOpen[1 + i] ? "  PRG RAM (chip absent: open bus)" : "  PRG RAM bank") : "  ROM";
        return notes;
    }
    @Override public String describeWrite(int addr, int data) {
        if (addr >= 0x8000) return slotIsRam[1 + ((addr - 0x8000) >> 13)] ? (ramWritable() ? "MMC5: write to PRG RAM mapped here" : "MMC5: PRG RAM here is write-protected ($5102/$5103)") : "MMC5: write to PRG ROM, ignored";
        if (addr >= 0x6000) return ramWritable() ? "MMC5 PRG RAM write (bank $5113)" : "MMC5 PRG RAM write-protected ($5102/$5103 must be 2/1)";
        if (addr >= 0x5C00) return String.format("MMC5 ExRAM write%s", exRamMode == 3 ? " ignored (mode 3 is read-only)" : exRamMode <= 1 && !inFrame ? " of 0 (nametable modes only accept CPU writes while rendering)" : "");
        if (addr >= 0x5000 && addr <= 0x5007) return String.format("MMC5 pulse %d register %d", addr < 0x5004 ? 1 : 2, addr & 3);
        if (addr >= 0x5120 && addr <= 0x5127) return String.format("MMC5 CHR set A reg %d = %d (1KB units: %d)", addr - 0x5120, data | (chrUpper << 8), data | (chrUpper << 8));
        if (addr >= 0x5128 && addr <= 0x512B) return String.format("MMC5 CHR set B reg %d = %d", addr - 0x5128, data | (chrUpper << 8));
        switch (addr) {
            case 0x5010: return String.format("MMC5 PCM: %s mode, IRQ %s", (data & 1) != 0 ? "read" : "write", (data & 0x80) != 0 ? "enabled" : "disabled");
            case 0x5011: return data == 0 ? "MMC5 PCM write of 0: output unchanged, IRQ flag set" : String.format("MMC5 PCM output = %d", data);
            case 0x5015: return String.format("MMC5 audio enable: pulse1=%d pulse2=%d", data & 1, (data >> 1) & 1);
            case 0x5100: return String.format("MMC5 PRG mode %d (%s)", data & 3, new String[]{"32KB", "16KB+16KB", "16KB+8KB+8KB", "8KB x4"}[data & 3]);
            case 0x5101: return String.format("MMC5 CHR mode %d (%s)", data & 3, new String[]{"8KB", "4KB", "2KB", "1KB"}[data & 3]);
            case 0x5102: case 0x5103: return String.format("MMC5 PRG RAM protect %d = %d (%s)", addr - 0x5101, data & 3, ramWritable() ? "RAM writable" : "RAM write-protected");
            case 0x5104: return String.format("MMC5 ExRAM mode %d (%s)", data & 3, new String[]{"extra nametable, write-only", "extended attributes", "CPU RAM", "CPU ROM (read-only)"}[data & 3]);
            case 0x5105: return String.format("MMC5 nametable map: $2000=%s $2400=%s $2800=%s $2C00=%s", ntName(data & 3), ntName((data >> 2) & 3), ntName((data >> 4) & 3), ntName((data >> 6) & 3));
            case 0x5106: return String.format("MMC5 fill-mode tile = %s", hex2(data));
            case 0x5107: return String.format("MMC5 fill-mode attribute = %d", data & 3);
            case 0x5113: return String.format("MMC5 $6000 PRG RAM bank = %d", data & 7);
            case 0x5114: case 0x5115: case 0x5116: case 0x5117:
                return String.format("MMC5 PRG bank reg $%04X = %s (%s %d)", addr, hex2(data), (data & 0x80) != 0 || addr == 0x5117 ? "ROM 8KB bank" : "RAM bank", data & 0x7F);
            case 0x5130: return String.format("MMC5 CHR upper bits = %d (applied to later CHR register writes)", data & 3);
            case 0x5200: return String.format("MMC5 split: %s, %s side, tile %d", (data & 0x80) != 0 ? "enabled" : "disabled", (data & 0x40) != 0 ? "right" : "left", data & 0x1F);
            case 0x5201: return String.format("MMC5 split scroll Y = %d", data);
            case 0x5202: return String.format("MMC5 split CHR 4KB bank = %d", data);
            case 0x5203: return String.format("MMC5 IRQ scanline compare = %d", data);
            case 0x5204: return String.format("MMC5 scanline IRQ %s", (data & 0x80) != 0 ? "enabled" : "disabled");
            case 0x5205: return String.format("MMC5 multiplier A = %d", data);
            case 0x5206: return String.format("MMC5 multiplier B = %d (product %d)", data, mulA * mulB);
            default: return addr >= 0x5000 ? "MMC5: no register at this address" : null;
        }
    }
    private static String ntName(int sel) { return new String[]{"CIRAM0", "CIRAM1", "ExRAM", "fill"}[sel]; }
    @Override public String describeState() {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("PRG mode %d  regs $5113-$5117: %02X %02X %02X %02X %02X  RAM protect %d/%d%n", prgMode, ramBank, prgBank[0], prgBank[1], prgBank[2], prgBank[3], ramProtect1, ramProtect2));
        sb.append(String.format("CHR mode %d  active set %s  A: %d %d %d %d %d %d %d %d  B: %d %d %d %d  upper %d%n", chrMode, chrSetA ? "A" : "B",
                chrA[0], chrA[1], chrA[2], chrA[3], chrA[4], chrA[5], chrA[6], chrA[7], chrB[0], chrB[1], chrB[2], chrB[3], chrUpper));
        sb.append(String.format("ExRAM mode %d  NT map $%02X  fill %s/%d%n", exRamMode, ntMapping, hex2(fillTile), fillAttr));
        sb.append(String.format("Scanline %d, %s, IRQ compare %d, %s%s%n", scanlineCounter, inFrame ? "in frame" : "not in frame", irqCompare, irqEnabled ? "enabled" : "disabled", irqPending ? ", PENDING" : ""));
        sb.append(String.format("Split $%02X scroll %d bank %d  PCM %d (%s)%n", splitCtrl, splitScroll, splitBank, pcmOutput, pcmReadMode ? "read mode" : "write mode"));
        return sb.toString();
    }

    //---- state ----------------------------------------------------------------------
    @Override public void saveState(DataOutputStream out) throws IOException {
        super.saveState(out);
        out.writeInt(prgMode); out.writeInt(chrMode); out.writeInt(ramProtect1); out.writeInt(ramProtect2);
        out.writeInt(exRamMode); out.writeInt(ntMapping); out.writeInt(fillTile); out.writeInt(fillAttr);
        out.writeInt(ramBank);
        for (int v : prgBank) out.writeInt(v);
        for (int v : chrA) out.writeInt(v);
        for (int v : chrB) out.writeInt(v);
        out.writeInt(chrUpper); out.writeBoolean(lastChrWasA); out.writeBoolean(chrSetA);
        out.writeInt(splitCtrl); out.writeInt(splitScroll); out.writeInt(splitBank);
        out.writeInt(irqCompare); out.writeBoolean(irqEnabled); out.writeBoolean(irqPending); out.writeBoolean(inFrame); out.writeBoolean(needInFrame);
        out.writeInt(scanlineCounter); out.writeInt(ppuIdleCounter); out.writeInt(lastPpuAddr); out.writeInt(ntRepeatCount); out.writeInt(fetchCount);
        out.writeInt(mulA); out.writeInt(mulB);
        out.writeInt(ppuCtrl); out.writeInt(ppuMask);
        out.writeInt(exAttrTile); out.writeInt(exAttrChrBank); out.writeBoolean(splitInRegion); out.writeInt(splitTile);
        out.write(exRam);
        for (int i = 0; i < 5; i++) { out.writeBoolean(slotIsRam[i]); out.writeBoolean(slotOpen[i]); out.writeInt(slotOffset[i]); }
        pulse1.save(out); pulse2.save(out);
        out.writeBoolean(pcmReadMode); out.writeBoolean(pcmIrqEnabled); out.writeBoolean(pcmIrqFlag); out.writeInt(pcmOutput);
        out.writeInt(frameDivider); out.writeBoolean(oddCycle);
    }
    @Override public void loadState(DataInputStream in) throws IOException {
        super.loadState(in);
        prgMode = in.readInt(); chrMode = in.readInt(); ramProtect1 = in.readInt(); ramProtect2 = in.readInt();
        exRamMode = in.readInt(); ntMapping = in.readInt(); fillTile = in.readInt(); fillAttr = in.readInt();
        ramBank = in.readInt();
        for (int i = 0; i < 4; i++) prgBank[i] = in.readInt();
        for (int i = 0; i < 8; i++) chrA[i] = in.readInt();
        for (int i = 0; i < 4; i++) chrB[i] = in.readInt();
        chrUpper = in.readInt(); lastChrWasA = in.readBoolean(); chrSetA = in.readBoolean();
        splitCtrl = in.readInt(); splitScroll = in.readInt(); splitBank = in.readInt();
        irqCompare = in.readInt(); irqEnabled = in.readBoolean(); irqPending = in.readBoolean(); inFrame = in.readBoolean(); needInFrame = in.readBoolean();
        scanlineCounter = in.readInt(); ppuIdleCounter = in.readInt(); lastPpuAddr = in.readInt(); ntRepeatCount = in.readInt(); fetchCount = in.readInt();
        mulA = in.readInt(); mulB = in.readInt();
        ppuCtrl = in.readInt(); ppuMask = in.readInt();
        exAttrTile = in.readInt(); exAttrChrBank = in.readInt(); splitInRegion = in.readBoolean(); splitTile = in.readInt();
        in.readFully(exRam);
        for (int i = 0; i < 5; i++) { slotIsRam[i] = in.readBoolean(); slotOpen[i] = in.readBoolean(); slotOffset[i] = in.readInt(); }
        pulse1.load(in); pulse2.load(in);
        pcmReadMode = in.readBoolean(); pcmIrqEnabled = in.readBoolean(); pcmIrqFlag = in.readBoolean(); pcmOutput = in.readInt();
        frameDivider = in.readInt(); oddCycle = in.readBoolean();
    }
}
