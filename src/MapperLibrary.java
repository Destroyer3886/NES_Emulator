import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

//The res/Mappers folder: every *.mapper file in it describes one cartridge board (see README.md there) and is
//picked up automatically - at start-up and again whenever a ROM is loaded, so a file can be edited or dropped in
//while the emulator is running. A .nes file whose mapper number isn't one of the boards built into the emulator
//is run from the matching file. The built-in boards always win over a file with the same number.
final class MapperLibrary {
    static final String EXTENSION = ".mapper";

    static final class Def {
        File file;
        String source;
        String name;
        final List<Integer> ids = new ArrayList<>();
        int prgRamDefault, chrRamDefault;

        Mapper instantiate() { return new MapperScripted(this); }
    }

    private static final Map<Integer, Def> byId = new TreeMap<>();
    private static final Map<String, String> errors = new LinkedHashMap<>(); //file name -> what's wrong with it
    private static String stamp = null;
    private static File dir = null;

    private MapperLibrary() {}

    //Normally res/Mappers under the folder the emulator is started from; the test runners start elsewhere
    //in the tree, so look upwards too. -Dnes.mappers=<folder> overrides.
    private static File locate() {
        String prop = System.getProperty("nes.mappers");
        if (prop != null) return new File(prop);
        File base = new File("").getAbsoluteFile();
        for (int i = 0; i < 4 && base != null; i++, base = base.getParentFile()) {
            File d = new File(base, "res/Mappers");
            if (d.isDirectory()) return d;
            d = new File(base, "Mappers");
            if (d.isDirectory() && base.getName().equalsIgnoreCase("res")) return d;
        }
        return new File("res/Mappers");
    }

    static synchronized File folder() {
        if (dir == null) dir = locate();
        return dir;
    }

    //Rescans the folder if anything in it changed since the last look
    static synchronized void refresh() {
        File d = folder();
        File[] files = d.listFiles((f, n) -> n.toLowerCase().endsWith(EXTENSION));
        if (files == null) files = new File[0];
        java.util.Arrays.sort(files);
        StringBuilder sb = new StringBuilder();
        for (File f : files) sb.append(f.getName()).append('|').append(f.lastModified()).append('|').append(f.length()).append('\n');
        if (sb.toString().equals(stamp)) return;
        stamp = sb.toString();
        byId.clear();
        errors.clear();
        for (File f : files) {
            try {
                Def def = load(f);
                for (int id : def.ids) {
                    Def other = byId.get(id);
                    if (other != null) errors.put(f.getName(), "mapper " + id + " is already described by " + other.file.getName() + "; this file is ignored for it");
                    else byId.put(id, def);
                }
            } catch (IOException | RuntimeException e) {
                errors.put(f.getName(), e instanceof MapperScript.ScriptError || e instanceof IOException ? String.valueOf(e.getMessage()) : e.toString());
            }
        }
        for (Map.Entry<String, String> e : errors.entrySet()) System.err.println("res/Mappers: " + e.getKey() + ": " + e.getValue());
    }

    //Reads a file and test-compiles it against a blank cartridge, so mistakes are reported when the folder is
    //scanned rather than when a game happens to need the board
    private static Def load(File f) throws IOException {
        Def def = new Def();
        def.file = f;
        def.source = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        MapperScripted probe = new MapperScripted(def);
        probe.init(Cartridge.blank());
        MapperScript.Program p = probe.program();
        def.ids.addAll(p.mapperIds);
        def.name = p.name != null ? p.name : f.getName();
        def.prgRamDefault = p.prgRamDefault;
        def.chrRamDefault = p.chrRamDefault;
        return def;
    }

    static synchronized Def find(int mapperId) {
        refresh();
        return byId.get(mapperId);
    }

    static synchronized Map<Integer, Def> all() {
        refresh();
        return Collections.unmodifiableMap(new TreeMap<>(byId));
    }

    static synchronized Map<String, String> errors() {
        refresh();
        return Collections.unmodifiableMap(new LinkedHashMap<>(errors));
    }

    //The compile error of a broken file that claims this mapper number, for the "unsupported mapper" message
    static synchronized String errorFor(int mapperId) {
        refresh();
        for (Map.Entry<String, String> e : errors.entrySet()) {
            File f = new File(folder(), e.getKey());
            try {
                String src = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*mapper\\s+([0-9,\\s]+)").matcher(src);
                if (m.find()) for (String n : m.group(1).split(",")) if (n.trim().equals(String.valueOf(mapperId))) return e.getValue();
            } catch (IOException | RuntimeException ignored) { }
        }
        return null;
    }

    //One line per file, for the start-up log and the Tools menu
    static synchronized String summary() {
        refresh();
        StringBuilder sb = new StringBuilder("Mapper files in " + folder().getAbsolutePath() + ":\n");
        if (byId.isEmpty() && errors.isEmpty()) sb.append("  (none)\n");
        for (Map.Entry<Integer, Def> e : byId.entrySet()) {
            sb.append(String.format("  mapper %d: %s  [%s]%s%n", e.getKey(), e.getValue().name, e.getValue().file.getName(),
                    Cartridge.isBuiltIn(e.getKey()) ? "  - not used: this board is built into the emulator" : ""));
        }
        for (Map.Entry<String, String> e : errors.entrySet()) sb.append("  ERROR ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
        return sb.toString();
    }
}
