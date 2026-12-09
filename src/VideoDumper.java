import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.awt.image.DataBufferInt;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

//Dumps emulation to an .mp4: one video frame per emulated frame plus the APU's audio for exactly those frames.
//While the dump runs, frames are piped to an ffmpeg process that encodes H.264 into a temporary video file and the
//audio goes to a temporary PCM file; finish() joins the two into the final .mp4, which therefore only exists (and is
//only playable) once the dump has been stopped.
//Audio is taken straight from the APU at a fixed 44100Hz of *emulated* time rather than from the AudioPlayer: the
//speaker feed is rate-nudged, speed-scaled and dropped under load, none of which belongs in a recording. Because
//both streams are driven purely by emulated CPU cycles they cannot drift apart, whatever speed the emulator runs at.
public class VideoDumper {

    public static final int AUDIO_HZ = 44100;
    private static final double CPU_HZ = 1789773.0;
    //Integer upscale (nearest neighbour) so players don't blur the pixels and 4:2:0 chroma doesn't smear them.
    //3x matches the emulator's default window size, which keeps the input overlay the size it is on screen.
    private static final int SCALE = 3;
    private static final int SRC_W = NESDisplayPanel.VIEW_WIDTH, SRC_H = NESDisplayPanel.VIEW_HEIGHT;
    private static final int OUT_W = SRC_W * SCALE, OUT_H = SRC_H * SCALE;
    //NTSC frame = 29780.5 CPU cycles, so 1789773 / 29780.5 fps (~60.0988) as an exact rational.
    private static final String FRAME_RATE = "3579546/59561";
    private static final int SAMPLES_PER_FRAME = 734;
    private static final double HIGH_PASS_R = 0.996; //same DC-blocking filter as AudioPlayer

    private static final class Frame {
        int[] pixels;
        short[] audio;
        boolean overlay;
        int bits1, bits2;
    }
    private static final Frame END = new Frame();

    private final File output, tempVideo, tempAudio, logFile;
    private final String ffmpeg;
    private final Process encoder;
    private final OutputStream videoOut;
    private final OutputStream audioOut;
    private final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(16);
    private final Thread writer;
    private volatile IOException failure;
    private volatile boolean closed = false;
    private volatile long framesWritten = 0;

    //Audio of the frame currently being emulated (guarded by this).
    private short[] pending = new short[4096];
    private int pendingCount = 0;
    private double prevInput = 0, prevOutput = 0;

    //Locates a working ffmpeg: the given path if any, else whatever is on PATH. Null if neither runs.
    public static String findFfmpeg(String configuredPath) {
        List<String> candidates = new ArrayList<>();
        if (configuredPath != null && !configuredPath.isBlank()) candidates.add(configuredPath);
        candidates.add("ffmpeg");
        for (String candidate : candidates) {
            try {
                Process p = new ProcessBuilder(candidate, "-version")
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                if (p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0) return candidate;
                p.destroyForcibly();
            } catch (IOException e) {
                //not runnable - try the next one
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    public VideoDumper(File output, String ffmpeg) throws IOException {
        this.output = output;
        this.ffmpeg = ffmpeg;
        File dir = output.getAbsoluteFile().getParentFile();
        String base = output.getName();
        tempVideo = new File(dir, base + ".video.tmp.mp4");
        tempAudio = new File(dir, base + ".audio.tmp.pcm");
        logFile = new File(dir, base + ".ffmpeg.log");

        audioOut = new BufferedOutputStream(new FileOutputStream(tempAudio), 1 << 16);
        //Fragmented MP4 for the intermediate: exact frame timing, and still readable if the emulator dies mid-dump.
        ProcessBuilder pb = new ProcessBuilder(ffmpeg, "-y", "-hide_banner", "-loglevel", "error", "-nostats",
                "-f", "rawvideo", "-pix_fmt", "bgr24", "-s", OUT_W + "x" + OUT_H, "-framerate", FRAME_RATE, "-i", "-",
                "-vf", "scale=out_color_matrix=bt709:out_range=tv",
                "-c:v", "libx264", "-preset", "veryfast", "-crf", "15", "-pix_fmt", "yuv420p",
                "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv",
                "-movflags", "+frag_keyframe+empty_moov", tempVideo.getPath());
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile);
        try {
            encoder = pb.start();
        } catch (IOException e) {
            audioOut.close();
            tempAudio.delete();
            throw e;
        }
        videoOut = encoder.getOutputStream();
        writer = new Thread(this::writerLoop, "NES-VideoDump");
        writer.setDaemon(true);
        writer.start();
    }

    public File getOutput() { return output; }
    public long getFramesWritten() { return framesWritten; }
    public IOException getFailure() { return failure; }

    //One 44100Hz sample of raw APU mixer output (see APU.clock). Emulation thread.
    public synchronized void audioSample(double sample) {
        double filtered = sample - prevInput + HIGH_PASS_R * prevOutput;
        prevInput = sample;
        prevOutput = filtered;
        int pcm = (int) Math.round(filtered * 32767.0 * 2.0);
        if (pcm > 32767) pcm = 32767;
        if (pcm < -32768) pcm = -32768;
        if (pendingCount == pending.length) {
            //Far more than a frame of audio with no frame end: cycles are being run that are not part of the
            //picture (TAS brute force, rewind replay). Only the most recent audio can belong to the next frame.
            System.arraycopy(pending, pending.length - SAMPLES_PER_FRAME, pending, 0, SAMPLES_PER_FRAME);
            pendingCount = SAMPLES_PER_FRAME;
        }
        pending[pendingCount++] = (short) pcm;
    }

    //Called when a frame finishes emulating. keep=false discards it (and its audio): frames that are re-derived
    //off screen, such as a TAS Maker rewind replaying from a savestate. Blocks briefly if the encoder falls
    //behind rather than dropping a frame.
    public void endFrame(int[] pixels, boolean overlay, int bits1, int bits2, boolean keep) {
        Frame f = new Frame();
        synchronized (this) {
            int count = pendingCount;
            pendingCount = 0;
            if (!keep || closed || failure != null) return;
            int from = count > SAMPLES_PER_FRAME * 2 ? count - SAMPLES_PER_FRAME : 0;
            f.audio = java.util.Arrays.copyOfRange(pending, from, count);
        }
        f.pixels = pixels;
        f.overlay = overlay;
        f.bits1 = bits1;
        f.bits2 = bits2;
        try {
            while (!queue.offer(f, 100, TimeUnit.MILLISECONDS)) {
                if (failure != null || closed) return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void writerLoop() {
        BufferedImage src = new BufferedImage(SRC_W, SRC_H, BufferedImage.TYPE_INT_RGB);
        int[] srcPixels = ((DataBufferInt) src.getRaster().getDataBuffer()).getData();
        BufferedImage out = new BufferedImage(OUT_W, OUT_H, BufferedImage.TYPE_3BYTE_BGR);
        byte[] outBytes = ((DataBufferByte) out.getRaster().getDataBuffer()).getData();
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        Rectangle bounds = new Rectangle(0, 0, OUT_W, OUT_H);
        byte[] audioBytes = new byte[8192];
        try {
            while (true) {
                Frame f = queue.take();
                if (f == END) break;
                System.arraycopy(f.pixels, 0, srcPixels, 0, srcPixels.length);
                g.drawImage(src, 0, 0, OUT_W, OUT_H, null);
                if (f.overlay) NESDisplayPanel.paintInputOverlay(g, bounds, f.bits1, f.bits2);
                videoOut.write(outBytes);
                int n = 0;
                for (short s : f.audio) {
                    audioBytes[n++] = (byte) s;
                    audioBytes[n++] = (byte) (s >> 8);
                }
                audioOut.write(audioBytes, 0, n);
                framesWritten++;
            }
        } catch (IOException e) {
            failure = new IOException("ffmpeg stopped accepting video" + logTail(), e);
            queue.clear();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            g.dispose();
        }
    }

    //Stops the dump and builds the final .mp4. Blocks until ffmpeg is done (seconds; the video is already encoded,
    //only the audio is compressed here), so call it off the emulation thread. Returns the number of frames dumped.
    public long finish() throws IOException {
        closed = true;
        try {
            //The writer may be mid-queue: let it drain, then hand it the end marker.
            while (writer.isAlive() && !queue.offer(END, 100, TimeUnit.MILLISECONDS)) { }
            writer.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try { videoOut.close(); } catch (IOException ignored) { }
        try { audioOut.close(); } catch (IOException ignored) { }
        int exit = waitFor(encoder);
        try {
            if (failure != null) throw failure;
            if (exit != 0) throw new IOException("ffmpeg video encode failed (exit " + exit + ")" + logTail());
            if (framesWritten == 0) throw new IOException("No frames were emulated during the dump, so no video was written.");

            ProcessBuilder pb = new ProcessBuilder(ffmpeg, "-y", "-hide_banner", "-loglevel", "error", "-nostats",
                    "-i", tempVideo.getPath(),
                    "-f", "s16le", "-ar", String.valueOf(AUDIO_HZ), "-ac", "1", "-i", tempAudio.getPath(),
                    "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy", "-c:a", "aac", "-b:a", "192k",
                    "-movflags", "+faststart", "-f", "mp4", output.getPath());
            pb.redirectErrorStream(true);
            pb.redirectOutput(logFile);
            int muxExit = waitFor(pb.start());
            if (muxExit != 0) {
                output.delete();
                throw new IOException("ffmpeg could not build the .mp4 (exit " + muxExit + ")" + logTail());
            }
            return framesWritten;
        } finally {
            tempVideo.delete();
            tempAudio.delete();
            logFile.delete();
        }
    }

    private static int waitFor(Process p) {
        try {
            return p.waitFor();
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    private String logTail() {
        try {
            String log = Files.readString(logFile.toPath()).trim();
            if (log.isEmpty()) return "";
            return ":\n" + (log.length() > 600 ? log.substring(log.length() - 600) : log);
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }
}
