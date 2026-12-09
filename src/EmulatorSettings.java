import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

//Everything the emulator remembers between runs (key bindings, recent files, preferences), kept in one
//settings.properties file in the per-user config folder:
//  Windows: %APPDATA%\NESEmulator          macOS: ~/Library/Application Support/NESEmulator
//  Linux/other: $XDG_CONFIG_HOME/NESEmulator, or ~/.config/NESEmulator
//(-Dnesemu.configdir=<folder> overrides it, for tests.) Every setter writes the file straight away, so nothing is
//lost if the emulator is killed. A missing/unreadable/unwritable file is never fatal - it just means defaults.
final class EmulatorSettings {
    static final int MAX_RECENT = 10;
    private static final String APP_FOLDER = "NESEmulator";
    private static final String FILE_NAME = "settings.properties";
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");

    //One remembered file plus whatever was remembered about it (e.g. an .r08's playback options).
    static final class Recent {
        final String path;
        final Map<String, String> extra = new LinkedHashMap<>();

        Recent(String path) { this.path = path; }

        Recent with(String key, Object value) {
            if (value != null) extra.put(key, String.valueOf(value));
            return this;
        }

        String get(String key) { return extra.get(key); }
        boolean getBoolean(String key) { return Boolean.parseBoolean(extra.get(key)); }
        int getInt(String key, int fallback) {
            try { return Integer.parseInt(extra.get(key)); } catch (NumberFormatException e) { return fallback; }
        }
    }

    private final Properties props = new Properties();
    private final Path file;

    private EmulatorSettings(Path file) { this.file = file; }

    static Path configDir() {
        String override = System.getProperty("nesemu.configdir");
        if (override != null && !override.isEmpty()) return Paths.get(override);
        String os = System.getProperty("os.name", "").toLowerCase();
        String home = System.getProperty("user.home", ".");
        if (WINDOWS) {
            String appData = System.getenv("APPDATA");
            Path base = appData != null && !appData.isEmpty() ? Paths.get(appData) : Paths.get(home, "AppData", "Roaming");
            return base.resolve(APP_FOLDER);
        }
        if (os.contains("mac")) return Paths.get(home, "Library", "Application Support", APP_FOLDER);
        String xdg = System.getenv("XDG_CONFIG_HOME");
        Path base = xdg != null && !xdg.isEmpty() ? Paths.get(xdg) : Paths.get(home, ".config");
        return base.resolve(APP_FOLDER);
    }

    static EmulatorSettings load() {
        EmulatorSettings settings;
        try {
            settings = new EmulatorSettings(configDir().resolve(FILE_NAME));
        } catch (RuntimeException e) { //e.g. an invalid path in APPDATA
            settings = new EmulatorSettings(Paths.get(FILE_NAME));
        }
        if (Files.isRegularFile(settings.file)) {
            try (Reader reader = Files.newBufferedReader(settings.file, StandardCharsets.UTF_8)) {
                settings.props.load(reader);
            } catch (IOException | IllegalArgumentException e) {
                System.err.println("Could not read settings (" + settings.file + "): " + e.getMessage());
            }
        }
        return settings;
    }

    Path file() { return file; }

    //Written to a temp file first and then moved over the real one, so a crash mid-write can't corrupt it.
    private synchronized void save() {
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(FILE_NAME + ".tmp");
            try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
                props.store(writer, "NES Emulator settings");
            }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            System.err.println("Could not save settings (" + file + "): " + e.getMessage());
        }
    }

    synchronized String getString(String key, String fallback) { return props.getProperty(key, fallback); }

    synchronized int getInt(String key, int fallback) {
        try { return Integer.parseInt(props.getProperty(key, "").trim()); } catch (NumberFormatException e) { return fallback; }
    }

    synchronized double getDouble(String key, double fallback) {
        try { return Double.parseDouble(props.getProperty(key, "").trim()); } catch (NumberFormatException e) { return fallback; }
    }

    synchronized boolean getBoolean(String key, boolean fallback) {
        String value = props.getProperty(key);
        return value == null ? fallback : Boolean.parseBoolean(value.trim());
    }

    synchronized void set(String key, Object value) {
        String text = String.valueOf(value);
        if (text.equals(props.getProperty(key))) return;
        props.setProperty(key, text);
        save();
    }

    //Recent-file lists, most recent first, stored as recent.<kind>.<index>.path plus one key per extra field.
    synchronized List<Recent> recents(String kind) {
        List<Recent> result = new ArrayList<>();
        for (int i = 0; i < MAX_RECENT; i++) {
            String prefix = "recent." + kind + "." + i + ".";
            String path = props.getProperty(prefix + "path");
            if (path == null || path.isEmpty()) break;
            Recent recent = new Recent(path);
            for (String key : props.stringPropertyNames()) {
                if (key.startsWith(prefix) && !key.equals(prefix + "path")) {
                    recent.extra.put(key.substring(prefix.length()), props.getProperty(key));
                }
            }
            result.add(recent);
        }
        return result;
    }

    //Puts the entry at the top of its list, replacing any older entry for the same file.
    synchronized void addRecent(String kind, Recent entry) {
        List<Recent> list = recents(kind);
        list.removeIf(r -> samePath(r.path, entry.path));
        list.add(0, entry);
        while (list.size() > MAX_RECENT) list.remove(list.size() - 1);
        storeRecents(kind, list);
    }

    synchronized void removeRecent(String kind, String path) {
        List<Recent> list = recents(kind);
        if (list.removeIf(r -> samePath(r.path, path))) storeRecents(kind, list);
    }

    synchronized void clearRecents(String kind) {
        storeRecents(kind, new ArrayList<>());
    }

    private void storeRecents(String kind, List<Recent> list) {
        String kindPrefix = "recent." + kind + ".";
        for (String key : props.stringPropertyNames()) if (key.startsWith(kindPrefix)) props.remove(key);
        for (int i = 0; i < list.size(); i++) {
            Recent recent = list.get(i);
            props.setProperty(kindPrefix + i + ".path", recent.path);
            for (Map.Entry<String, String> e : recent.extra.entrySet()) props.setProperty(kindPrefix + i + "." + e.getKey(), e.getValue());
        }
        save();
    }

    static boolean samePath(String a, String b) {
        if (a == null || b == null) return false;
        return WINDOWS ? a.equalsIgnoreCase(b) : a.equals(b);
    }
}
