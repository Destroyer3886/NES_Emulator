import java.awt.Point;

//NES Zapper light gun. Drives bits 3 (light sense, active LOW) and 4 (trigger) of $4016/$4017;
//it never drives bit 0, so a port with a Zapper attached reads 0 there.
//
//Aim comes from the mouse over the game screen (NES pixel coords, or offscreen), and the trigger from
//mouse button 1. Light detection follows the CRT model: the photodiode only sees the electron beam, so a
//pixel counts as "lit" when the PPU has already drawn it this frame (the beam is at or past it), it was drawn
//within the last ~20 scanlines (phosphor persistence), and it is bright enough.
public class Zapper {
    private static final int PERSISTENCE_SCANLINES = 20;
    //Sum of R+G+B that counts as light; Mesen uses the same threshold.
    private static final int BRIGHTNESS_THRESHOLD = 85;
    //Small window around the aim point so a 1-pixel-wide target still registers.
    private static final int DETECT_RADIUS = 1;
    //A real trigger pull lasts well over a frame; a fast mouse click might not, so the trigger stays
    //"pulled" for at least this long after the press even if the button has already been released.
    private static final long MIN_TRIGGER_NANOS = 100_000_000L;

    private final PPU ppu;
    private final NESDisplayPanel display;

    //-1 = pointing away from the screen (used by games for reloading / no light)
    private volatile int aimX = -1;
    private volatile int aimY = -1;
    private volatile boolean buttonHeld = false;
    private volatile long pressedAtNanos = 0;
    //While the TAS Maker or movie playback drives the Zapper, mouse input is ignored and the trigger has no
    //minimum hold time (the movie decides exactly which frames it is pulled on).
    private volatile boolean scripted = false;

    public Zapper(PPU ppu, NESDisplayPanel display) {
        this.ppu = ppu;
        this.display = display;
    }

    //Called from the Swing thread on mouse move/drag; null means the pointer is off the game image.
    public void setAim(Point nesPixel) {
        if (scripted) return;
        if (nesPixel == null) {
            aimX = -1;
            aimY = -1;
        } else {
            aimX = nesPixel.x;
            aimY = nesPixel.y;
        }
    }

    public void setTrigger(boolean held) {
        if (scripted) return;
        if (held && !buttonHeld) pressedAtNanos = System.nanoTime();
        buttonHeld = held;
    }

    //Movie-driven state for one frame: aim in NES pixels (either coordinate < 0 = off screen) and trigger.
    public void setScriptedState(int x, int y, boolean trigger) {
        scripted = true;
        if (x < 0 || y < 0) { x = -1; y = -1; }
        aimX = x;
        aimY = y;
        buttonHeld = trigger;
    }

    //Hands the Zapper back to the mouse (TAS Maker closed / movie finished).
    public void endScripted() {
        scripted = false;
        aimX = -1;
        aimY = -1;
        buttonHeld = false;
        pressedAtNanos = 0;
    }

    public boolean isTriggerPulled() {
        if (buttonHeld) return true;
        return !scripted && pressedAtNanos != 0 && System.nanoTime() - pressedAtNanos < MIN_TRIGGER_NANOS;
    }

    //Bits 3 and 4 as they appear on the controller port data lines.
    public int readBits() {
        int bits = 0;
        if (!isLightSensed()) bits |= 0x08; //bit 3 is 0 when light IS detected
        if (isTriggerPulled()) bits |= 0x10;
        return bits;
    }

    public boolean isLightSensed() {
        int ax = aimX, ay = aimY;
        if (ax < 0 || ay < 0 || display == null) return false;
        int scanline = ppu.scanline;
        int cycle = ppu.cycle;
        for (int dy = -DETECT_RADIUS; dy <= DETECT_RADIUS; dy++) {
            int y = ay + dy;
            if (y < 0 || y >= NESDisplayPanel.VIEW_HEIGHT) continue;
            //Only pixels the beam has already drawn this frame and that are still glowing
            if (scanline < y || scanline - y > PERSISTENCE_SCANLINES) continue;
            for (int dx = -DETECT_RADIUS; dx <= DETECT_RADIUS; dx++) {
                int x = ax + dx;
                if (x < 0 || x >= NESDisplayPanel.VIEW_WIDTH) continue;
                if (scanline == y && cycle <= x) continue; //beam hasn't reached this pixel yet
                if (brightness(display.getPixel(x, y)) >= BRIGHTNESS_THRESHOLD) return true;
            }
        }
        return false;
    }

    private static int brightness(int rgb) {
        return (rgb & 0xFF) + ((rgb >> 8) & 0xFF) + ((rgb >> 16) & 0xFF);
    }
}
