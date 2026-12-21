import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

//The Wi-Fi chip (ESP) of a Rainbow cartridge, speaking the Rainbow Net protocol documented in
//res/rainbow-net-master/rainbow-net.md. The board hands it one message at a time (send) and collects the
//chip's answers and whatever arrives from the network one message at a time (receive); a message is
//[length][command][data...], at most 256 bytes.
//
//What is real and what is made up:
//  - the game server connection (TCP, TLS, UDP, UDP address pool), pings and file downloads are real network
//    traffic, and every destination has to pass NetAccess.request() first
//  - the Wi-Fi side is made up: the chip always reports itself joined to one network, with a fixed private IP
//    and MAC address, so nothing about the real machine is shown to the game
//  - the chip's file storage (ESP flash and SD card) is a folder per ROM under the emulator's config folder
//
//Commands that can take a while (connecting, resolving a host, downloading, waiting for the user's answer to a
//permission question) run on the chip's own thread, like the separate processor it is; commands sent while it
//is busy queue up behind and are answered in order. Everything else is answered at once.
final class RainbowNet {
    //---- commands to the ESP ---------------------------------------------------------------------------
    private static final int ESP_GET_STATUS = 0, DEBUG_GET_LEVEL = 1, DEBUG_SET_LEVEL = 2, DEBUG_LOG = 3, BUFFER_CLEAR_RX_TX = 4,
            BUFFER_DROP_FROM_ESP = 5, ESP_GET_FIRMWARE_VERSION = 6, ESP_FACTORY_RESET = 7, ESP_RESTART = 8, WIFI_GET_STATUS = 9,
            WIFI_GET_SSID = 10, WIFI_GET_IP_ADDRESS = 11, WIFI_GET_CONFIG = 12, WIFI_SET_CONFIG = 13, AP_GET_SSID = 14,
            AP_GET_IP_ADDRESS = 15, RND_GET_BYTE = 16, RND_GET_BYTE_RANGE = 17, RND_GET_WORD = 18, RND_GET_WORD_RANGE = 19,
            SERVER_GET_STATUS = 20, SERVER_GET_PING = 21, SERVER_SET_PROTOCOL = 22, SERVER_GET_SETTINGS = 23, SERVER_SET_SETTINGS = 24,
            SERVER_GET_SAVED_SETTINGS = 25, SERVER_SET_SAVED_SETTINGS = 26, SERVER_RESTORE_SAVED_SETTINGS = 27, SERVER_CONNECT = 28,
            SERVER_DISCONNECT = 29, SERVER_SEND_MESSAGE = 30, NETWORK_SCAN = 31, NETWORK_GET_SCAN_RESULT = 32,
            NETWORK_GET_SCANNED_DETAILS = 33, NETWORK_GET_REGISTERED = 34, NETWORK_GET_REGISTERED_DETAILS = 35, NETWORK_REGISTER = 36,
            NETWORK_UNREGISTER = 37, NETWORK_SET_ACTIVE = 38, FILE_OPEN = 39, FILE_CLOSE = 40, FILE_STATUS = 41, FILE_EXISTS = 42,
            FILE_DELETE = 43, FILE_SET_CUR = 44, FILE_READ = 45, FILE_WRITE = 46, FILE_APPEND = 47, FILE_COUNT = 48, FILE_GET_LIST = 49,
            FILE_GET_FREE_ID = 50, FILE_GET_FS_INFO = 51, FILE_GET_INFO = 52, FILE_DOWNLOAD = 53, FILE_FORMAT = 54,
            UDP_ADDR_POOL_CLEAR = 55, UDP_ADDR_POOL_ADD = 56, UDP_ADDR_POOL_REMOVE = 57, UDP_ADDR_POOL_SEND_MESSAGE = 58,
            WIFI_GET_MAC_ADDRESS = 59, WIFI_CONNECT = 60, PING_START = 61, PING_GET_RESULT = 62, SERVER_PING_START = 63;

    //---- commands from the ESP -------------------------------------------------------------------------
    private static final int R_READY = 0, R_DEBUG_LEVEL = 1, R_FIRMWARE_VERSION = 2, R_FACTORY_RESET = 3, R_WIFI_STATUS = 4, R_SSID = 5,
            R_IP_ADDRESS = 6, R_WIFI_CONFIG = 7, R_RND_BYTE = 8, R_RND_WORD = 9, R_SERVER_STATUS = 10, R_SERVER_PING = 11,
            R_SERVER_SETTINGS = 12, R_MESSAGE_FROM_SERVER = 13, R_NETWORK_SCAN_RESULT = 14, R_NETWORK_SCANNED_DETAILS = 15,
            R_NETWORK_REGISTERED_DETAILS = 16, R_NETWORK_REGISTERED = 17, R_FILE_STATUS = 18, R_FILE_EXISTS = 19, R_FILE_DELETE = 20,
            R_FILE_LIST = 21, R_FILE_DATA = 22, R_FILE_COUNT = 23, R_FILE_ID = 24, R_FILE_FS_INFO = 25, R_FILE_INFO = 26,
            R_FILE_DOWNLOAD = 27, R_MAC_ADDRESS = 28, R_PING_STATUS = 29, R_PING_RESULT = 30;

    private static final int TCP = 0, TCP_S = 1, UDP = 2, UDP_POOL = 3;
    private static final int PING_IDLE = 0, PING_RUNNING = 1, PING_DONE = 2, PING_FAILED = 4;

    //The network the game is shown. None of it comes from the real machine.
    private static final String FIRMWARE = "1.1.0", SSID = "NES Emulator", IP = "192.168.1.100";
    private static final byte[] IP_BYTES = {(byte) 192, (byte) 168, 1, 100};
    private static final byte[] MAC_BYTES = {0x02, 0x4E, 0x45, 0x53, 0x00, 0x01};

    private static final int RX_LIMIT = 256, DEFERRED_LIMIT = 64, POOL_LIMIT = 16;
    private static final int CONNECT_TIMEOUT_MS = 5000, PING_TIMEOUT_MS = 1000;
    private static final long DOWNLOAD_LIMIT = 64L * 1024 * 1024;
    private static final String[] AUTO_DIRS = {"save", "roms", "user"};

    private static final Set<RainbowNet> live = Collections.newSetFromMap(new WeakHashMap<>());

    private final String who;       //the game, as named in permission questions
    private final Path root;        //the chip's storage on this machine, or null when there is nowhere to keep it
    private final LinkedBlockingDeque<byte[]> rx = new LinkedBlockingDeque<>(RX_LIMIT);

    //Guards everything below. Slow commands do their waiting outside it and come back to store the result.
    private final Object lock = new Object();
    private final ArrayDeque<byte[]> deferred = new ArrayDeque<>();
    private boolean busy;
    private ExecutorService worker;
    private volatile boolean closed;
    private int generation;         //bumped whenever the chip restarts: results of older work are thrown away

    private int debugLevel, wifiConfig = 1, protocol = TCP;
    private String host, savedHost;
    private int port, savedPort;
    private Socket tcp;
    private DatagramSocket udp;
    private volatile InetSocketAddress udpServer;
    private final LinkedHashSet<InetSocketAddress> pool = new LinkedHashSet<>();
    private final Set<InetAddress> poolAddresses = ConcurrentHashMap.newKeySet();

    private volatile int pingState = PING_IDLE;
    private volatile int[] pingResult = new int[4];

    private Path workingFile;
    private byte[] workingId = new byte[0]; //how the working file was opened, as FILE_STATUS reports it
    private long cursor;

    RainbowNet(File romFile) {
        String name = romFile != null ? romFile.getName() : "The game";
        who = name;
        Path dir = null;
        if (romFile != null) {
            try {
                String folder = name.replaceFirst("\\.[^.]*$", "").replaceAll("[^A-Za-z0-9 ._()\\[\\]!-]", "_").trim();
                if (folder.isEmpty() || folder.startsWith(".")) folder = "_" + folder;
                dir = EmulatorSettings.configDir().resolve("Rainbow").resolve(folder);
            } catch (RuntimeException e) {
                dir = null;
            }
        }
        root = dir;
        loadConfig();
        host = savedHost;
        port = savedPort;
        synchronized (live) { live.add(this); }
    }

    //Every chip drops its connections at once (the user switched Wi-Fi off)
    static void closeAll() {
        List<RainbowNet> all;
        synchronized (live) { all = new ArrayList<>(live); }
        for (RainbowNet n : all) n.restart();
    }

    //---- the board's side --------------------------------------------------------------------------------
    //message: [length][command][data...], exactly length + 1 bytes
    void send(byte[] message) {
        if (closed || message.length < 2 || (message[0] & 0xFF) != message.length - 1) return;
        synchronized (lock) {
            if (busy) {
                if (deferred.size() < DEFERRED_LIMIT) deferred.add(message);
                return;
            }
            if (!isSlow(message[1] & 0xFF)) {
                fast(message);
                return;
            }
            busy = true;
            if (worker == null) {
                worker = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "Rainbow-ESP");
                    t.setDaemon(true);
                    return t;
                });
            }
            worker.execute(() -> work(message));
        }
    }

    boolean available() { return !rx.isEmpty(); }

    //The next message for the console, or null
    byte[] receive() { return rx.pollFirst(); }

    //Power-on: the chip restarts with the console
    void reset() { restart(); }

    //The cartridge was pulled out
    void close() {
        closed = true;
        restart();
        synchronized (lock) {
            if (worker != null) worker.shutdownNow();
            worker = null;
        }
        synchronized (live) { live.remove(this); }
    }

    private void restart() {
        synchronized (lock) {
            generation++;
            deferred.clear();
            disconnect();
            pool.clear();
            poolAddresses.clear();
            rx.clear();
            debugLevel = 0;
            wifiConfig = 1;
            protocol = TCP;
            host = savedHost;
            port = savedPort;
            pingState = PING_IDLE;
            workingFile = null;
            workingId = new byte[0];
            cursor = 0;
        }
    }

    private void work(byte[] first) {
        byte[] m = first;
        while (true) {
            try {
                if (isSlow(m[1] & 0xFF)) slow(m);
                else synchronized (lock) { fast(m); }
            } catch (RuntimeException e) {
                log("command " + (m[1] & 0xFF) + " failed: " + e);
            }
            synchronized (lock) {
                m = deferred.poll();
                if (m == null) { busy = false; return; }
            }
        }
    }

    private static boolean isSlow(int cmd) {
        return cmd == SERVER_CONNECT || cmd == SERVER_GET_PING || cmd == PING_START || cmd == SERVER_PING_START
                || cmd == FILE_DOWNLOAD || cmd == UDP_ADDR_POOL_ADD;
    }

    private static void log(String text) { System.out.println("[Rainbow Wi-Fi] " + text); }

    //---- replies -----------------------------------------------------------------------------------------
    private void reply(int cmd, int... data) {
        byte[] m = new byte[data.length + 2];
        m[0] = (byte) (data.length + 1);
        m[1] = (byte) cmd;
        for (int i = 0; i < data.length; i++) m[i + 2] = (byte) data[i];
        rx.offerLast(m); //a full buffer drops the message, as the real chip's does
    }

    private void reply(int cmd, byte[] data, int off, int len) {
        byte[] m = new byte[len + 2];
        m[0] = (byte) (len + 1);
        m[1] = (byte) cmd;
        System.arraycopy(data, off, m, 2, len);
        rx.offerLast(m);
    }

    private void replyString(int cmd, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        byte[] d = new byte[b.length + 1];
        d[0] = (byte) b.length;
        System.arraycopy(b, 0, d, 1, b.length);
        reply(cmd, d, 0, d.length);
    }

    //---- reading a message -------------------------------------------------------------------------------
    private static int u(byte[] m, int i) { return i >= 0 && i < m.length ? m[i] & 0xFF : -1; }

    //A length-prefixed string at m[at]; null if it runs off the end of the message
    private static String text(byte[] m, int at) {
        int len = u(m, at);
        if (len < 0 || at + 1 + len > m.length) return null;
        return new String(m, at + 1, len, StandardCharsets.US_ASCII);
    }

    //Host names end up in a question put to the user, so nothing but plain host name characters gets through
    private static boolean validHost(String h) { return h != null && h.matches("[A-Za-z0-9._-]{1,64}"); }

    private static InetAddress ipv4(String s) {
        if (s == null || !s.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return null;
        String[] parts = s.split("\\.");
        byte[] b = new byte[4];
        for (int i = 0; i < 4; i++) {
            int v = Integer.parseInt(parts[i]);
            if (v > 255) return null;
            b[i] = (byte) v;
        }
        try { return InetAddress.getByAddress(b); } catch (IOException e) { return null; }
    }

    //---- commands answered at once (lock held) -----------------------------------------------------------
    private void fast(byte[] m) {
        int cmd = m[1] & 0xFF;
        switch (cmd) {
            case ESP_GET_STATUS: reply(R_READY, 1); break; //SD card present
            case DEBUG_GET_LEVEL: reply(R_DEBUG_LEVEL, debugLevel); break;
            case DEBUG_SET_LEVEL: if (m.length > 2) debugLevel = m[2] & 7; break;
            case DEBUG_LOG:
                if ((debugLevel & 1) != 0) {
                    StringBuilder sb = new StringBuilder("game log:");
                    for (int i = 2; i < m.length; i++) sb.append(String.format(" %02X", m[i]));
                    log(sb.toString());
                }
                break;
            case BUFFER_CLEAR_RX_TX: rx.clear(); deferred.clear(); break;
            case BUFFER_DROP_FROM_ESP: {
                int type = u(m, 2), keep = Math.max(u(m, 3), 0);
                for (Iterator<byte[]> it = rx.descendingIterator(); it.hasNext(); ) {
                    byte[] q = it.next();
                    if ((q[1] & 0xFF) == type && keep-- <= 0) it.remove();
                }
                break;
            }
            case ESP_GET_FIRMWARE_VERSION: replyString(R_FIRMWARE_VERSION, FIRMWARE); break;
            case ESP_FACTORY_RESET: reply(R_FACTORY_RESET, 0); break;
            case ESP_RESTART: restart(); break;

            case WIFI_GET_STATUS:
                if ((wifiConfig & 1) != 0) reply(R_WIFI_STATUS, 2, 0, 3);
                else reply(R_WIFI_STATUS, 0, 0, 7);
                break;
            case WIFI_GET_SSID:
                if ((wifiConfig & 1) != 0) replyString(R_SSID, SSID); else reply(R_SSID);
                break;
            case WIFI_GET_IP_ADDRESS:
                if ((wifiConfig & 1) == 0) reply(R_IP_ADDRESS);
                else if (u(m, 2) == 1) reply(R_IP_ADDRESS, IP_BYTES, 0, 4);
                else replyString(R_IP_ADDRESS, IP);
                break;
            case WIFI_GET_MAC_ADDRESS:
                if (u(m, 2) == 1) reply(R_MAC_ADDRESS, MAC_BYTES, 0, 6);
                else {
                    StringBuilder sb = new StringBuilder();
                    for (byte b : MAC_BYTES) sb.append(sb.length() > 0 ? ":" : "").append(String.format("%02X", b));
                    replyString(R_MAC_ADDRESS, sb.toString());
                }
                break;
            case WIFI_GET_CONFIG: reply(R_WIFI_CONFIG, wifiConfig); break;
            case WIFI_SET_CONFIG: if (m.length > 2) wifiConfig = m[2] & 1; break; //no access point, no web server
            case WIFI_CONNECT: break;
            case AP_GET_SSID: reply(R_SSID); break;
            case AP_GET_IP_ADDRESS: reply(R_IP_ADDRESS); break;

            case RND_GET_BYTE: reply(R_RND_BYTE, ThreadLocalRandom.current().nextInt(256)); break;
            case RND_GET_BYTE_RANGE: {
                int a = u(m, 2), b = u(m, 3);
                reply(R_RND_BYTE, a < 0 || b < 0 ? 0 : random(a, b));
                break;
            }
            case RND_GET_WORD: {
                int v = ThreadLocalRandom.current().nextInt(65536);
                reply(R_RND_WORD, v >> 8, v & 0xFF);
                break;
            }
            case RND_GET_WORD_RANGE: {
                int v = m.length < 6 ? 0 : random((u(m, 2) << 8) | u(m, 3), (u(m, 4) << 8) | u(m, 5));
                reply(R_RND_WORD, v >> 8, v & 0xFF);
                break;
            }

            case SERVER_GET_STATUS: reply(R_SERVER_STATUS, tcp != null || udp != null ? 1 : 0); break;
            case SERVER_SET_PROTOCOL: {
                int p = u(m, 2);
                if (p >= TCP && p <= UDP_POOL && p != protocol) { disconnect(); protocol = p; }
                break;
            }
            case SERVER_GET_SETTINGS: replySettings(host, port); break;
            case SERVER_GET_SAVED_SETTINGS: replySettings(savedHost, savedPort); break;
            case SERVER_SET_SETTINGS:
            case SERVER_SET_SAVED_SETTINGS: {
                String h = null;
                int p = 0;
                if (m.length > 2) {
                    h = text(m, 4);
                    p = (u(m, 2) << 8) | u(m, 3);
                    if (!validHost(h) || p <= 0) break; //malformed: ignored
                }
                host = h;
                port = p;
                if (cmd == SERVER_SET_SAVED_SETTINGS) { savedHost = h; savedPort = p; saveConfig(); }
                break;
            }
            case SERVER_RESTORE_SAVED_SETTINGS: host = savedHost; port = savedPort; break;
            case SERVER_DISCONNECT: disconnect(); break;
            case SERVER_SEND_MESSAGE: sendToServer(m); break;

            case UDP_ADDR_POOL_CLEAR: pool.clear(); poolAddresses.clear(); break;
            case UDP_ADDR_POOL_REMOVE: {
                InetAddress a = ipv4(text(m, 4));
                if (a == null) break;
                pool.remove(new InetSocketAddress(a, (u(m, 2) << 8) | u(m, 3)));
                poolAddresses.clear();
                for (InetSocketAddress s : pool) poolAddresses.add(s.getAddress());
                break;
            }
            case UDP_ADDR_POOL_SEND_MESSAGE:
                if (protocol == UDP_POOL && udp != null) {
                    for (InetSocketAddress to : pool) {
                        try { udp.send(new DatagramPacket(m, 2, m.length - 2, to)); }
                        catch (IOException e) { log("could not send to " + to + ": " + e.getMessage()); }
                    }
                }
                break;

            //One made-up network, already joined; it can't be changed from inside the game
            case NETWORK_SCAN: if (u(m, 2) != 1) reply(R_NETWORK_SCAN_RESULT, 1); break;
            case NETWORK_GET_SCAN_RESULT: reply(R_NETWORK_SCAN_RESULT, 1); break;
            case NETWORK_GET_SCANNED_DETAILS:
                if (u(m, 2) == 0) {
                    byte[] ssid = SSID.getBytes(StandardCharsets.US_ASCII);
                    byte[] d = new byte[8 + ssid.length];
                    d[0] = 4;       //WPA2
                    d[1] = 50;      //-50 dBm
                    d[5] = 6;       //channel
                    d[7] = (byte) ssid.length;
                    System.arraycopy(ssid, 0, d, 8, ssid.length);
                    reply(R_NETWORK_SCANNED_DETAILS, d, 0, d.length);
                } else reply(R_NETWORK_SCANNED_DETAILS);
                break;
            case NETWORK_GET_REGISTERED: reply(R_NETWORK_REGISTERED, 1, 0, 0); break;
            case NETWORK_GET_REGISTERED_DETAILS:
                if (u(m, 2) == 0) {
                    byte[] ssid = SSID.getBytes(StandardCharsets.US_ASCII);
                    byte[] d = new byte[3 + ssid.length]; //active, SSID, empty password
                    d[0] = 1;
                    d[1] = (byte) ssid.length;
                    System.arraycopy(ssid, 0, d, 2, ssid.length);
                    reply(R_NETWORK_REGISTERED_DETAILS, d, 0, d.length);
                } else reply(R_NETWORK_REGISTERED_DETAILS);
                break;
            case NETWORK_REGISTER: case NETWORK_UNREGISTER: case NETWORK_SET_ACTIVE: break;

            case PING_GET_RESULT: {
                int state = pingState;
                int[] r = pingResult;
                if (state == PING_DONE) reply(R_PING_RESULT, state, r[0], r[1], r[2], r[3]);
                else reply(R_PING_RESULT, state);
                break;
            }

            default:
                if (cmd >= FILE_OPEN && cmd <= FILE_FORMAT) {
                    try { file(cmd, m); }
                    catch (IOException | RuntimeException e) { log("file command " + cmd + " failed: " + e); }
                }
                break; //anything unknown is ignored, as the chip does
        }
    }

    private static int random(int a, int b) {
        int lo = Math.min(a, b), hi = Math.max(a, b);
        return lo + ThreadLocalRandom.current().nextInt(hi - lo + 1);
    }

    private void replySettings(String h, int p) {
        if (h == null || p == 0) { reply(R_SERVER_SETTINGS); return; }
        byte[] name = h.getBytes(StandardCharsets.US_ASCII);
        byte[] d = new byte[3 + name.length];
        d[0] = (byte) (p >> 8);
        d[1] = (byte) p;
        d[2] = (byte) name.length;
        System.arraycopy(name, 0, d, 3, name.length);
        reply(R_SERVER_SETTINGS, d, 0, d.length);
    }

    //---- the server connection ---------------------------------------------------------------------------
    private void disconnect() {
        if (tcp != null) { try { tcp.close(); } catch (IOException ignored) { } tcp = null; }
        if (udp != null) { udp.close(); udp = null; }
        udpServer = null;
    }

    private void sendToServer(byte[] m) {
        if (m.length <= 2) return;
        try {
            if (tcp != null) {
                OutputStream out = tcp.getOutputStream();
                out.write(m, 2, m.length - 2);
                out.flush();
            } else if (udp != null && protocol == UDP && udpServer != null) {
                udp.send(new DatagramPacket(m, 2, m.length - 2, udpServer));
            }
        } catch (IOException e) {
            log("send failed: " + e.getMessage());
            if (tcp != null) disconnect();
        }
    }

    private static String protocolName(int p) {
        return p == TCP ? "TCP" : p == TCP_S ? "TCP, encrypted" : "UDP";
    }

    //---- commands that take time (lock not held) ---------------------------------------------------------
    private void slow(byte[] m) {
        int cmd = m[1] & 0xFF;
        switch (cmd) {
            case SERVER_CONNECT: connect(); break;
            case UDP_ADDR_POOL_ADD: poolAdd(m); break;
            case PING_START: {
                String h = text(m, 2);
                if (h == null) { reply(R_PING_STATUS, 4); break; }
                startPing(h, u(m, 3 + h.length()));
                break;
            }
            case SERVER_PING_START: {
                String h;
                synchronized (lock) { h = host; }
                startPing(h, u(m, 2));
                break;
            }
            case SERVER_GET_PING: {
                String h;
                int gen;
                synchronized (lock) { h = host; gen = generation; }
                InetAddress a = resolveForPing(h);
                if (a == null) { reply(R_SERVER_PING); break; }
                int[] r = ping(a, u(m, 2), gen);
                if (r != null) reply(R_SERVER_PING, r[0], r[1], r[2], r[3]);
                break;
            }
            case FILE_DOWNLOAD: download(m); break;
            default: break;
        }
    }

    private void connect() {
        int gen, proto, p;
        String h;
        synchronized (lock) {
            disconnect();
            gen = generation;
            proto = protocol;
            h = host;
            p = port;
        }
        try {
            if (proto == UDP_POOL) {
                //Only opens the socket: nothing is sent or accepted except to and from addresses in the pool,
                //and each of those is asked about when it is added
                DatagramSocket d = new DatagramSocket();
                if (!install(gen, null, d, null)) d.close();
                return;
            }
            if (h == null || p == 0) { log("the game asked to connect, but no server is set"); return; }
            String where = h + ", port " + p + " (" + protocolName(proto) + ")";
            if (!NetAccess.request(who, "Connect to the server " + where, (proto >= UDP ? "udp:" : "tcp:") + h + ":" + p)) {
                log("connection to " + where + " not allowed");
                return;
            }
            if (proto == UDP) {
                InetSocketAddress server = new InetSocketAddress(InetAddress.getByName(h), p);
                DatagramSocket d = new DatagramSocket();
                if (!install(gen, null, d, server)) d.close();
                else log("exchanging UDP messages with " + where);
                return;
            }
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(h, p), CONNECT_TIMEOUT_MS);
                if (proto == TCP_S) {
                    SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(s, h, p, true);
                    SSLParameters params = ssl.getSSLParameters();
                    params.setEndpointIdentificationAlgorithm("HTTPS"); //the certificate must belong to this host
                    ssl.setSSLParameters(params);
                    ssl.setSoTimeout(CONNECT_TIMEOUT_MS);
                    ssl.startHandshake();
                    ssl.setSoTimeout(0);
                    s = ssl;
                }
                s.setTcpNoDelay(true);
            } catch (IOException e) {
                try { s.close(); } catch (IOException ignored) { }
                throw e;
            }
            if (!install(gen, s, null, null)) s.close();
            else log("connected to " + where);
        } catch (IOException e) {
            log("could not connect: " + e);
        }
    }

    //Makes a finished connection the chip's current one and starts listening on it; false if the chip was
    //restarted or switched off while the connection was being made
    private boolean install(int gen, Socket s, DatagramSocket d, InetSocketAddress server) {
        synchronized (lock) {
            if (gen != generation || closed || NetAccess.mode() == NetAccess.Mode.DISABLED) return false;
            tcp = s;
            udp = d;
            udpServer = server;
        }
        Thread t = new Thread(s != null ? () -> readTcp(s) : () -> readUdp(d), "Rainbow-ESP-receive");
        t.setDaemon(true);
        t.start();
        return true;
    }

    //TCP is a stream, so the server frames what it sends: [length 1-254][that many bytes]
    private void readTcp(Socket s) {
        try {
            InputStream in = s.getInputStream();
            while (true) {
                int len = in.read();
                if (len < 0) break;
                if (len == 0) continue;
                byte[] data = in.readNBytes(len);
                if (data.length < len) break;
                if (len <= 254) reply(R_MESSAGE_FROM_SERVER, data, 0, len);
            }
        } catch (IOException ignored) {
            //closed from this side, or the connection broke
        }
        boolean lost;
        synchronized (lock) {
            lost = tcp == s;
            if (lost) tcp = null;
        }
        try { s.close(); } catch (IOException ignored) { }
        if (lost) log("the server connection was closed");
    }

    private void readUdp(DatagramSocket d) {
        byte[] buf = new byte[2048];
        DatagramPacket packet = new DatagramPacket(buf, buf.length);
        try {
            while (true) {
                packet.setLength(buf.length);
                d.receive(packet);
                //Only the destinations the user agreed to may talk to the game
                InetSocketAddress server = udpServer;
                InetAddress from = packet.getAddress();
                boolean known = server != null ? server.getAddress().equals(from) : poolAddresses.contains(from);
                int len = packet.getLength();
                if (known && len >= 1 && len <= 254) reply(R_MESSAGE_FROM_SERVER, buf, 0, len);
            }
        } catch (IOException ignored) {
            //socket closed
        }
    }

    private void poolAdd(byte[] m) {
        InetAddress a = ipv4(text(m, 4));
        int p = (u(m, 2) << 8) | u(m, 3);
        if (a == null || p <= 0) return;
        InetSocketAddress peer = new InetSocketAddress(a, p);
        int gen;
        synchronized (lock) {
            if (pool.contains(peer) || pool.size() >= POOL_LIMIT) return;
            gen = generation;
        }
        String where = a.getHostAddress() + ", port " + p + " (UDP)";
        if (!NetAccess.request(who, "Exchange messages directly with the address " + where, "udp:" + a.getHostAddress() + ":" + p)) {
            log("messages to " + where + " not allowed");
            return;
        }
        synchronized (lock) {
            if (gen != generation || pool.size() >= POOL_LIMIT) return;
            pool.add(peer);
            poolAddresses.add(a);
        }
    }

    //---- ping --------------------------------------------------------------------------------------------
    private InetAddress resolveForPing(String h) {
        if (!validHost(h)) return null;
        if (!NetAccess.request(who, "Ping " + h + " to measure the connection delay", "ping:" + h)) return null;
        try { return InetAddress.getByName(h); } catch (IOException e) { return null; }
    }

    private void startPing(String h, int count) {
        if (pingState == PING_RUNNING) { reply(R_PING_STATUS, 1); return; }
        int gen;
        synchronized (lock) { gen = generation; }
        InetAddress a = resolveForPing(h);
        if (a == null) { reply(R_PING_STATUS, 2); return; }
        pingState = PING_RUNNING;
        Thread t = new Thread(() -> {
            int[] r = ping(a, count, gen);
            synchronized (lock) {
                if (gen != generation) return;
                if (r != null) pingResult = r;
                pingState = r != null ? PING_DONE : PING_FAILED;
            }
        }, "Rainbow-ESP-ping");
        t.setDaemon(true);
        t.start();
        reply(R_PING_STATUS, 0);
    }

    //{min, max, average, lost}, times in units of 4 ms; null if the chip restarted meanwhile
    private int[] ping(InetAddress a, int count, int gen) {
        if (count <= 0) count = 4;
        long min = Long.MAX_VALUE, max = 0, sum = 0;
        int answered = 0, lost = 0;
        for (int i = 0; i < count; i++) {
            synchronized (lock) { if (gen != generation) return null; }
            long start = System.nanoTime();
            boolean ok;
            try { ok = a.isReachable(PING_TIMEOUT_MS); } catch (IOException e) { ok = false; }
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (!ok) { lost++; continue; }
            answered++;
            min = Math.min(min, ms);
            max = Math.max(max, ms);
            sum += ms;
        }
        if (answered == 0) return new int[]{0, 0, 0, lost};
        return new int[]{(int) Math.min(min / 4, 255), (int) Math.min(max / 4, 255), (int) Math.min(sum / answered / 4, 255), lost};
    }

    //---- the chip's file storage -------------------------------------------------------------------------
    private void loadConfig() {
        if (root == null) return;
        Path f = root.resolve("config.properties");
        if (!Files.isRegularFile(f)) return;
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(f)) {
            p.load(in);
            String h = p.getProperty("server.host");
            int n = Integer.parseInt(p.getProperty("server.port", "0").trim());
            if (validHost(h) && n > 0 && n < 65536) { savedHost = h; savedPort = n; }
        } catch (IOException | RuntimeException e) {
            log("could not read " + f + ": " + e.getMessage());
        }
    }

    private void saveConfig() {
        if (root == null) return;
        Properties p = new Properties();
        if (savedHost != null) {
            p.setProperty("server.host", savedHost);
            p.setProperty("server.port", String.valueOf(savedPort));
        }
        try {
            Files.createDirectories(root);
            try (OutputStream out = Files.newOutputStream(root.resolve("config.properties"))) {
                p.store(out, "Rainbow Net configuration (the game server this cartridge remembers)");
            }
        } catch (IOException e) {
            log("could not save the server settings: " + e.getMessage());
        }
    }

    private Path drive(int config) { return root == null ? null : root.resolve((config & 2) != 0 ? "sd" : "flash"); }

    private static boolean validName(String n) {
        return n.matches("[A-Za-z0-9_.-]{1,19}") && !n.equals(".") && !n.equals("..") && !n.endsWith(".")
                && !n.matches("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\\..*)?"); //device names on Windows
    }

    //An absolute path as the game writes it ("/dir/file.ext") inside a drive; null if it breaks the rules
    private Path manual(int config, String s) {
        Path p = drive(config);
        if (p == null || s == null || s.length() > 120 || !s.startsWith("/")) return null;
        if (s.equals("/")) return p;
        if (s.endsWith("/")) return null;
        for (String part : s.substring(1).split("/", -1)) {
            if (!validName(part)) return null;
            p = p.resolve(part);
        }
        return p;
    }

    private Path auto(int config, int dir, int index) {
        Path p = drive(config);
        if (p == null || dir < 0 || dir >= AUTO_DIRS.length || index < 0 || index > 63) return null;
        return p.resolve(AUTO_DIRS[dir]).resolve("file" + index + ".bin");
    }

    //The file a command names, starting at its config byte m[at]: path index + file index, or a path string
    private Path target(byte[] m, int at) {
        int config = u(m, at);
        if (config < 0) return null;
        if ((config & 1) == 0) return m.length < at + 3 ? null : auto(config, u(m, at + 1), u(m, at + 2));
        return manual(config, text(m, at + 1));
    }

    private void file(int cmd, byte[] m) throws IOException {
        switch (cmd) {
            case FILE_OPEN: {
                Path p = target(m, 2);
                if (p == null || Files.isDirectory(p)) break;
                Files.createDirectories(p.getParent());
                if (!Files.exists(p)) Files.createFile(p);
                workingFile = p;
                workingId = java.util.Arrays.copyOfRange(m, 2, m.length);
                cursor = 0;
                break;
            }
            case FILE_CLOSE: workingFile = null; break;
            case FILE_STATUS:
                if (workingFile == null) reply(R_FILE_STATUS, 0);
                else {
                    byte[] d = new byte[workingId.length + 1];
                    d[0] = 1;
                    System.arraycopy(workingId, 0, d, 1, workingId.length);
                    reply(R_FILE_STATUS, d, 0, d.length);
                }
                break;
            case FILE_EXISTS: {
                Path p = target(m, 2);
                reply(R_FILE_EXISTS, p != null && Files.isRegularFile(p) ? 1 : 0);
                break;
            }
            case FILE_DELETE: {
                if (m.length < 4) { reply(R_FILE_DELETE, 4); break; }
                Path p = target(m, 2);
                if (p == null) { reply(R_FILE_DELETE, 3); break; }
                if (!Files.isRegularFile(p)) { reply(R_FILE_DELETE, 2); break; }
                if (p.equals(workingFile)) workingFile = null;
                int result = 0;
                try { Files.delete(p); } catch (IOException e) { result = 1; }
                reply(R_FILE_DELETE, result);
                break;
            }
            case FILE_SET_CUR: {
                long pos = 0;
                for (int i = 2; i < m.length && i < 6; i++) pos |= (long) (m[i] & 0xFF) << (8 * (i - 2));
                cursor = pos & 0x7FFFFFFFL;
                break;
            }
            case FILE_READ: {
                int want = Math.min(Math.max(u(m, 2), 0), 253), got = 0;
                byte[] d = new byte[want + 1];
                if (workingFile != null && want > 0 && Files.isRegularFile(workingFile)) {
                    try (RandomAccessFile f = new RandomAccessFile(workingFile.toFile(), "r")) {
                        if (cursor < f.length()) {
                            f.seek(cursor);
                            got = Math.max(f.read(d, 1, want), 0);
                        }
                    }
                }
                cursor += got;
                d[0] = (byte) got;
                reply(R_FILE_DATA, d, 0, got + 1);
                break;
            }
            case FILE_WRITE:
            case FILE_APPEND: {
                if (workingFile == null || m.length <= 2) break;
                try (RandomAccessFile f = new RandomAccessFile(workingFile.toFile(), "rw")) {
                    long at = cmd == FILE_APPEND ? f.length() : cursor;
                    if (at > f.length()) { //a cursor past the end: the gap is zeros
                        long gap = at - f.length();
                        f.seek(f.length());
                        byte[] zeros = new byte[(int) Math.min(gap, 65536)];
                        while (gap > 0) { int n = (int) Math.min(gap, zeros.length); f.write(zeros, 0, n); gap -= n; }
                    }
                    f.seek(at);
                    f.write(m, 2, m.length - 2);
                }
                if (cmd == FILE_WRITE) cursor += m.length - 2;
                break;
            }
            case FILE_COUNT: {
                int config = u(m, 2), n = 0;
                if (config >= 0 && (config & 1) == 0) {
                    for (int i = 0; i < 64; i++) { Path p = auto(config, u(m, 3), i); if (p != null && Files.isRegularFile(p)) n++; }
                } else if (config >= 0) {
                    for (String[] item : list(manual(config, text(m, 3)))) if (item[1] == null) n++;
                }
                reply(R_FILE_COUNT, Math.min(n, 255));
                break;
            }
            case FILE_GET_LIST: fileList(m); break;
            case FILE_GET_FREE_ID: {
                int config = u(m, 2) == 1 ? 2 : 0, id = -1;
                for (int i = 0; i < 64 && id < 0; i++) {
                    Path p = auto(config, u(m, 3), i);
                    if (p == null) break;
                    if (!Files.exists(p)) id = i;
                }
                if (id >= 0) reply(R_FILE_ID, id); else reply(R_FILE_ID);
                break;
            }
            case FILE_GET_FS_INFO: {
                Path d = m.length > 2 ? drive(u(m, 2)) : null;
                if (d == null) { reply(R_FILE_FS_INFO); break; }
                long total = (u(m, 2) & 2) != 0 ? 4L << 30 : 4L << 20; //a 4 GB card, 4 MB of flash
                long used = Math.min(sizeOf(d), total), free = total - used;
                byte[] out = new byte[26];
                put64(out, 0, total);
                put64(out, 8, free);
                out[16] = (byte) (free * 100 / total);
                put64(out, 17, used);
                out[25] = (byte) (100 - free * 100 / total);
                reply(R_FILE_FS_INFO, out, 0, out.length);
                break;
            }
            case FILE_GET_INFO: {
                Path p = target(m, 2);
                if (p == null || !Files.isRegularFile(p)) { reply(R_FILE_INFO); break; }
                java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                long size = 0;
                try (InputStream in = Files.newInputStream(p)) {
                    byte[] buf = new byte[65536];
                    for (int n; (n = in.read(buf)) > 0; size += n) crc.update(buf, 0, n);
                }
                long c = crc.getValue();
                reply(R_FILE_INFO, (int) (c >> 24), (int) (c >> 16), (int) (c >> 8), (int) c,
                        (int) (size >> 24), (int) (size >> 16), (int) (size >> 8), (int) size);
                break;
            }
            case FILE_FORMAT: {
                Path d = m.length > 2 ? drive(u(m, 2) == 1 ? 2 : 0) : null;
                if (d == null || !Files.isDirectory(d)) break;
                if (workingFile != null && workingFile.startsWith(d)) workingFile = null;
                try (Stream<Path> walk = Files.walk(d)) {
                    for (Path p : (Iterable<Path>) walk.sorted(java.util.Comparator.reverseOrder())::iterator) {
                        if (!p.equals(d)) Files.deleteIfExists(p);
                    }
                }
                break;
            }
            default: break;
        }
    }

    //The entries of a folder that follow the naming rules, sorted: {name, null} for a file, {name, ""} for a folder
    private static List<String[]> list(Path dir) throws IOException {
        List<String[]> items = new ArrayList<>();
        if (dir == null || !Files.isDirectory(dir)) return items;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : (Iterable<Path>) s.sorted()::iterator) {
                String n = p.getFileName().toString();
                if (validName(n)) items.add(new String[]{n, Files.isDirectory(p) ? "" : null});
            }
        }
        return items;
    }

    private void fileList(byte[] m) throws IOException {
        int config = u(m, 2);
        if (config < 0) { reply(R_FILE_LIST, 0); return; }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int count = 0;
        if ((config & 1) == 0) {
            int size = u(m, 4) > 0 ? Math.min(u(m, 4), 64) : 64, page = Math.max(u(m, 5), 0), seen = 0;
            for (int i = 0; i < 64 && count < size; i++) {
                Path p = auto(config, u(m, 3), i);
                if (p == null || !Files.isRegularFile(p)) continue;
                if (seen++ < page * size) continue;
                out.write(i);
                count++;
            }
        } else {
            int type = u(m, 3);
            String path = text(m, 4);
            int next = path == null ? m.length : 5 + path.length();
            int size = u(m, next) > 0 ? Math.min(u(m, next), 12) : 12, page = Math.max(u(m, next + 1), 0), seen = 0;
            for (String[] item : list(manual(config, path))) {
                boolean folder = item[1] != null;
                if (type == 0 && folder || type == 1 && !folder) continue;
                if (seen++ < page * size) continue;
                if (count >= size) break;
                byte[] name = item[0].getBytes(StandardCharsets.US_ASCII);
                out.write(name.length | (folder ? 0x80 : 0));
                out.write(name, 0, name.length);
                count++;
            }
        }
        byte[] items = out.toByteArray();
        byte[] d = new byte[items.length + 1];
        d[0] = (byte) count;
        System.arraycopy(items, 0, d, 1, items.length);
        reply(R_FILE_LIST, d, 0, d.length);
    }

    private static long sizeOf(Path dir) {
        if (!Files.isDirectory(dir)) return 0;
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    private static void put64(byte[] out, int at, long v) {
        for (int i = 0; i < 8; i++) out[at + i] = (byte) (v >> (56 - 8 * i));
    }

    //FILE_DOWNLOAD: [config][URL][destination]. Answers [result][HTTP status high][HTTP status low / error].
    private void download(byte[] m) {
        String url = text(m, 3);
        if (u(m, 2) < 0 || url == null) { reply(R_FILE_DOWNLOAD, 6, 0, 0); return; }
        int at = 4 + url.length(), config = u(m, 2);
        Path dest = (config & 1) == 0 ? (m.length < at + 2 ? null : auto(config, u(m, at), u(m, at + 1))) : manual(config, text(m, at));
        if (dest == null || Files.isDirectory(dest)) { reply(R_FILE_DOWNLOAD, 1, 0, 0); return; }
        URI uri;
        String scheme, h;
        try {
            uri = new URI(url);
            scheme = String.valueOf(uri.getScheme()).toLowerCase();
            h = uri.getHost();
        } catch (java.net.URISyntaxException e) {
            reply(R_FILE_DOWNLOAD, 3, 0, 0);
            return;
        }
        if (!scheme.equals("http") && !scheme.equals("https") || !validHost(h) || !url.matches("[\\x21-\\x7E]+")) {
            reply(R_FILE_DOWNLOAD, 3, 0, 0);
            return;
        }
        int p = uri.getPort() > 0 ? uri.getPort() : scheme.equals("https") ? 443 : 80;
        int gen;
        synchronized (lock) { gen = generation; }
        if (!NetAccess.request(who, "Download the file " + url, scheme + ":" + h + ":" + p)) {
            log("download of " + url + " not allowed");
            reply(R_FILE_DOWNLOAD, 8, 0, 0);
            return;
        }
        Path temp = dest.resolveSibling(dest.getFileName() + ".part");
        HttpURLConnection c = null;
        try {
            Files.createDirectories(dest.getParent());
            c = (HttpURLConnection) uri.toURL().openConnection();
            c.setInstanceFollowRedirects(false); //a redirect could lead somewhere the user wasn't asked about
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(15000);
            c.setRequestProperty("User-Agent", "Rainbow");
            int status = c.getResponseCode();
            InputStream body = status >= 400 ? c.getErrorStream() : c.getInputStream();
            long total = 0;
            try (OutputStream out = Files.newOutputStream(temp)) {
                if (body != null) {
                    try (InputStream in = body) {
                        byte[] buf = new byte[65536];
                        for (int n; (n = in.read(buf)) > 0; ) {
                            total += n;
                            if (total > DOWNLOAD_LIMIT) throw new IOException("the file is larger than " + (DOWNLOAD_LIMIT >> 20) + " MB");
                            out.write(buf, 0, n);
                        }
                    }
                }
            }
            synchronized (lock) {
                if (gen != generation) { Files.deleteIfExists(temp); return; }
                if (dest.equals(workingFile)) cursor = 0;
                Files.move(temp, dest, StandardCopyOption.REPLACE_EXISTING);
            }
            boolean ok = status == 200 || status == 203 || status == 204;
            log("downloaded " + url + " (HTTP " + status + ", " + total + " bytes)");
            reply(R_FILE_DOWNLOAD, ok ? 0 : 5, (status >> 8) & 0xFF, status & 0xFF);
        } catch (IOException | RuntimeException e) {
            log("download of " + url + " failed: " + e);
            try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
            boolean timeout = e instanceof java.net.SocketTimeoutException;
            reply(R_FILE_DOWNLOAD, 4, 0xFF, timeout ? 0xF5 : 0xFF); //READ_TIMEOUT (-11) or CONNECTION_FAILED (-1)
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
