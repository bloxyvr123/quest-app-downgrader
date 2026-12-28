package dev.questrewind.desktop;

import dev.questrewind.core.*;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Talks to the headset with Google's adb tool. */
public class AdbBackend implements DeviceBackend {
    private static final Pattern PACKAGE = Pattern.compile("^  Package \\[([^\\]]+)\\]");
    private final Settings settings;
    private final File home;
    private volatile String serial = "";
    private Map<String, Object> cached;
    private long cachedAt;

    public AdbBackend(Settings s, File home) { settings = s; this.home = home; }

    private record Result(int code, String out) { }

    String adb() {
        String exe = System.getProperty("os.name").startsWith("Windows") ? "adb.exe" : "adb";
        List<File> places = new ArrayList<>();
        if (!settings.adbPath().isEmpty()) places.add(new File(settings.adbPath()));
        places.add(new File(home, "platform-tools/" + exe));
        for (String v : new String[]{"ANDROID_HOME", "ANDROID_SDK_ROOT"}) if (System.getenv(v) != null) places.add(new File(System.getenv(v), "platform-tools/" + exe));
        String path = System.getenv("PATH");
        if (path != null) for (String d : path.split(File.pathSeparator)) places.add(new File(d, exe));
        String user = System.getProperty("user.home");
        places.add(new File(user, "Library/Android/sdk/platform-tools/" + exe));
        places.add(new File(user, "AppData/Local/Android/Sdk/platform-tools/" + exe));
        places.add(new File(user, "AppData/Roaming/SideQuest/platform-tools/" + exe));
        for (File f : places) if (f.isFile() && f.canExecute()) return f.getPath();
        return null;
    }

    private Result run(int seconds, List<String> args) throws IOException {
        String adb = adb();
        if (adb == null) throw new UserError("ADB is not installed. Open the Headset page to install it.");
        List<String> cmd = new ArrayList<>();
        cmd.add(adb);
        cmd.addAll(args);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getOutputStream().close();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> { try (InputStream in = p.getInputStream()) { in.transferTo(out); } catch (IOException ignored) { /* the process ended */ } });
        reader.setDaemon(true);
        reader.start();
        try {
            if (!p.waitFor(seconds, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IOException("ADB did not answer in time. Check the cable and the headset."); }
            // A freshly started adb server inherits our pipe and keeps it open, so do not wait for end of file forever.
            reader.join(2000);
        } catch (InterruptedException e) { p.destroyForcibly(); throw new InterruptedIOException(); }
        synchronized (out) { return new Result(p.exitValue(), out.toString(StandardCharsets.UTF_8).replace("\r", "").trim()); }
    }

    private Result device(int seconds, String... args) throws IOException {
        String s = serial();
        List<String> l = new ArrayList<>(List.of("-s", s));
        l.addAll(List.of(args));
        return run(seconds, l);
    }

    private String shell(String command) throws IOException {
        Result r = device(120, "shell", command);
        if (r.code != 0) throw new IOException(r.out.isEmpty() ? "The headset refused: " + command : lastLine(r.out));
        return r.out;
    }

    private static String lastLine(String s) { return s.substring(s.lastIndexOf('\n') + 1); }

    private String serial() throws IOException {
        Map<String, Object> st = status();
        if (!Json.bool(st, "connected")) throw new UserError(Json.str(st, "message"));
        return Json.str(st, "serial");
    }

    @Override public synchronized Map<String, Object> status() {
        // The page asks every second or so; starting adb that often would be wasteful.
        if (cached == null || System.currentTimeMillis() - cachedAt > 3000) { cached = look(); cachedAt = System.currentTimeMillis(); }
        return cached;
    }

    private synchronized void forget() { cached = null; }

    private Map<String, Object> look() {
        Map<String, Object> m = Json.map("kind", "adb", "connected", false, "canData", true, "canAdb", true, "adb", adb() != null, "name", "", "message", "", "devices", List.of());
        if (adb() == null) { m.put("message", "ADB is not installed yet."); return m; }
        try {
            Result r = run(20, List.of("devices", "-l"));
            List<Object> all = new ArrayList<>();
            Map<String, Object> pick = null;
            boolean waiting = false;
            for (String line : r.out.split("\n")) {
                String[] p = line.trim().split("\\s+");
                if (p.length < 2 || line.startsWith("List of") || line.startsWith("*")) continue;
                String model = p[0];
                for (String x : p) if (x.startsWith("model:")) model = x.substring(6).replace('_', ' ');
                Map<String, Object> d = Json.map("serial", p[0], "state", p[1], "name", model);
                all.add(d);
                if (p[1].equals("unauthorized")) waiting = true;
                if (p[1].equals("device") && (pick == null || p[0].equals(serial))) pick = d;
            }
            m.put("devices", all);
            if (pick != null) { m.put("connected", true); m.put("serial", pick.get("serial")); m.put("name", pick.get("name")); }
            else m.put("message", waiting ? "Put on the headset and accept \"Allow USB debugging\"." : "No headset found. Connect it with a USB cable and turn on developer mode.");
        } catch (IOException | RuntimeException e) { m.put("message", Util.message(e)); }
        return m;
    }

    @Override public List<Map<String, Object>> apps() throws IOException {
        Set<String> mine = new HashSet<>();
        for (String l : shell("pm list packages -3").split("\n")) if (l.startsWith("package:")) mine.add(l.substring(8).trim());
        return parseApps(shell("dumpsys package packages"), mine);
    }

    static List<Map<String, Object>> parseApps(String dump, Set<String> wanted) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        Map<String, Object> cur = null;
        for (String l : dump.split("\n")) {
            Matcher m = PACKAGE.matcher(l);
            if (m.find()) {
                String p = m.group(1);
                // The dump later repeats updated system apps under "Hidden system packages"; the first entry is the live one.
                cur = wanted.contains(p) && Util.isPackage(p) && !out.containsKey(p) ? Json.map("package", p, "name", "", "version", "", "versionCode", 0L) : null;
                if (cur != null) out.put(p, cur);
            } else if (cur != null) {
                String t = l.trim();
                if (t.startsWith("versionCode=")) cur.put("versionCode", Long.parseLong(t.substring(12).split("\\s")[0]));
                else if (t.startsWith("versionName=")) cur.put("version", t.substring(12));
            }
        }
        return new ArrayList<>(out.values());
    }

    @Override public long installed(String pkg) throws IOException {
        String out = shell("pm list packages --show-versioncode " + Util.requirePackage(pkg));
        // pm matches substrings, so look for the exact name.
        for (String l : out.split("\n")) if (l.startsWith("package:" + pkg + " versionCode:")) return Long.parseLong(l.substring(l.lastIndexOf(':') + 1).trim());
        return -1;
    }

    private boolean exists(String path) throws IOException { return device(30, "shell", "ls -d '" + path + "'").code == 0; }

    private void pull(String from, File to) throws IOException {
        to.getParentFile().mkdirs();
        Result r = device(7200, "pull", from, to.getPath());
        if (r.code != 0) throw new IOException("Could not copy " + from + ": " + lastLine(r.out));
    }

    private void push(File from, String to) throws IOException {
        Result r = device(7200, "push", from.getPath(), to);
        if (r.code != 0) throw new IOException("Could not copy " + from.getName() + ": " + lastLine(r.out));
    }

    @Override public void pull(String pkg, File dir, boolean data, Log log) throws IOException {
        List<String> paths = new ArrayList<>();
        for (String l : shell("pm path " + Util.requirePackage(pkg)).split("\n")) if (l.startsWith("package:")) paths.add(l.substring(8).trim());
        if (paths.isEmpty()) throw new UserError(pkg + " is not installed.");
        for (String p : paths) {
            String n = p.substring(p.lastIndexOf('/') + 1);
            pull(p, new File(dir, "app/" + (paths.size() == 1 ? "base.apk" : Util.safeName(n))));
        }
        for (String kind : data ? new String[]{"obb", "data"} : new String[]{"obb"}) {
            String remote = "/sdcard/Android/" + kind + "/" + pkg;
            if (!exists(remote)) continue;
            log.line(kind.equals("obb") ? "Copying game data (OBB)" : "Copying data files");
            // Pulling into an existing folder would nest it one level deeper.
            pull(remote, new File(dir, kind));
        }
    }

    @Override public void install(String pkg, List<File> apks, Log log) throws IOException {
        List<String> a = new ArrayList<>(List.of(apks.size() == 1 ? "install" : "install-multiple", "-r"));
        for (File f : apks) a.add(f.getPath());
        Result r = device(3600, a.toArray(new String[0]));
        if (r.code == 0 && !r.out.contains("Failure [")) return;
        Matcher m = Pattern.compile("INSTALL_[A-Z_]+").matcher(r.out);
        String code = m.find() ? m.group() : lastLine(r.out);
        String why = switch (code) {
            case "INSTALL_FAILED_INSUFFICIENT_STORAGE" -> "The headset does not have enough free space.";
            case "INSTALL_FAILED_VERSION_DOWNGRADE" -> "A newer version is still installed, possibly for another account on this headset.";
            case "INSTALL_FAILED_OLDER_SDK" -> "This version needs newer headset software.";
            case "INSTALL_FAILED_DEPRECATED_SDK_VERSION" -> "This version is too old for the headset's software.";
            default -> "The headset refused the install (" + code + ").";
        };
        throw new InstallFailed(why, code.equals("INSTALL_FAILED_UPDATE_INCOMPATIBLE"));
    }

    @Override public void uninstall(String pkg, Log log) throws IOException {
        Result r = device(300, "uninstall", Util.requirePackage(pkg));
        if (r.code != 0 || !r.out.contains("Success")) throw new IOException("Could not uninstall: " + lastLine(r.out));
    }

    @Override public void pushObb(String pkg, List<File> files, Log log) throws IOException {
        String dir = "/sdcard/Android/obb/" + Util.requirePackage(pkg);
        shell("mkdir -p '" + dir + "'");
        for (File f : files) push(f, dir + "/");
    }

    @Override public void pushData(String pkg, File data, Log log) throws IOException {
        String dir = "/sdcard/Android/data/" + Util.requirePackage(pkg);
        shell("mkdir -p '" + dir + "'");
        File[] l = data.listFiles();
        if (l != null) for (File f : l) push(f, dir + "/");
    }

    @Override public void launch(String pkg) throws IOException { shell("monkey -p " + Util.requirePackage(pkg) + " 1"); }

    private static String address(Map<String, Object> a) {
        String s = Json.str(a, "address").trim();
        if (!s.matches("[0-9A-Za-z.\\-]+(:\\d{1,5})?") || s.startsWith("-")) throw new UserError("Enter an address such as 192.168.1.20:5555.");
        return s.contains(":") ? s : s + ":5555";
    }

    @Override public Object action(String name, Map<String, Object> args) throws IOException {
        forget();
        switch (name) {
            case "select": serial = Json.str(args, "serial"); return null;
            case "install-adb": installAdb(); return null;
            case "connect": return connect(address(args));
            case "pair": {
                String code = Json.str(args, "code").trim();
                if (!code.matches("\\d{6}")) throw new UserError("The pairing code has six digits.");
                Result r = run(40, List.of("pair", address(args), code));
                if (!r.out.contains("Successfully paired")) throw new UserError("Pairing failed: " + lastLine(r.out));
                return Json.map("message", "Paired. Now connect with the address shown on the Wireless debugging page.");
            }
            case "wireless": {
                Matcher m = Pattern.compile("inet (\\d+\\.\\d+\\.\\d+\\.\\d+)").matcher(shell("ip -f inet addr show wlan0"));
                if (!m.find()) throw new UserError("The headset is not on Wi-Fi.");
                device(20, "tcpip", "5555");
                try { Thread.sleep(2500); } catch (InterruptedException e) { throw new InterruptedIOException(); }
                return connect(m.group(1) + ":5555");
            }
            default: throw new UserError("Unknown action.");
        }
    }

    private Object connect(String address) throws IOException {
        Result r = run(30, List.of("connect", address));
        // adb connect exits with 0 even when it fails.
        if (!r.out.contains("connected to")) throw new UserError("Could not connect: " + lastLine(r.out));
        serial = address;
        forget();
        return Json.map("message", "Connected to " + address + ". You can unplug the cable.");
    }

    /** Fetches Google's own platform-tools package. */
    private void installAdb() throws IOException {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String file = "platform-tools-latest-" + (os.contains("win") ? "windows" : os.contains("mac") ? "darwin" : "linux") + ".zip";
        String top = home.getCanonicalPath() + File.separator + "platform-tools" + File.separator;
        try (ZipInputStream z = new ZipInputStream(URI.create("https://dl.google.com/android/repository/" + file).toURL().openStream())) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                File f = new File(home, e.getName());
                if (e.isDirectory() || !f.getCanonicalPath().startsWith(top)) continue;
                f.getParentFile().mkdirs();
                try (OutputStream o = new FileOutputStream(f)) { z.transferTo(o); }
                if (f.getName().equals("adb")) f.setExecutable(true);
            }
        }
        forget();
        if (adb() == null) throw new IOException("ADB was downloaded but could not be found");
    }
}
