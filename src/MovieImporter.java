import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

//Reads other emulators' movie files - FCEUX (.fm2 text or binary, .fm3 TAS Editor projects) and BizHawk
//(.bk2, .tasproj) - into this emulator's packed per-frame input format (see the bit layout below), so
//the TAS Maker and "Play Movie" can treat them exactly like a native .tas file.
public final class MovieImporter {
    private MovieImporter() {}

    //---- Packed per-frame input layout (one long per frame; 0 = nothing pressed) ----
    //bits 0-7   controller 1, LSB first: A, B, Select, Start, Up, Down, Left, Right
    //bits 8-16  Zapper X + 1, bits 17-25 Zapper Y + 1 (0 = blank / off screen), bit 26 Zapper trigger
    //bits 32-39 controller 2, same button order as controller 1
    //bit 40     Reset button pressed at the start of this frame, bit 41 = power cycle at the start of this frame
    public static final int ZAPPER_X_SHIFT = 8;
    public static final int ZAPPER_Y_SHIFT = 17;
    public static final long ZAPPER_COORD_MASK = 0x1FF;
    public static final long ZAPPER_TRIGGER_BIT = 1L << 26;
    public static final int P2_SHIFT = 32;
    public static final long P2_MASK = 0xFFL << P2_SHIFT;
    public static final long RESET_BIT = 1L << 40;
    public static final long POWER_BIT = 1L << 41;

    //How a foreign movie's frame numbering maps onto this emulator's rows: movie frame N is applied on row
    //N + offset (negative = the movie's first frames are dropped). Games boot later in the other emulators
    //than here, because this PPU powers on with the VBlank flag already set (as consoles usually do) and so
    //the usual "wait for two VBlanks" boot code gets its first one for free: NesHawk is 1 frame behind,
    //FCEUX 2 (the same frames the "R08 to Movie" exports pad with). The BizHawk value is verified against
    //the per-frame savestates inside real .tasproj files: with -1 the console RAM matches BizHawk's on every
    //frame of whole SMB1 / SMB3 movies, with 0 every input reaches the game one frame late and the movie
    //desyncs as soon as the RNG or frame counter matters.
    public static final int BIZHAWK_FRAME_OFFSET = -1;
    public static final int FCEUX_FRAME_OFFSET = -2;

    public static final String[] EXTENSIONS = {"fm2", "fm3", "bk2", "tasproj"};

    public static boolean isForeignMovie(File file) {
        String name = file.getName().toLowerCase(Locale.ROOT);
        for (String ext : EXTENSIONS) if (name.endsWith("." + ext)) return true;
        return false;
    }

    public static final class Movie {
        public String format = "";
        //One packed value per movie frame, in the movie's own frame numbering (see rows()).
        public final List<Long> frames = new ArrayList<>();
        //Movie frame -> label (BizHawk .tasproj markers only).
        public final TreeMap<Integer, String> markers = new TreeMap<>();
        public boolean zapperPort1, zapperPort2;
        public int frameOffset;
        //Hash the movie recorded for its ROM: FCEUX = base64 MD5 of PRG+CHR, BizHawk = hex SHA-1.
        public String romMd5Base64, romSha1;
        public String romName;
        //Non-fatal problems worth telling the user about (PAL movie, unsupported peripherals...).
        public final Set<String> warnings = new LinkedHashSet<>();

        //The movie as TAS Maker rows (tasInputs' numbering: row 0 is held from power-on), frame offset applied.
        public List<Long> rows() {
            List<Long> rows = new ArrayList<>(Math.max(1, frames.size() + Math.max(0, frameOffset)));
            for (int i = 0; i < frameOffset; i++) rows.add(0L);
            for (int i = Math.max(0, -frameOffset); i < frames.size(); i++) rows.add(frames.get(i));
            if (rows.isEmpty()) rows.add(0L);
            //Row 0 runs from this emulator's own power-on, so a power cycle there would be redundant.
            rows.set(0, rows.get(0) & ~POWER_BIT);
            return rows;
        }

        public TreeMap<Integer, String> rowMarkers() {
            TreeMap<Integer, String> shifted = new TreeMap<>();
            int rowCount = rows().size();
            for (java.util.Map.Entry<Integer, String> e : markers.entrySet()) {
                int row = Math.max(0, e.getKey() + frameOffset);
                if (row < rowCount) shifted.putIfAbsent(row, e.getValue());
            }
            return shifted;
        }

        public boolean usesAny(long mask) {
            for (long v : rows()) if ((v & mask) != 0) return true;
            return false;
        }
    }

    public static Movie read(File file) throws IOException {
        byte[] data = Files.readAllBytes(file.toPath());
        boolean zip = data.length >= 4 && data[0] == 'P' && data[1] == 'K' && data[2] == 3 && data[3] == 4;
        Movie movie = zip ? readBizHawk(file) : readFceux(data);
        if (movie.frames.isEmpty()) throw new IOException("The movie contains no input frames.");
        return movie;
    }

    public static long withZapper(long v, int x, int y, boolean trigger) {
        if (x < 0 || x > 255 || y < 0 || y > 239) { x = -1; y = -1; } //aimed off screen
        v &= ~((ZAPPER_COORD_MASK << ZAPPER_X_SHIFT) | (ZAPPER_COORD_MASK << ZAPPER_Y_SHIFT) | ZAPPER_TRIGGER_BIT);
        v |= ((long) (x + 1) << ZAPPER_X_SHIFT) | ((long) (y + 1) << ZAPPER_Y_SHIFT);
        if (trigger) v |= ZAPPER_TRIGGER_BIT;
        return v;
    }

    //================================ FCEUX (.fm2 / .fm3) ================================

    //FCEUX port device ids (the "port0"/"port1" header keys).
    private static final int SI_NONE = 0, SI_GAMEPAD = 1, SI_ZAPPER = 2;

    //A .fm2 is "key value" header lines followed by the input log: either one "|commands|port0|port1|port2|"
    //text line per frame, or (header "binary 1") raw records straight after the first '|'. A .fm3 is the same
    //thing with the TAS Editor's own binary data appended; its "length" header says where the input log stops.
    private static Movie readFceux(byte[] data) throws IOException {
        Movie movie = new Movie();
        movie.format = "FCEUX";
        movie.frameOffset = FCEUX_FRAME_OFFSET;
        int[] ports = {SI_GAMEPAD, SI_GAMEPAD};
        boolean fourscore = false, binary = false, sawVersion = false;
        int length = -1;

        int pos = 0;
        while (pos < data.length) {
            if (data[pos] == '|') break; //input log starts
            int end = pos;
            while (end < data.length && data[end] != '\n' && data[end] != '\r') end++;
            String line = new String(data, pos, end - pos, StandardCharsets.ISO_8859_1).trim();
            pos = end;
            while (pos < data.length && (data[pos] == '\n' || data[pos] == '\r')) pos++;
            if (line.isEmpty()) continue;
            int space = line.indexOf(' ');
            String key = space < 0 ? line : line.substring(0, space);
            String value = space < 0 ? "" : line.substring(space + 1).trim();
            switch (key) {
                case "version": sawVersion = true; break;
                case "palFlag": if (isTrue(value)) movie.warnings.add("This is a PAL movie; this emulator runs NTSC timing, so it will probably desync."); break;
                case "fourscore": fourscore = isTrue(value); break;
                case "binary": binary = isTrue(value); break;
                case "length": length = parseIntOr(value, -1); break;
                case "port0": ports[0] = parseIntOr(value, SI_GAMEPAD); break;
                case "port1": ports[1] = parseIntOr(value, SI_GAMEPAD); break;
                case "port2": if (parseIntOr(value, 0) != 0) movie.warnings.add("The movie uses a Famicom expansion-port device, which isn't supported; its input is ignored."); break;
                case "FDS": if (isTrue(value)) movie.warnings.add("This is a Famicom Disk System movie; disk commands are ignored."); break;
                case "romFilename": movie.romName = value; break;
                case "romChecksum": if (value.startsWith("base64:")) movie.romMd5Base64 = value.substring(7); break;
                case "savestate": throw new IOException("This movie starts from a savestate, not from power-on, so it can't be played here.");
                default: break;
            }
        }
        if (!sawVersion) throw new IOException("Not an FCEUX movie (no \"version\" header found).");
        if (fourscore) movie.warnings.add("The movie uses the Four Score (4 players); only players 1 and 2 are imported.");
        for (int p = 0; p < 2; p++) {
            if (!fourscore && ports[p] != SI_NONE && ports[p] != SI_GAMEPAD && ports[p] != SI_ZAPPER) {
                movie.warnings.add("Port " + (p + 1) + " uses an unsupported input device; its input is ignored.");
            }
        }
        movie.zapperPort1 = !fourscore && ports[0] == SI_ZAPPER;
        movie.zapperPort2 = !fourscore && ports[1] == SI_ZAPPER;

        if (binary) readFceuxBinary(movie, data, pos + 1, ports, fourscore, length);
        else readFceuxText(movie, data, pos, ports, fourscore, length);
        return movie;
    }

    private static void readFceuxText(Movie movie, byte[] data, int pos, int[] ports, boolean fourscore, int length) {
        while (pos < data.length && data[pos] == '|' && (length < 0 || movie.frames.size() < length)) {
            int end = pos;
            while (end < data.length && data[end] != '\n' && data[end] != '\r') end++;
            String[] fields = new String(data, pos, end - pos, StandardCharsets.ISO_8859_1).split("\\|", -1);
            pos = end;
            while (pos < data.length && (data[pos] == '\n' || data[pos] == '\r')) pos++;

            //fields[0] is the empty text before the leading '|', fields[1] the command bitmask.
            long v = fields.length > 1 ? fceuxCommands(movie, parseIntOr(fields[1].trim(), 0)) : 0;
            for (int p = 0; p < 2; p++) {
                String field = fields.length > 2 + p ? fields[2 + p] : "";
                int device = fourscore ? SI_GAMEPAD : ports[p];
                if (device == SI_GAMEPAD) {
                    //"RLDUTSBA": the first character is bit 7 (Right), the last is bit 0 (A).
                    long buttons = 0;
                    for (int i = 0; i < 8 && i < field.length(); i++) {
                        char c = field.charAt(i);
                        if (c != '.' && c != ' ') buttons |= 1L << (7 - i);
                    }
                    v |= p == 0 ? buttons : buttons << P2_SHIFT;
                } else if (device == SI_ZAPPER) {
                    //"x y trigger ..." (the rest is FCEUX's own hit-detection bookkeeping).
                    String[] parts = field.trim().split("\\s+");
                    if (parts.length >= 3) {
                        v = withZapper(v, parseIntOr(parts[0], -1), parseIntOr(parts[1], -1), (parseIntOr(parts[2], 0) & 1) != 0);
                    }
                }
            }
            movie.frames.add(v);
        }
    }

    //Binary records: 1 command byte, then per port a gamepad byte (already in this emulator's bit order) or
    //a 12-byte Zapper record (x, y, trigger, bogo, 8-byte hit cycle); Four Score movies store 4 gamepad bytes.
    private static void readFceuxBinary(Movie movie, byte[] data, int pos, int[] ports, boolean fourscore, int length) {
        int recordSize = 1;
        if (fourscore) recordSize += 4;
        else for (int p = 0; p < 2; p++) recordSize += ports[p] == SI_GAMEPAD ? 1 : ports[p] == SI_ZAPPER ? 12 : 0;
        int count = Math.max(0, (data.length - pos) / recordSize);
        if (length >= 0) count = Math.min(count, length);
        for (int n = 0; n < count; n++) {
            long v = fceuxCommands(movie, data[pos++] & 0xFF);
            if (fourscore) {
                v |= data[pos] & 0xFFL;
                v |= (data[pos + 1] & 0xFFL) << P2_SHIFT;
                pos += 4;
            } else {
                for (int p = 0; p < 2; p++) {
                    if (ports[p] == SI_GAMEPAD) {
                        long buttons = data[pos++] & 0xFFL;
                        v |= p == 0 ? buttons : buttons << P2_SHIFT;
                    } else if (ports[p] == SI_ZAPPER) {
                        v = withZapper(v, data[pos] & 0xFF, data[pos + 1] & 0xFF, (data[pos + 2] & 1) != 0);
                        pos += 12;
                    }
                }
            }
            movie.frames.add(v);
        }
    }

    //Command bitmask: 1 = reset, 2 = power, 4/8 = FDS disk insert/select, 16 = VS coin.
    private static long fceuxCommands(Movie movie, int commands) {
        long v = 0;
        if ((commands & 1) != 0) v |= RESET_BIT;
        if ((commands & 2) != 0) v |= POWER_BIT;
        if ((commands & ~3) != 0) movie.warnings.add("The movie uses FDS / VS System commands, which are ignored.");
        return v;
    }

    //================================ BizHawk (.bk2 / .tasproj) ================================

    //Both are zip archives: "Header.txt" (key value lines), "Input Log.txt" ("LogKey:" naming every column,
    //then one "|group|group|...|" line per frame) and, for .tasproj, "Markers.txt" ("frame<TAB>label").
    private static Movie readBizHawk(File file) throws IOException {
        Movie movie = new Movie();
        movie.format = "BizHawk";
        movie.frameOffset = BIZHAWK_FRAME_OFFSET;
        String header = null, inputLog = null, markers = null;
        try (ZipFile zip = new ZipFile(file)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (name.equals("header.txt")) header = readEntry(zip, entry);
                else if (name.equals("input log.txt")) inputLog = readEntry(zip, entry);
                else if (name.equals("markers.txt")) markers = readEntry(zip, entry);
            }
        }
        if (inputLog == null) throw new IOException("Not a BizHawk movie (no \"Input Log.txt\" inside the archive).");

        if (header != null) {
            for (String raw : header.split("\\r?\\n")) {
                String line = raw.trim();
                int space = line.indexOf(' ');
                if (space < 0) continue;
                String key = line.substring(0, space).toLowerCase(Locale.ROOT);
                String value = line.substring(space + 1).trim();
                switch (key) {
                    case "platform":
                        if (!value.equalsIgnoreCase("NES")) throw new IOException("This is a " + value + " movie, not an NES movie.");
                        break;
                    case "core":
                        if (value.toLowerCase(Locale.ROOT).startsWith("sub")) {
                            movie.warnings.add("This movie was made on " + value + " (sub-frame input); its rows aren't whole frames, so it will desync.");
                        }
                        break;
                    case "pal": if (isTrue(value)) movie.warnings.add("This is a PAL movie; this emulator runs NTSC timing, so it will probably desync."); break;
                    case "startsfromsavestate":
                        if (isTrue(value)) throw new IOException("This movie starts from a savestate, not from power-on, so it can't be played here.");
                        break;
                    case "startsfromsaveram":
                        if (isTrue(value)) movie.warnings.add("This movie starts from existing save RAM, which isn't imported; it may desync.");
                        break;
                    case "sha1": movie.romSha1 = value.toUpperCase(Locale.ROOT); break;
                    case "gamename": movie.romName = value; break;
                    default: break;
                }
            }
        }

        //Default column layout for logs written before BizHawk added the LogKey line.
        List<String[]> groups = parseLogKey("#Power|Reset|#P1 Up|P1 Down|P1 Left|P1 Right|P1 Start|P1 Select|P1 B|P1 A|"
                + "#P2 Up|P2 Down|P2 Left|P2 Right|P2 Start|P2 Select|P2 B|P2 A|");
        Set<String> ignored = new LinkedHashSet<>();
        for (String raw : inputLog.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith("LogKey:")) {
                groups = parseLogKey(line.substring(7).trim());
                for (String[] group : groups) {
                    for (String key : group) {
                        if (key.startsWith("P1 ") && (key.endsWith("Zapper X") || key.endsWith("Fire"))) movie.zapperPort1 = true;
                        if (key.startsWith("P2 ") && (key.endsWith("Zapper X") || key.endsWith("Fire"))) movie.zapperPort2 = true;
                    }
                }
            } else if (line.startsWith("|")) {
                movie.frames.add(parseBizHawkLine(line, groups, ignored));
            }
        }
        if (!ignored.isEmpty()) {
            movie.warnings.add("Unsupported inputs used by the movie were ignored: " + String.join(", ", ignored) + ".");
        }

        if (markers != null) {
            for (String raw : markers.split("\\r?\\n")) {
                int tab = raw.indexOf('\t');
                if (tab <= 0) continue;
                int frame = parseIntOr(raw.substring(0, tab).trim(), -1);
                if (frame >= 0) movie.markers.put(frame, raw.substring(tab + 1).trim());
            }
        }
        return movie;
    }

    //"#Power|Reset|#P1 Up|...|#P2 Up|...|" -> one String[] of column names per '#' group.
    private static List<String[]> parseLogKey(String logKey) {
        List<String[]> groups = new ArrayList<>();
        for (String group : logKey.split("#")) {
            if (group.trim().isEmpty()) continue;
            List<String> keys = new ArrayList<>();
            for (String key : group.split("\\|")) if (!key.trim().isEmpty()) keys.add(key.trim());
            groups.add(keys.toArray(new String[0]));
        }
        return groups;
    }

    //Each '|'-separated group holds its columns back to back: a button is one character ('.' = released),
    //an analog value (Zapper X/Y, SubNESHawk's Reset Cycle) is a number terminated by a comma.
    private static long parseBizHawkLine(String line, List<String[]> groups, Set<String> ignored) {
        String body = line.substring(1);
        if (body.endsWith("|")) body = body.substring(0, body.length() - 1);
        String[] fields = body.split("\\|", -1);
        long v = 0;
        int zapperX = -1, zapperY = -1;
        boolean zapperSeen = false, zapperFire = false;
        for (int g = 0; g < groups.size() && g < fields.length; g++) {
            String field = fields[g];
            int pos = 0;
            for (String key : groups.get(g)) {
                if (pos >= field.length()) break;
                char c = field.charAt(pos);
                boolean pressed = false;
                int number = 0;
                boolean analog = c == ' ' || c == '-' || Character.isDigit(c);
                if (analog) {
                    int comma = field.indexOf(',', pos);
                    if (comma < 0) comma = field.length();
                    number = parseIntOr(field.substring(pos, comma).trim(), 0);
                    pos = comma + 1;
                } else {
                    pressed = c != '.';
                    pos++;
                }

                int player = key.startsWith("P1 ") ? 1 : key.startsWith("P2 ") ? 2 : 0;
                String name = player != 0 ? key.substring(3) : key;
                long bit = 0;
                switch (name) {
                    case "A": bit = 0x01; break;
                    case "B": bit = 0x02; break;
                    case "Select": bit = 0x04; break;
                    case "Start": bit = 0x08; break;
                    case "Up": bit = 0x10; break;
                    case "Down": bit = 0x20; break;
                    case "Left": bit = 0x40; break;
                    case "Right": bit = 0x80; break;
                    default: break;
                }
                if (player != 0 && bit != 0) {
                    if (pressed) v |= player == 1 ? bit : bit << P2_SHIFT;
                } else if (player != 0 && name.equals("Zapper X")) {
                    zapperSeen = true; zapperX = number;
                } else if (player != 0 && name.equals("Zapper Y")) {
                    zapperSeen = true; zapperY = number;
                } else if (player != 0 && name.equals("Fire")) {
                    zapperSeen = true; zapperFire = pressed;
                } else if (key.equals("Reset")) {
                    if (pressed) v |= RESET_BIT;
                } else if (key.equals("Power")) {
                    if (pressed) v |= POWER_BIT;
                } else if (pressed || (analog && number != 0)) {
                    ignored.add(key);
                }
            }
        }
        if (zapperSeen) v = withZapper(v, zapperX, zapperY, zapperFire);
        return v;
    }

    private static String readEntry(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream in = zip.getInputStream(entry)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
            return text.startsWith("﻿") ? text.substring(1) : text;
        }
    }

    private static boolean isTrue(String value) {
        return value.equals("1") || value.equalsIgnoreCase("true");
    }

    private static int parseIntOr(String text, int fallback) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}
