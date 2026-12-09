import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

//TAS Maker greenzone: machine checkpoints keyed by executed frame count, so a seek restores the nearest one
//at/before its target instead of replaying from power-on.
//
//A checkpoint used to be a full snapshot plus the raw 256x240 framebuffer (~290KB), which filled a 3GB heap
//around frame 10,000 and killed the emulator with OutOfMemoryError. Three things keep it bounded now:
//  - the framebuffer is stored palette-indexed and deflated (a few KB instead of 245KB);
//  - big arrays that didn't change since the neighbouring checkpoint (nametables, cartridge RAM, CHR RAM...)
//    are shared with it instead of copied - snapshots are never modified after capture, so that is safe;
//  - the total is held under a byte budget: when it is exceeded, checkpoints far from where the user is
//    working are thinned out (every 2nd, then every 4th... dropped), so distant seeks replay a little further
//    while the area around the playhead keeps every checkpoint.
final class TasGreenzone {
    //One stored checkpoint. Stays usable after it has been thinned out of / cleared from the greenzone.
    static final class Checkpoint {
        private final Bus.EmulatorState state;
        private final byte[] packedPixels;
        private long bytes; //what dropping this checkpoint would free (shared arrays count for their first holder)

        private Checkpoint(Bus.EmulatorState state, byte[] packedPixels) {
            this.state = state;
            this.packedPixels = packedPixels;
        }

        //The framebuffer lives in NESDisplayPanel, not the PPU, so it is restored alongside the machine state
        //(landing exactly on a checkpoint must show that frame, and the Zapper's light sensor reads it back).
        void restore(Bus bus, NESDisplayPanel display) {
            bus.restore(state);
            display.restorePixels(unpackPixels(packedPixels));
        }
    }

    //Checkpoints this close to the newest capture are never thinned while anything further away can go.
    private static final int PROTECTED_FRAMES = 3000;
    //Rough size of a snapshot's small objects and scalar fields (CPU/APU/PPU state objects, sprite units...).
    private static final long FIXED_OVERHEAD_BYTES = 2048;
    private static final long MIN_BUDGET_BYTES = 48L << 20;

    private final TreeMap<Integer, Checkpoint> checkpoints = new TreeMap<>();
    private final long budgetBytes;
    private long usedBytes = 0;
    private final Deflater deflater = new Deflater(Deflater.BEST_SPEED);

    //Default budget: a third of the JVM's maximum heap, leaving the rest for the emulator itself.
    TasGreenzone() {
        this(Math.max(MIN_BUDGET_BYTES, Runtime.getRuntime().maxMemory() / 3));
    }

    TasGreenzone(long budgetBytes) {
        this.budgetBytes = budgetBytes;
    }

    synchronized boolean contains(int frame) { return checkpoints.containsKey(frame); }
    synchronized Integer floorKey(int frame) { return checkpoints.floorKey(frame); }
    synchronized Checkpoint get(int frame) { return checkpoints.get(frame); }
    synchronized int size() { return checkpoints.size(); }
    synchronized long usedBytes() { return usedBytes; }
    long budgetBytes() { return budgetBytes; }

    synchronized void clear() {
        checkpoints.clear();
        usedBytes = 0;
    }

    //Drops checkpoints past frontier (one at key == frontier is still valid).
    synchronized void invalidateAfter(int frontier) {
        Map<Integer, Checkpoint> tail = checkpoints.tailMap(frontier, false);
        for (Checkpoint c : tail.values()) usedBytes -= c.bytes;
        tail.clear();
    }

    //Stores the machine's current state (and screen) as the checkpoint for `frame`.
    synchronized void capture(int frame, Bus bus, NESDisplayPanel display) {
        Checkpoint old = checkpoints.get(frame);
        if (old != null) remove(frame, old);

        Bus.EmulatorState state = bus.snapshot();
        Map.Entry<Integer, Checkpoint> before = checkpoints.lowerEntry(frame);
        Map.Entry<Integer, Checkpoint> after = checkpoints.higherEntry(frame);
        if (before != null) shareEqualArrays(state, before.getValue().state);
        if (after != null) shareEqualArrays(state, after.getValue().state);

        Checkpoint c = new Checkpoint(state, packPixels(display.snapshotPixels()));
        c.bytes = retainedBytes(c, before != null ? before.getValue() : null);
        checkpoints.put(frame, c);
        usedBytes += c.bytes;
        if (after != null) recount(after.getValue(), c);

        if (usedBytes > budgetBytes) thinOut(frame);
    }

    private void remove(int frame, Checkpoint c) {
        checkpoints.remove(frame);
        usedBytes -= c.bytes;
        //Arrays the next checkpoint shared with this one are now its own to account for.
        Map.Entry<Integer, Checkpoint> after = checkpoints.higherEntry(frame);
        if (after != null) {
            Map.Entry<Integer, Checkpoint> before = checkpoints.lowerEntry(frame);
            recount(after.getValue(), before != null ? before.getValue() : null);
        }
    }

    private void recount(Checkpoint c, Checkpoint previous) {
        usedBytes -= c.bytes;
        c.bytes = retainedBytes(c, previous);
        usedBytes += c.bytes;
    }

    //Brings the total back under 3/4 of the budget. Outside the protected window around `playhead` only
    //checkpoints on a doubling stride survive (frame % 2 == 0, then % 4...), so what remains is evenly spread;
    //if that alone can't do it (a tiny budget), the protected window gives way too.
    private void thinOut(int playhead) {
        long target = budgetBytes / 4 * 3;
        for (int protect = PROTECTED_FRAMES; usedBytes > target; protect = 0) {
            for (int stride = 2; usedBytes > target && stride > 0 && stride <= (1 << 24); stride <<= 1) {
                Checkpoint previousKept = null;
                Iterator<Map.Entry<Integer, Checkpoint>> it = checkpoints.entrySet().iterator();
                boolean recountNext = false;
                while (it.hasNext()) {
                    Map.Entry<Integer, Checkpoint> e = it.next();
                    int frame = e.getKey();
                    Checkpoint c = e.getValue();
                    boolean keep = Math.abs((long) frame - playhead) <= protect || frame % stride == 0 || usedBytes <= target;
                    if (!keep) {
                        it.remove();
                        usedBytes -= c.bytes;
                        recountNext = true;
                        continue;
                    }
                    if (recountNext) {
                        recount(c, previousKept);
                        recountNext = false;
                    }
                    previousKept = c;
                }
            }
            if (protect == 0) break;
        }
    }

    //---- array sharing / accounting ---------------------------------------------------

    //Points s's arrays at o's wherever the contents are identical.
    private static void shareEqualArrays(Bus.EmulatorState s, Bus.EmulatorState o) {
        if (Arrays.equals(s.ram, o.ram)) s.ram = o.ram;
        if (s.ppu != null && o.ppu != null) {
            if (Arrays.equals(s.ppu.nametables, o.ppu.nametables)) s.ppu.nametables = o.ppu.nametables;
            if (Arrays.equals(s.ppu.paletteRam, o.ppu.paletteRam)) s.ppu.paletteRam = o.ppu.paletteRam;
            if (Arrays.equals(s.ppu.oam, o.ppu.oam)) s.ppu.oam = o.ppu.oam;
            if (Arrays.equals(s.ppu.oamRefreshDot, o.ppu.oamRefreshDot)) s.ppu.oamRefreshDot = o.ppu.oamRefreshDot;
        }
        if (s.cart != null && o.cart != null) {
            if (s.cart.chrRam != null && Arrays.equals(s.cart.chrRam, o.cart.chrRam)) s.cart.chrRam = o.cart.chrRam;
            if (Arrays.equals(s.cart.prgRam, o.cart.prgRam)) s.cart.prgRam = o.cart.prgRam;
            if (Arrays.equals(s.cart.mapper, o.cart.mapper)) s.cart.mapper = o.cart.mapper;
        }
    }

    //Bytes held by c that the previous checkpoint doesn't already hold.
    private static long retainedBytes(Checkpoint c, Checkpoint previous) {
        Bus.EmulatorState s = c.state, o = previous != null ? previous.state : null;
        long n = FIXED_OVERHEAD_BYTES + c.packedPixels.length;
        n += own(s.ram, o != null ? o.ram : null);
        if (s.ppu != null) {
            PPU.State q = o != null ? o.ppu : null;
            n += own(s.ppu.nametables, q != null ? q.nametables : null);
            n += own(s.ppu.paletteRam, q != null ? q.paletteRam : null);
            n += own(s.ppu.oam, q != null ? q.oam : null);
            if (s.ppu.oamRefreshDot != null && (q == null || q.oamRefreshDot != s.ppu.oamRefreshDot)) {
                n += 16 + 8L * s.ppu.oamRefreshDot.length;
            }
        }
        if (s.cart != null) {
            Cartridge.State q = o != null ? o.cart : null;
            n += own(s.cart.chrRam, q != null ? q.chrRam : null);
            n += own(s.cart.prgRam, q != null ? q.prgRam : null);
            n += own(s.cart.mapper, q != null ? q.mapper : null);
        }
        return n;
    }

    private static long own(byte[] array, byte[] previous) {
        return array == null || array == previous ? 0 : 16 + array.length;
    }

    //---- framebuffer packing ----------------------------------------------------------
    //Format: byte 0 = 1 for palette-indexed (then a colour count byte - 1, the 0xRRGGBB colours, and the
    //deflated one-byte-per-pixel indexes) or 0 for the fallback of deflated raw RGB (more than 256 distinct
    //colours on screen, which mid-frame emphasis changes could in theory produce).

    private byte[] packPixels(int[] pixels) {
        int[] colours = new int[256];
        int count = 0;
        byte[] body = new byte[pixels.length];
        boolean indexed = true;
        int lastColour = 0, lastIndex = -1;
        for (int i = 0; i < pixels.length; i++) {
            int colour = pixels[i] & 0xFFFFFF;
            if (lastIndex < 0 || colour != lastColour) {
                int j = 0;
                while (j < count && colours[j] != colour) j++;
                if (j == count) {
                    if (count == 256) { indexed = false; break; }
                    colours[count++] = colour;
                }
                lastColour = colour;
                lastIndex = j;
            }
            body[i] = (byte) lastIndex;
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        if (indexed) {
            out.write(1);
            out.write(count - 1);
            for (int i = 0; i < count; i++) writeRgb(out, colours[i]);
        } else {
            out.write(0);
            body = new byte[pixels.length * 3];
            for (int i = 0; i < pixels.length; i++) {
                body[i * 3] = (byte) (pixels[i] >> 16);
                body[i * 3 + 1] = (byte) (pixels[i] >> 8);
                body[i * 3 + 2] = (byte) pixels[i];
            }
        }
        deflater.reset();
        deflater.setInput(body);
        deflater.finish();
        byte[] buffer = new byte[8192];
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer));
        return out.toByteArray();
    }

    private static void writeRgb(ByteArrayOutputStream out, int colour) {
        out.write(colour >> 16);
        out.write(colour >> 8);
        out.write(colour);
    }

    private static int[] unpackPixels(byte[] packed) {
        int[] pixels = new int[NESDisplayPanel.VIEW_WIDTH * NESDisplayPanel.VIEW_HEIGHT];
        boolean indexed = packed[0] == 1;
        int pos = 1;
        int[] colours = null;
        if (indexed) {
            int count = (packed[pos++] & 0xFF) + 1;
            colours = new int[count];
            for (int i = 0; i < count; i++, pos += 3) {
                colours[i] = ((packed[pos] & 0xFF) << 16) | ((packed[pos + 1] & 0xFF) << 8) | (packed[pos + 2] & 0xFF);
            }
        }
        byte[] body = new byte[indexed ? pixels.length : pixels.length * 3];
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(packed, pos, packed.length - pos);
            int filled = 0;
            while (filled < body.length && !inflater.finished()) {
                int n = inflater.inflate(body, filled, body.length - filled);
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break;
                filled += n;
            }
        } catch (DataFormatException e) {
            throw new IllegalStateException(e);
        } finally {
            inflater.end();
        }
        if (indexed) {
            for (int i = 0; i < pixels.length; i++) pixels[i] = colours[body[i] & 0xFF];
        } else {
            for (int i = 0; i < pixels.length; i++) {
                pixels[i] = ((body[i * 3] & 0xFF) << 16) | ((body[i * 3 + 1] & 0xFF) << 8) | (body[i * 3 + 2] & 0xFF);
            }
        }
        return pixels;
    }
}
