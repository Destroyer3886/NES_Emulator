import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

//The one gate every outgoing network action of an emulated cartridge goes through (today: the Rainbow board's
//Wi-Fi chip, see RainbowNet). Nothing in the emulator opens a socket, resolves a host name or downloads a file
//for a game without request() having returned true for that destination first.
//  DISABLED - the Wi-Fi chip does not exist: the board behaves exactly as it did before Wi-Fi was emulated
//  ASK      - (default) the user is asked the first time a game wants to reach a destination; the answer is
//             remembered until another ROM is loaded, the permissions are forgotten from the menu, or the
//             emulator closes
//  ALLOW    - games go online without asking
//With no prompt installed (the headless test runners) ASK refuses everything.
final class NetAccess {
    enum Mode { DISABLED, ASK, ALLOW }

    interface Prompt {
        //Blocks until the user has answered. Called on a background thread, never on the emulation thread.
        boolean allow(String who, String request);
    }

    private static volatile Mode mode = Mode.ASK;
    private static volatile Prompt prompt;
    private static final Map<String, Boolean> decisions = new ConcurrentHashMap<>();
    private static final Object asking = new Object(); //one question on screen at a time

    private NetAccess() {}

    static Mode mode() { return mode; }

    static void setMode(Mode m) {
        mode = m == null ? Mode.ASK : m;
        if (mode == Mode.DISABLED) RainbowNet.closeAll();
    }

    static Mode parseMode(String text) {
        try { return Mode.valueOf(String.valueOf(text).trim().toUpperCase()); }
        catch (IllegalArgumentException e) { return Mode.ASK; }
    }

    static void setPrompt(Prompt p) { prompt = p; }

    //Drops every remembered answer, so the next attempt asks again
    static void forget() { decisions.clear(); }

    //who: the game asking. request: what it wants, in words ("Connect to example.org, port 1234 (TCP)").
    //destination: what the answer is remembered for. May block on the user; call it from a worker thread.
    static boolean request(String who, String request, String destination) {
        Mode m = mode;
        if (m == Mode.DISABLED) return false;
        if (m == Mode.ALLOW) return true;
        String key = destination.toLowerCase();
        Boolean known = decisions.get(key);
        if (known != null) return known;
        synchronized (asking) {
            known = decisions.get(key);
            if (known != null) return known;
            Prompt p = prompt;
            boolean ok = false;
            if (p != null) {
                try { ok = p.allow(who, request); }
                catch (RuntimeException e) { ok = false; }
            }
            m = mode; //the setting may have been changed while the question was on screen
            if (m == Mode.DISABLED) return false;
            if (m == Mode.ALLOW) return true;
            decisions.put(key, ok);
            return ok;
        }
    }
}
