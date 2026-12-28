package dev.questrewind.core;

import com.sun.net.httpserver.*;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;

final class Fakes {
    static final String PKG = "com.example.game";
    static final String TOKEN = "OCAtesttokentesttokentest123";

    /** A real binary AndroidManifest.xml with just the manifest element, in an otherwise random-filled zip. */
    static byte[] apk(String pkg, long code, String version, String split, int padding) throws IOException {
        List<String> s = new ArrayList<>(List.of("versionCode", "versionName", "package", "manifest", pkg, version));
        if (split != null) s.addAll(List.of("split", split));
        ByteArrayOutputStream chars = new ByteArrayOutputStream();
        ByteBuffer off = le(s.size() * 4);
        for (String x : s) {
            off.putInt(chars.size());
            byte[] b = x.getBytes(StandardCharsets.UTF_16LE);
            chars.write(le(2).putShort((short) x.length()).array());
            chars.write(b);
            chars.write(new byte[2]);
        }
        while (chars.size() % 4 != 0) chars.write(0);
        int poolSize = 28 + off.capacity() + chars.size(), attrs = split == null ? 3 : 4, elem = 36 + 20 * attrs;
        ByteBuffer b = le(8 + poolSize + 16 + elem);
        b.putShort((short) 3).putShort((short) 8).putInt(b.capacity());
        b.putShort((short) 1).putShort((short) 28).putInt(poolSize).putInt(s.size()).putInt(0).putInt(0).putInt(28 + off.capacity()).putInt(0).put(off.array()).put(chars.toByteArray());
        b.putShort((short) 0x180).putShort((short) 8).putInt(16).putInt(0x0101021b).putInt(0x0101021c);
        b.putShort((short) 0x102).putShort((short) 16).putInt(elem).putInt(1).putInt(-1).putInt(-1).putInt(3).putShort((short) 20).putShort((short) 20).putShort((short) attrs).putShort((short) 0).putInt(0);
        attr(b, 0, -1, 0x10, (int) code);
        attr(b, 1, 5, 3, 5);
        attr(b, 2, 4, 3, 4);
        if (split != null) attr(b, 6, 7, 3, 7);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            z.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            z.write(b.array());
            byte[] pad = new byte[padding];
            new Random(code).nextBytes(pad);
            z.putNextEntry(new ZipEntry("assets/data"));
            z.write(pad);
        }
        return out.toByteArray();
    }

    private static ByteBuffer le(int n) { return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN); }

    private static void attr(ByteBuffer b, int name, int raw, int type, int val) {
        b.putInt(-1).putInt(name).putInt(raw).putShort((short) 8).put((byte) 0).put((byte) type).putInt(val);
    }

    /** Meta's GraphQL service, its download server and OculusDB in one. */
    static final class Services implements Closeable {
        final HttpServer http;
        final Map<String, byte[]> files = new ConcurrentHashMap<>();
        final Set<String> forbidden = ConcurrentHashMap.newKeySet();
        final List<String> oculusDbRequests = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger cdnHits = new AtomicInteger(), drops = new AtomicInteger();
        final Set<String> brokenDocs = ConcurrentHashMap.newKeySet();
        volatile boolean ranges = true, oculusDbUp = true;
        volatile long delay;
        /** code -> binary id, for builds in the LIVE channel. */
        final Map<Long, String> live = new ConcurrentSkipListMap<>(Comparator.reverseOrder());
        volatile String assets = "[]";

        Services() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.setExecutor(Executors.newCachedThreadPool(Downloader.daemon("fake")));
            http.createContext("/graphql", this::graphql);
            http.createContext("/cdn", this::cdn);
            http.createContext("/odb", this::odb);
            http.start();
        }

        String base() { return "http://127.0.0.1:" + http.getAddress().getPort(); }

        Settings settings(File home) throws IOException {
            Settings s = new Settings(home);
            s.graphUrl = base() + "/graphql";
            s.cdnUrl = base() + "/cdn";
            s.set("oculusDb", base() + "/odb");
            return s;
        }

        static Map<String, String> form(String q) {
            Map<String, String> m = new HashMap<>();
            for (String kv : q.split("&")) m.put(kv.split("=", 2)[0], URLDecoder.decode(kv.split("=", 2)[1], StandardCharsets.UTF_8));
            return m;
        }

        static void send(HttpExchange x, int status, String body) throws IOException {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(status, b.length);
            x.getResponseBody().write(b);
            x.close();
        }

        private String builds() {
            StringJoiner j = new StringJoiner(",");
            live.forEach((c, id) -> j.add("{\"node\":{\"id\":\"" + id + "\",\"version\":\"1." + c + "\",\"version_code\":" + c + ",\"change_log\":\"Notes " + c + "\",\"obb_binary\":{\"id\":\"99\",\"file_name\":\"x.obb\"}}}"));
            return j.toString();
        }

        private void graphql(HttpExchange x) throws IOException {
            Map<String, String> f = form(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String token = f.get("access_token"), doc = f.getOrDefault("doc_id", "raw");
            boolean user = TOKEN.equals(token);
            if (!user && !token.startsWith("OC|")) { send(x, 400, "{\"error\":{\"message\":\"Error validating access token\",\"code\":190}}"); return; }
            if (brokenDocs.contains(doc)) { send(x, 200, "{\"data\":{\"node\":null},\"errors\":[{\"message\":\"Too many items\"}]}"); return; }
            switch (doc) {
                case "4149322231793299" -> send(x, 200, "{\"data\":{\"viewer\":{\"user\":" + (user ? "{\"id\":\"1\",\"alias\":\"tester\"}" : "null") + "}}}");
                case "4850747515044496" -> send(x, 200, "{\"data\":{\"viewer\":{\"user\":{\"active_entitlements\":{\"edges\":[{\"node\":{\"id\":\"7\",\"item\":{\"__typename\":\"Application\",\"id\":\"1234567890\",\"display_name\":\"Example Game\",\"platform\":\"ANDROID_6DOF\",\"latest_supported_binary\":{\"id\":\"500\",\"package_name\":\"" + PKG + "\"}}}}]}}}}}");
                case "2885322071572384" -> send(x, 200, "{\"data\":{\"node\":{\"primary_binaries\":{\"nodes\":[{\"id\":\"300\",\"version\":\"1.3\",\"version_code\":3,\"created_date\":1600000000}]}}}}");
                case "3828663700542720" -> send(x, 200, "{\"data\":{\"node\":{\"id\":\"1234567890\",\"release_channels\":{\"nodes\":[{\"id\":\"10\",\"channel_name\":\"LIVE\"}]}}}}");
                case "3973666182694273" -> send(x, 200, "{\"data\":{\"node\":{\"id\":\"10\",\"binaries\":{\"edges\":[" + builds() + "]}}}}");
                case "4734929166632773" -> send(x, 200, "{\"data\":{\"node\":{\"id\":\"" + Json.str(Json.parse(f.get("variables")), "binaryID") + "\",\"asset_files\":{\"nodes\":" + assets + "}}}}");
                case "3928907833885295" -> { if (user) send(x, 200, "{\"data\":{\"viewer\":{\"nodes\":[{\"__typename\":\"Application\",\"id\":\"5555555555\",\"display_name\":\"Example Two\"}]}}}"); else send(x, 400, "{\"error\":{\"message\":\"Unauthorized logged out query.\"}}"); }
                default -> send(x, 200, "{\"data\":{}}");
            }
        }

        private void cdn(HttpExchange x) throws IOException {
            cdnHits.incrementAndGet();
            Map<String, String> q = form(x.getRequestURI().getRawQuery());
            byte[] b = files.get(q.get("id"));
            if (!TOKEN.equals(q.get("access_token")) || forbidden.contains(q.get("id"))) { send(x, 403, "{}"); return; }
            if (b == null) { send(x, 404, "{}"); return; }
            String range = x.getRequestHeaders().getFirst("Range");
            int from = 0, to = b.length;
            x.getResponseHeaders().set("Content-Type", "application/octet-stream");
            boolean part = ranges && range != null;
            if (part) {
                String[] r = range.substring(6).split("-");
                from = Integer.parseInt(r[0]);
                to = Integer.parseInt(r[1]) + 1;
                x.getResponseHeaders().set("Content-Range", "bytes " + from + "-" + (to - 1) + "/" + b.length);
            }
            x.sendResponseHeaders(part ? 206 : 200, to - from);
            if (to - from > 1) try { Thread.sleep(delay); } catch (InterruptedException ignored) { }
            // A dropped connection: promise the whole part, send half of it, hang up.
            if (to - from > 1 && drops.getAndDecrement() > 0) { x.getResponseBody().write(b, from, (to - from) / 2); x.getResponseBody().flush(); try { x.close(); } catch (Exception ignored) { } return; }
            x.getResponseBody().write(b, from, to - from);
            x.close();
        }

        private void odb(HttpExchange x) throws IOException {
            oculusDbRequests.add(x.getRequestURI() + " " + x.getRequestHeaders().entrySet());
            if (!oculusDbUp) { send(x, 502, "bad gateway"); return; }
            String p = x.getRequestURI().getPath();
            String app = "{\"id\":\"1234567890\",\"display_name\":\"Example Game\",\"packageName\":\"" + PKG + "\",\"imageLink\":\"/x.png\"}";
            if (p.contains("/packagename/")) send(x, p.endsWith(PKG) ? 200 : 404, p.endsWith(PKG) ? app : "{}");
            else if (p.contains("/connected/")) send(x, 200, "{\"applications\":[" + app + "],\"versions\":[{\"id\":\"100\",\"version\":\"1.1\",\"versionCode\":1,\"parentApplication\":{\"id\":\"1234567890\"},\"changeLog\":\"First\",\"obbList\":[{\"id\":\"101\",\"file_name\":\"main.1.obb\",\"size\":\"10\",\"is_required\":true}]}]}");
            else send(x, 200, "[" + app + "]");
        }

        @Override public void close() { http.stop(0); }
    }

    /** A headset that follows Android's rules: no install over a newer version, and uninstalling erases OBB and data. */
    static final class Headset implements DeviceBackend {
        long code = -1;
        final Map<String, byte[]> apks = new TreeMap<>(), obb = new TreeMap<>(), data = new TreeMap<>();
        boolean failPull, connected = true, otherSignature;
        final Set<Long> refuse = new HashSet<>();
        final List<String> calls = new ArrayList<>();

        void has(long c, byte[] apk) { code = c; apks.clear(); apks.put("base.apk", apk); }
        public Map<String, Object> status() { return Json.map("kind", "fake", "connected", connected, "name", "Quest", "message", "No headset", "canData", true); }
        public List<Map<String, Object>> apps() { return code < 0 ? new ArrayList<>() : new ArrayList<>(List.of(Json.map("package", PKG, "name", "", "version", "1." + code, "versionCode", code))); }
        public long installed(String p) { return code; }
        public void pull(String p, File d, boolean withData, Log log) throws IOException {
            calls.add("pull");
            if (failPull) throw new IOException("cable came out");
            write(apks, new File(d, "app"));
            if (!obb.isEmpty()) write(obb, new File(d, "obb"));
            if (withData && !data.isEmpty()) write(data, new File(d, "data"));
        }
        private static void write(Map<String, byte[]> m, File d) throws IOException { d.mkdirs(); for (var e : m.entrySet()) Files.write(new File(d, e.getKey()).toPath(), e.getValue()); }
        private static void read(Map<String, byte[]> m, List<File> l) throws IOException { for (File f : l) m.put(f.getName(), Files.readAllBytes(f.toPath())); }
        public void install(String p, List<File> l, Log log) throws IOException {
            long c = ApkInfo.read(l.get(0)).versionCode;
            calls.add("install " + c);
            if (otherSignature && code >= 0) throw new InstallFailed("signatures", true);
            if (c < code) throw new InstallFailed("downgrade", false);
            if (refuse.contains(c)) throw new InstallFailed("no space", false);
            code = c;
            apks.clear();
            read(apks, l);
        }
        public void uninstall(String p, Log log) { calls.add("uninstall"); code = -1; apks.clear(); obb.clear(); data.clear(); }
        public void pushObb(String p, List<File> l, Log log) throws IOException { read(obb, l); }
        public void pushData(String p, File d, Log log) throws IOException { read(data, List.of(d.listFiles())); }
        public void launch(String p) { }
        public Object action(String n, Map<String, Object> a) { return null; }
    }
}
