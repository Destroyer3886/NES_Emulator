import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;

//TAS Maker "Brute Force" search: tries every input combination over a range of movie rows until the wanted RAM
//values show up. Depth-first over the frames with a savestate per depth, so stepping to the next combination
//usually costs one emulated frame rather than a replay of the whole range.
//
//Frame numbering matches NESEmulator.seekToFrame(): "frame i" polls movie row i-1, and after it runs the playhead
//(executed count) is i+1. Savestates are only taken where the TAS Maker itself would take a greenzone checkpoint
//(executed count on the "frames per savestate" grid), because a checkpoint clocks the CPU to an instruction
//boundary under the old frame's input - doing that anywhere else could make a found result desync on replay.
public final class TasBruteForce {

    //How an Entry's RAM byte must relate to its value (both unsigned, 0-255).
    public enum Compare {
        EQUAL("="), NOT_EQUAL("!="), GREATER(">"), LESS("<");

        public final String symbol;
        Compare(String symbol) { this.symbol = symbol; }
        @Override public String toString() { return symbol; }

        boolean test(int actual, int wanted) {
            switch (this) {
                case NOT_EQUAL: return actual != wanted;
                case GREATER: return actual > wanted;
                case LESS: return actual < wanted;
                default: return actual == wanted;
            }
        }
    }

    public static final class Entry {
        public final int address; //$0000-$FFFF, read through Bus.debugRead
        public final int value;   //0-255
        public final Compare compare;
        public Entry(int address, int value) { this(address, value, Compare.EQUAL); }
        public Entry(int address, int value, Compare compare) {
            this.address = address & 0xFFFF;
            this.value = value & 0xFF;
            this.compare = compare;
        }
    }

    //Hooks into the emulator that owns the machine. All are called on the search thread, inside emulationLock.
    public interface Machine {
        //Puts the machine back to the state at executed count baseCount (a greenzone checkpoint or power-on).
        void restoreBase();
        //Applies one packed movie row (controllers, Zapper, Reset/Power) - NESEmulator.applyTasInput.
        void applyInput(long row);
        //The framebuffer only matters to the Zapper's light sensor; null when no snapshot is needed.
        int[] snapshotPixels();
        void restorePixels(int[] pixels);
    }

    private final CPU cpu;
    private final PPU ppu;
    private final APU apu;
    private final Bus bus;
    private final Machine machine;
    private final Object lock;

    private final int baseCount;       //executed count restoreBase() lands on
    private final long[] prefixRows;   //rows baseCount-1 .. firstRow-1: fixed inputs replayed to reach the range
    private final long[] rangeRows;    //rows firstRow .. lastRow as they are now (bits outside controlMask are kept)
    private final long controlMask;    //every bit the search owns (searched, excluded and required buttons)
    private final long[] choices;      //per-frame candidate values for the controlMask bits
    private final Entry[] entries;
    private final boolean matchAnyFrame;
    private final int savestateInterval;

    private final int prefixLen, rangeLen, totalLen;
    private final int[] digits;        //digits[k] indexes choices for range row k; the last row is least significant
    private final Bus.EmulatorState[] snaps; //snaps[j] = state before sequence frame j (null = not on the grid)
    private final int[][] snapPixels;
    private final StringBuilder noTrace = new StringBuilder();

    private volatile boolean cancelled = false;
    private volatile long checked = 0;
    private long[] resultRows = null;
    private int resultCount = -1;

    public TasBruteForce(CPU cpu, PPU ppu, APU apu, Bus bus, Machine machine, Object lock, int baseCount,
                         long[] prefixRows, long[] rangeRows, long controlMask, long[] choices, List<Entry> entries,
                         boolean matchAnyFrame, int savestateInterval) {
        this.cpu = cpu;
        this.ppu = ppu;
        this.apu = apu;
        this.bus = bus;
        this.machine = machine;
        this.lock = lock;
        this.baseCount = baseCount;
        this.prefixRows = prefixRows;
        this.rangeRows = rangeRows;
        this.controlMask = controlMask;
        this.choices = choices;
        this.entries = entries.toArray(new Entry[0]);
        this.matchAnyFrame = matchAnyFrame;
        this.savestateInterval = savestateInterval;
        prefixLen = prefixRows.length;
        rangeLen = rangeRows.length;
        totalLen = prefixLen + rangeLen;
        digits = new int[rangeLen];
        snaps = new Bus.EmulatorState[totalLen];
        snapPixels = new int[totalLen][];
    }

    //Every per-frame value of the searched buttons: all subsets of freeBits, each with requiredBits added. Opposing
    //D-pad directions (per controller; p2Shift is controller 2's bit offset) are dropped unless allowed. Fewest
    //buttons first, so the simplest input that works is the one found.
    public static long[] buildChoices(long[] freeBits, long requiredBits, boolean allowDpadConflicts, int p2Shift) {
        List<Long> out = new ArrayList<>();
        for (long subset = 0; subset < (1L << freeBits.length); subset++) {
            long v = requiredBits;
            for (int i = 0; i < freeBits.length; i++) if ((subset & (1L << i)) != 0) v |= freeBits[i];
            if (!allowDpadConflicts && (hasDpadConflict(v) || hasDpadConflict(v >>> p2Shift))) continue;
            out.add(v);
        }
        out.sort((a, b) -> {
            int c = Integer.compare(Long.bitCount(a), Long.bitCount(b));
            return c != 0 ? c : Long.compare(a, b);
        });
        long[] result = new long[out.size()];
        for (int i = 0; i < result.length; i++) result[i] = out.get(i);
        return result;
    }

    //Up+Down or Left+Right in one controller byte (bit order A,B,Select,Start,Up,Down,Left,Right).
    private static boolean hasDpadConflict(long pad) {
        return (pad & 0x30) == 0x30 || (pad & 0xC0) == 0xC0;
    }

    public static BigInteger combinationCount(int choicesPerFrame, int frames) {
        return BigInteger.valueOf(choicesPerFrame).pow(frames);
    }

    public BigInteger totalCombinations() { return combinationCount(choices.length, rangeLen); }
    public long checkedCount() { return checked; }
    public void cancel() { cancelled = true; }
    public boolean isCancelled() { return cancelled; }

    //The matching inputs for the range rows, or null if run() found nothing.
    public long[] resultRows() { return resultRows; }
    //Executed count (seekToFrame target) at which the entries matched.
    public int resultFrameCount() { return resultCount; }

    //Runs to completion, first match or cancel(); true if a match was found. Leaves the machine in an arbitrary
    //state - the caller restores it.
    public boolean run() {
        if (choices.length == 0 || rangeLen == 0) return false;
        int from = 0; //first sequence frame whose input differs from the previous combination
        while (!cancelled) {
            synchronized (lock) {
                restoreTo(from);
                for (int j = from; j < totalLen; j++) {
                    execFrame(j);
                    if (j >= prefixLen && (matchAnyFrame || j == totalLen - 1) && matches()) {
                        resultRows = new long[rangeLen];
                        for (int k = 0; k < rangeLen; k++) resultRows[k] = rowFor(prefixLen + k);
                        resultCount = baseCount + j + 1;
                        checked++;
                        return true;
                    }
                }
            }
            checked++;
            int p = rangeLen - 1;
            while (p >= 0 && ++digits[p] == choices.length) digits[p--] = 0;
            if (p < 0) return false; //every combination tried
            from = prefixLen + p;
        }
        return false;
    }

    private long rowFor(int j) {
        if (j < prefixLen) return prefixRows[j];
        int k = j - prefixLen;
        return (rangeRows[k] & ~controlMask) | choices[digits[k]];
    }

    //Brings the machine to the state before sequence frame j: nearest savestate at/before it, then replay.
    private void restoreTo(int j) {
        int s = j;
        while (s > 0 && snaps[s] == null) s--;
        if (s == 0) {
            machine.restoreBase();
        } else {
            bus.restore(snaps[s]);
            if (snapPixels[s] != null) machine.restorePixels(snapPixels[s]);
        }
        for (int i = s; i < j; i++) execFrame(i);
    }

    //One movie frame, exactly as seekToFrame() runs it (including the checkpoint's run-to-instruction-boundary).
    private void execFrame(int j) {
        machine.applyInput(rowFor(j));
        do {
            apu.clock();
            cpu.step(noTrace, ppu, false);
            ppu.step();
            ppu.step();
            ppu.step();
        } while (!ppu.consumeVBlankStart());
        bus.consumeStrobedThisFrame();

        int executedCount = baseCount + j + 1;
        boolean onGrid = executedCount > 1 && savestateInterval > 0 && executedCount % savestateInterval == 0;
        if (onGrid) {
            while (!cpu.isAtInstructionBoundary()) {
                apu.clock();
                cpu.step(noTrace, ppu, false);
                ppu.step();
                ppu.step();
                ppu.step();
            }
        }
        if (j + 1 < totalLen) {
            snaps[j + 1] = onGrid ? bus.snapshot() : null;
            snapPixels[j + 1] = onGrid ? machine.snapshotPixels() : null;
        }
    }

    private boolean matches() {
        for (Entry e : entries) {
            if (!e.compare.test(bus.debugRead(e.address) & 0xFF, e.value)) return false;
        }
        return true;
    }
}
