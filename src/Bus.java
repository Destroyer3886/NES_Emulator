public class Bus {
    //2KB Internal RAM ($0000-$07FF)
    private final byte[] ram = new byte[2048];

    //Power-on RAM pattern "$00 $00 $00 $00 $FF $FF $FF $FF" repeating: the dominant pattern on
    //real consoles and the one FCEUX and BizHawk use, so movies made there sync here.
    public static void fillPowerOnPattern(byte[] mem) {
        for (int i = 0; i < mem.length; i++) mem[i] = (i & 4) != 0 ? (byte) 0xFF : (byte) 0x00;
    }

    //Without a cartridge the reset vector reads open bus, so the emulator refuses to run.
    public boolean hasCartridge() { return cartridge != null; }

    private CPU cpu;
    private final PPU ppu;
    private final APU apu;
    private Cartridge cartridge;

    //Controller shift registers ($4016/$4017), LSB-first: A,B,Select,Start,Up,Down,Left,Right
    private int controller1 = 0; //live button bitmask from UI
    private int controller2 = 0;
    private int controller1Shift = 0;
    private int controller2Shift = 0;
    private boolean controllerStrobe = false;

    //Zapper light gun: when attached to a port it replaces that port's controller on the data lines
    //(the port's bit 0 then reads 0; the Zapper only drives bits 3 and 4).
    private Zapper zapper;
    private boolean zapperOnPort1 = false;
    private boolean zapperOnPort2 = false;

    public void connectZapper(Zapper zapper) { this.zapper = zapper; }

    public void setZapperOnPort(int port, boolean attached) {
        if (port == 1) zapperOnPort1 = attached; else zapperOnPort2 = attached;
    }

    public boolean isZapperOnPort(int port) { return port == 1 ? zapperOnPort1 : zapperOnPort2; }

    private int zapperBits() { return zapper != null ? zapper.readBits() : 0x08; }

    //Fired on each $4016 strobe rising edge; .r08 ACE-mode playback advances to the next input
    //pair per strobe rather than per frame (see NESEmulator's onR08ControllerStrobe()).
    public Runnable onControllerStrobe;

    //Set by a $4016 strobe write; consumed each frame by TAS Maker to detect lag frames
    private boolean strobedThisFrame = false;
    public boolean consumeStrobedThisFrame() {
        boolean result = strobedThisFrame;
        strobedThisFrame = false;
        return result;
    }

    //Cycle the $4016 strobe line was last asserted; used to check if a "put" cycle occurred
    private long strobeHighSince = 0;

    private void latchControllers() {
        controller1Shift = controller1;
        controller2Shift = controller2;
    }

    public void setController1(int buttons) {
        controller1 = buttons & 0xFF;
        if (controllerStrobe) controller1Shift = controller1;
    }

    public void setController2(int buttons) {
        controller2 = buttons & 0xFF;
        if (controllerStrobe) controller2Shift = controller2;
    }

    //NES-001 controller ports clock on the falling edge of their /OE, which stays low across back-to-back
    //reads of the same port (the address bus doesn't move), so a DMC DMA halt's repeated dummy reads of
    //$4016 shift the controller only once (blargg dmc_dma_during_read4 "dma_4016_read": one extra read).
    private final long[] lastJoyReadCycle = {-2, -2};
    private boolean joyReadContinues(int port) {
        long now = cpu != null ? cpu.totalCycles : 0;
        boolean cont = now == lastJoyReadCycle[port] + 1;
        lastJoyReadCycle[port] = now;
        return cont;
    }

    public Bus(PPU ppu, APU apu) {
        fillPowerOnPattern(ram);
        this.ppu = ppu;
        this.apu = apu;
        this.ppu.connectBus(this);
        this.apu.connectBus(this);
    }

    public void connectCPU(CPU cpu) {
        this.cpu = cpu;
    }

    public void insertCartridge(Cartridge cart) {
        if (cartridge != null && cartridge != cart) cartridge.eject();
        this.cartridge = cart;
    }

    //Reset button: RAM, A/X/Y, PPU VRAM/OAM/palette and mapper state are left alone;
    //the CPU re-runs its reset sequence, the PPU is held in reset and the APU is silenced.
    public void reset() {
        if (cartridge != null) cartridge.softReset(); //first: the CPU's reset reads the vector through the board
        if (cpu != null) cpu.reset();
        if (ppu != null) ppu.reset();
        if (apu != null) apu.softReset();
        runCpuResetSequence();
        NESEmulator.currentFrame = 0;
    }

    //The 6502 spends 7 cycles in its reset sequence before the first instruction is fetched, and the PPU is
    //already counting dots through them. The CPU core jumps straight to the reset vector, so the PPU gets those
    //cycles here; without them every boot-time wait-for-VBlank loop lands 21 dots off from hardware (visible
    //in blargg sprite_overflow_tests "5.Emulator", which disables rendering at a dot fixed by power-on timing).
    private static final int CPU_RESET_CYCLES = 7;
    private void runCpuResetSequence() { runCpuResetSequence(0); }

    //extraDots (0-2) shifts which PPU dot each CPU cycle lines up with: the CPU/PPU clock alignment, which on a
    //real console is settled by chance at power-on. 0 is the alignment every deterministic boot uses.
    private void runCpuResetSequence(int extraDots) {
        if (ppu == null) return;
        for (int i = 0; i < CPU_RESET_CYCLES * 3 + extraDots; i++) ppu.step();
    }

    //Full power-on reset (vs. soft reset() above); used by TAS Maker replay-from-power-on
    //so replays of the same input log land on identical state
    //Deterministic power-on: every boot is identical, which movies, the TAS Maker, brute force and the test
    //runners all rely on. It is the power-on state other emulators settle on, checked against the frame-0
    //savestate of BizHawk's NesHawk: work RAM in the 00/FF pattern, PPUSTATUS $00 (VBlank flag clear),
    //nametable RAM, OAM, PRG RAM and CHR RAM all $00, and blargg's measured palette. Movies recorded in those
    //emulators therefore line up with this one frame for frame (see MovieImporter's frame offsets).
    public void hardReset() { hardReset(PPU.POWER_ON_STATUS, 0, false); }

    //Power-on the way a real console does it, with what hardware leaves to chance picked at random: the PPU's
    //VBlank / sprite overflow flags, the CPU/PPU clock alignment, and a little noise in work RAM; nametable
    //RAM comes up $FF and PRG RAM in the work RAM pattern.
    //Only for free play: anything that replays recorded input must use hardReset() or it can desync.
    public void hardResetRandomized() {
        java.util.concurrent.ThreadLocalRandom rng = java.util.concurrent.ThreadLocalRandom.current();
        hardReset((rng.nextBoolean() ? 0x80 : 0) | (rng.nextBoolean() ? 0x20 : 0), rng.nextInt(3), true);
    }

    //Work RAM settles to its resting pattern at power-on; only the odd cell comes up the other way.
    //Roughly 1 byte in 50 gets a single flipped bit.
    private static void addPowerOnNoise(byte[] mem) {
        java.util.concurrent.ThreadLocalRandom rng = java.util.concurrent.ThreadLocalRandom.current();
        for (int i = 0; i < mem.length; i++) {
            if (rng.nextInt(50) == 0) mem[i] ^= (byte) (1 << rng.nextInt(8));
        }
    }

    //realConsole: the free-play boot (hardResetRandomized()); false is the fixed emulator-standard one.
    private void hardReset(int ppuPowerOnStatus, int alignmentDots, boolean realConsole) {
        boolean ramNoise = realConsole;
        //The cartridge first: the CPU's power-on reads the reset vector through the mapper's power-on banking.
        if (cartridge != null) cartridge.hardReset(realConsole);
        if (cpu != null) cpu.powerOn();
        if (ppu != null) ppu.hardReset(ppuPowerOnStatus, realConsole ? 0xFF : PPU.POWER_ON_NAMETABLE_FILL);
        if (apu != null) apu.reset();
        fillPowerOnPattern(ram);
        if (ramNoise) addPowerOnNoise(ram);
        //Re-pin Memory Inspector "Freeze"s so power cycle doesn't drop them
        for (java.util.Map.Entry<Integer, Byte> entry : frozenRam.entrySet()) ram[entry.getKey()] = entry.getValue();
        controller1 = 0;
        controller2 = 0;
        controller1Shift = 0;
        controller2Shift = 0;
        strobedThisFrame = false;
        controllerStrobe = false;
        strobeHighSince = 0;
        runCpuResetSequence(alignmentDots);
        NESEmulator.currentFrame = 0;
    }

    public byte cpuRead(int address) {
        address &= 0xFFFF;

        //1. Internal RAM, mirrored to $1FFF
        if (address >= 0x0000 && address <= 0x1FFF) {
            return ram[address & 0x7FF];
        }
        //2. PPU Registers, mirrored every 8 bytes
        else if (address >= 0x2000 && address <= 0x3FFF) {
            return ppu.cpuRead(0x2000 + (address & 0x0007));
        }
        //3. Controller Port 1: shift out one bit per read; upper 3 bits open bus
        else if (address == 0x4016) {
            if (zapperOnPort1) return (byte) ((cpuOpenBus() & 0xE0) | zapperBits());
            int bit;
            if (controllerStrobe) {
                bit = controller1 & 0x01;
            } else {
                bit = controller1Shift & 0x01;
                if (!joyReadContinues(0)) controller1Shift = (controller1Shift >> 1) | 0x80;
            }
            return (byte) ((cpuOpenBus() & 0xE0) | bit);
        }
        //4. Controller Port 2
        else if (address == 0x4017) {
            if (zapperOnPort2) return (byte) ((cpuOpenBus() & 0xE0) | zapperBits());
            int bit;
            if (controllerStrobe) {
                bit = controller2 & 0x01;
            } else {
                bit = controller2Shift & 0x01;
                if (!joyReadContinues(1)) controller2Shift = (controller2Shift >> 1) | 0x80;
            }
            return (byte) ((cpuOpenBus() & 0xE0) | bit);
        }
        //5. APU & Direct I/O Registers. A few boards decode addresses in here as well (the Rainbow
        //   answers reads of $4011, which the console itself leaves floating).
        else if (address >= 0x4000 && address <= 0x401F) {
            if (cartridge != null && cartridge.watchesIoArea()) {
                int v = cartridge.cpuRead(address);
                if (v >= 0) return (byte) v;
            }
            if (address <= 0x4015) return apu.cpuRead(address);
        }
        //6. Cartridge space ($4020-$FFFF): the board answers -1 where it has no chip select
        //   (NROM's $6000-$7FFF, an absent MMC5 RAM chip...), which falls to open bus.
        else if (address >= 0x4020) {
            if (cartridge != null) {
                int v = cartridge.cpuRead(address);
                if (v >= 0) return (byte) v;
            }
        }
        //Anything unmapped is open bus: the floating CPU data bus
        return (byte) cpuOpenBus();
    }

    //Current value of the CPU's floating data bus, returned for open-bus reads
    private int cpuOpenBus() {
        return cpu != null ? cpu.dataBus : 0;
    }

    public void cpuWrite(int address, byte data) {
        address &= 0xFFFF;

        //1. Internal RAM, mirrored to $1FFF
        if (address >= 0x0000 && address <= 0x1FFF) {
            int ramAddr = address & 0x07FF;
            //Frozen (Memory Inspector "Freeze") addresses ignore writes
            Byte frozenValue = frozenRam.get(ramAddr);
            ram[ramAddr] = frozenValue != null ? frozenValue : data;
        }

        //2. PPU Registers. The cartridge connector carries these writes too; the MMC5
        //   snoops PPUCTRL/PPUMASK to learn the sprite size and whether rendering is on.
        else if (address >= 0x2000 && address <= 0x3FFF) {
            ppu.cpuWrite(0x2000 + (address & 0x0007), data);
            if (cartridge != null) cartridge.cpuBusSnoop(address, data & 0xFF);
        }

        //3. OAM DMA: copies a 256-byte page into PPU OAM, stalling the CPU
        else if (address == 0x4014) {
            oamDma(data & 0xFF);
        }
        //4. Controller Strobe: while high, shift registers continuously reload from
        //   buttons; falling edge latches them
        else if (address == 0x4016) {
            //Any write with bit 0 set strobes controllers, regardless of prior state,
            //so TAS Maker can detect lag frames (AccuracyCoin "Controller Strobing" test 2)
            if ((data & 0x01) != 0) strobedThisFrame = true;
            boolean nowHigh = (data & 0x01) != 0;
            //The strobe only asserts parallel-load; the latch happens on CPU "put" cycles, so STA/STA
            //(~6 cycles) always latches while DEC's single cycle latches only if it is a put
            //(AccuracyCoin tests 3 & 4). totalCycles isn't incremented yet for this write's cycle,
            //so an even value here means a put cycle.
            if (nowHigh && !controllerStrobe) {
                strobeHighSince = cpu.totalCycles;
                if ((cpu.totalCycles & 1L) == 0) latchControllers();
                if (onControllerStrobe != null) onControllerStrobe.run();
            } else if (!nowHigh && controllerStrobe) {
                //Falling edge: latch if any cycle in the asserted window was a put cycle
                long first = strobeHighSince, last = cpu.totalCycles - 1;
                if ((first & 1L) == 0 || last > first) latchControllers();
            }
            controllerStrobe = nowHigh;
        }
        //5. APU & Direct I/O Registers, incl. $4017 frame counter
        else if (address >= 0x4000 && address <= 0x4017) {
            apu.cpuWrite(address, data);
        }
        //6. Cartridge Space
        else if (address >= 0x4020 && address <= 0xFFFF) {
            if (cartridge != null) cartridge.cpuWrite(address, data & 0xFF);
        }
    }

    //Memory Inspector "Freeze"/"Override" support, keyed by mirrored RAM address
    private final java.util.Map<Integer, Byte> frozenRam = new java.util.HashMap<>();

    public void freezeRamAddress(int address, byte value) {
        int ramAddr = address & 0x07FF;
        frozenRam.put(ramAddr, value);
        ram[ramAddr] = value;
    }

    public void unfreezeRamAddress(int address) {
        frozenRam.remove(address & 0x07FF);
    }

    public boolean isRamAddressFrozen(int address) {
        return frozenRam.containsKey(address & 0x07FF);
    }

    //Forces a value into RAM (Memory Inspector "Override"); updates frozen value too
    public void overrideRamAddress(int address, byte value) {
        int ramAddr = address & 0x07FF;
        ram[ramAddr] = value;
        if (frozenRam.containsKey(ramAddr)) frozenRam.put(ramAddr, value);
    }

    //Non-mutating full-address-space read for the memory inspector; no register side-effects
    public byte debugRead(int address) {
        address &= 0xFFFF;

        if (address >= 0x0000 && address <= 0x1FFF) {
            return ram[address & 0x07FF];
        } else if (address >= 0x2000 && address <= 0x3FFF) {
            return ppu.debugRead(0x2000 + (address & 0x0007));
        } else if (address == 0x4014) {
            return 0; //write-only latch
        } else if (address == 0x4016) {
            if (zapperOnPort1) return (byte) zapperBits();
            return (byte) (controllerStrobe ? (controller1 & 0x01) : (controller1Shift & 0x01));
        } else if (address == 0x4017) {
            if (zapperOnPort2) return (byte) zapperBits();
            return (byte) (controllerStrobe ? (controller2 & 0x01) : (controller2Shift & 0x01));
        } else if (address >= 0x4000 && address <= 0x4015) {
            return apu.cpuRead(address);
        } else if (address >= 0x4020 && address <= 0xFFFF) {
            if (cartridge != null) {
                int v = cartridge.cpuPeek(address);
                if (v >= 0) return (byte) v;
            }
            return (byte) cpuOpenBus();
        }
        return 0;
    }

    //Delegates to CPU's cycle-stepped DMA state machine so DMC DMA can interleave mid-transfer
    private void oamDma(int page) {
        if (cpu != null) cpu.startOamDma(page);
    }

    //TAS Maker greenzone checkpoint: full machine snapshot, one object per checkpointed frame
    public static final class EmulatorState {
        CPU.State cpu;
        PPU.State ppu;
        APU.State apu;
        byte[] ram;
        Cartridge.State cart;
        int controller1, controller2, controller1Shift, controller2Shift;
        boolean controllerStrobe;
        boolean strobedThisFrame;
        long strobeHighSince;
    }

    public EmulatorState snapshot() {
        EmulatorState s = new EmulatorState();
        s.cpu = cpu.snapshot();
        s.ppu = ppu.snapshot();
        s.apu = apu.snapshot();
        s.ram = ram.clone();
        s.cart = cartridge != null ? cartridge.snapshot() : null;
        s.controller1 = controller1; s.controller2 = controller2;
        s.controller1Shift = controller1Shift; s.controller2Shift = controller2Shift;
        s.controllerStrobe = controllerStrobe;
        s.strobedThisFrame = strobedThisFrame;
        s.strobeHighSince = strobeHighSince;
        return s;
    }

    public void restore(EmulatorState s) {
        cpu.restore(s.cpu);
        ppu.restore(s.ppu);
        apu.restore(s.apu);
        System.arraycopy(s.ram, 0, ram, 0, ram.length);
        if (cartridge != null && s.cart != null) cartridge.restore(s.cart);
        controller1 = s.controller1; controller2 = s.controller2;
        controller1Shift = s.controller1Shift; controller2Shift = s.controller2Shift;
        controllerStrobe = s.controllerStrobe;
        strobedThisFrame = s.strobedThisFrame;
        strobeHighSince = s.strobeHighSince;
    }

    //---- PPU bus -> cartridge connector ---------------------------------------------
    public byte ppuReadCartridge(int address) {
        if (cartridge != null) return cartridge.ppuRead(address);
        return 0;
    }

    public void ppuWriteCartridge(int address, byte data) {
        if (cartridge != null) cartridge.ppuWrite(address, data);
    }

    //Side-effect-free CHR read for debug viewers (MMC2/MMC4 latches and the MMC5 fetch
    //watcher must not see inspector traffic)
    public byte ppuPeekCartridge(int address) {
        if (cartridge != null) return cartridge.ppuPeek(address);
        return 0;
    }

    //Nametable space ($2000-$2FFF): the board routes the four logical tables onto the PPU's 4KB
    //ciram (or its own RAM / fill logic); without a cartridge, vertical mirroring.
    public byte ppuNtRead(int address, byte[] ciram) {
        if (cartridge != null) return cartridge.ntRead(address, ciram);
        return ciram[address & 0x7FF];
    }
    public byte ppuNtPeek(int address, byte[] ciram) {
        if (cartridge != null) return cartridge.ntPeek(address, ciram);
        return ciram[address & 0x7FF];
    }
    public void ppuNtWrite(int address, byte data, byte[] ciram) {
        if (cartridge != null) cartridge.ntWrite(address, data, ciram);
        else ciram[address & 0x7FF] = data;
    }

    public Cartridge getCartridge() { return cartridge; }

    public Cartridge.MirrorMode getMirrorMode() {
        return cartridge != null ? cartridge.getMirrorMode() : Cartridge.MirrorMode.VERTICAL;
    }

    //Called whenever PPU address line A12 changes level, to drive MMC3-style scanline counters
    public void ppuA12(boolean high) {
        if (cartridge != null) cartridge.ppuA12(high);
    }

    //One CPU cycle elapsed (called by the CPU core on every cycle it completes); boards
    //with cycle-counting timers or expansion audio advance here
    public void cpuCycle() {
        if (cartridge != null) cartridge.cpuClock();
    }

    //Expansion audio from the board, summed into the APU mixer
    public double expansionAudio() {
        return cartridge != null ? cartridge.audioOutput() : 0.0;
    }
}
