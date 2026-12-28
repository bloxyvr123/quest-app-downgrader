package dev.questrewind.core;

import java.io.*;
import java.net.HttpURLConnection;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Download queue. Files arrive in parallel chunks, and finished chunks survive pauses, dropped connections and restarts. */
public class Downloader {
    static int CHUNK = 8 << 20;
    static long RETRY_MS = 1500;
    private static final int TRIES = 5;

    private final Settings settings;
    private final MetaApi meta;
    private final Catalog catalog;
    private final BuildStore store;
    private final File dir;
    private final File index;
    private final Map<String, Task> tasks = new LinkedHashMap<>();
    private final ExecutorService runner = Executors.newSingleThreadExecutor(daemon("downloads"));

    static ThreadFactory daemon(final String name) {
        return new ThreadFactory() {
            public Thread newThread(Runnable r) { Thread t = new Thread(r, name); t.setDaemon(true); return t; }
        };
    }

    static final class Task {
        String id, appId, binaryId, name, version, status = "queued", error = "", warning = "", buildId = "";
        long versionCode, created = System.currentTimeMillis(), total, speed;
        boolean dlc;
        List<Object> files;
        final AtomicLong done = new AtomicLong();
        volatile boolean stop;
        volatile String stopAs = "paused";

        synchronized Map<String, Object> view() {
            return Json.map("id", id, "appId", appId, "binaryId", binaryId, "name", name, "version", version, "versionCode", versionCode, "status", status, "error", error,
                    "warning", warning, "buildId", buildId, "created", created, "total", total, "done", done.get(), "speed", speed, "dlc", dlc, "files", files);
        }
    }

    private static final class Stopped extends IOException { }
    /** A refusal that retrying will not fix. */
    private static final class Refused extends IOException { Refused(String m) { super(m); } }

    public Downloader(File home, Settings s, MetaApi m, Catalog c, BuildStore b) {
        settings = s; meta = m; catalog = c; store = b;
        dir = new File(home, "downloads");
        index = new File(home, "downloads.json");
        dir.mkdirs();
        if (index.exists()) try {
            for (Object o : Json.asList(Json.parse(Util.readText(index)))) {
                Task t = new Task();
                t.id = Json.str(o, "id"); t.appId = Json.str(o, "appId"); t.binaryId = Json.str(o, "binaryId"); t.name = Json.str(o, "name"); t.version = Json.str(o, "version");
                t.versionCode = Json.num(o, "versionCode"); t.created = Json.num(o, "created"); t.total = Json.num(o, "total"); t.done.set(Json.num(o, "done"));
                t.error = Json.str(o, "error"); t.warning = Json.str(o, "warning"); t.buildId = Json.str(o, "buildId"); t.dlc = Json.bool(o, "dlc");
                if (o != null && Json.get(o, "files") != null) t.files = Json.asList(Json.get(o, "files"));
                t.status = Json.str(o, "status");
                if (t.status.equals("running") || t.status.equals("queued")) t.status = "paused";
                if (t.id.matches("[a-f0-9]{12}")) tasks.put(t.id, t);
            }
        } catch (IOException | IllegalArgumentException e) { /* start with an empty queue */ }
    }

    private void save() {
        List<Object> l = list();
        try { synchronized (index) { Util.writeText(index, Json.write(l)); } } catch (IOException e) { System.err.println("Could not save the download queue: " + Util.message(e)); }
    }

    public List<Object> list() {
        List<Object> l = new ArrayList<>();
        synchronized (tasks) { for (Task t : tasks.values()) l.add(0, t.view()); }
        return l;
    }

    public Map<String, Object> start(String appId, String binaryId, boolean dlc) {
        if (settings.token().isEmpty()) throw new UserError("Log in with your Meta account first. Meta only lets you download apps you own.");
        Map<String, Object> app = catalog.summary(appId), v = catalog.version(appId, binaryId);
        if (app == null || v == null) throw new UserError("Unknown version. Refresh the app and try again.");
        if ("PC".equals(Json.str(app, "platform"))) throw new UserError("This is a PC (Rift) app. Only headset apps can be switched.");
        Task t = new Task();
        t.id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        t.appId = appId; t.binaryId = binaryId; t.dlc = dlc;
        t.name = Json.str(app, "name"); t.version = Json.str(v, "version"); t.versionCode = Json.num(v, "versionCode"); t.total = Json.num(v, "size");
        synchronized (tasks) {
            for (Task o : tasks.values()) if (o.binaryId.equals(binaryId) && (o.status.equals("queued") || o.status.equals("running") || o.status.equals("paused"))) throw new UserError("This version is already in your downloads.");
            tasks.put(t.id, t);
        }
        save();
        submit(t);
        return t.view();
    }

    private Task find(String id) {
        synchronized (tasks) {
            Task t = tasks.get(id);
            if (t == null) throw new UserError("That download no longer exists.");
            return t;
        }
    }

    private void submit(final Task t) { runner.submit(new Runnable() { public void run() { work(t); } }); }

    public void pause(String id) {
        Task t = find(id);
        synchronized (t) {
            if (t.status.equals("queued")) t.status = "paused";
            else if (t.status.equals("running")) { t.stopAs = "paused"; t.stop = true; }
        }
        save();
    }

    public void resume(String id) {
        Task t = find(id);
        synchronized (t) {
            if (!t.status.equals("paused") && !t.status.equals("failed")) return;
            t.status = "queued"; t.error = ""; t.stop = false;
        }
        save();
        submit(t);
    }

    /** Cancels an unfinished download, or clears a finished one from the list. The build in the library stays. */
    public void remove(String id) {
        Task t = find(id);
        boolean running;
        synchronized (t) { running = t.status.equals("running"); t.stopAs = "removed"; t.stop = true; if (!running) t.status = "removed"; }
        synchronized (tasks) { tasks.remove(id); }
        if (!running) Util.delete(new File(dir, t.id));
        save();
    }

    private void work(final Task t) {
        synchronized (t) { if (!t.status.equals("queued")) return; t.status = "running"; t.stop = false; }
        save();
        final Thread meter = daemon("speed").newThread(new Runnable() {
            public void run() {
                long last = t.done.get();
                try { while (true) { Thread.sleep(1000); long n = t.done.get(); t.speed = t.speed == 0 ? Math.max(0, n - last) : (t.speed * 3 + Math.max(0, n - last)) / 4; last = n; } }
                catch (InterruptedException e) { t.speed = 0; }
            }
        });
        meter.start();
        String status, error = "";
        try { fetch(t); status = "done"; }
        catch (Stopped e) { status = t.stopAs; }
        catch (IOException | RuntimeException e) { status = "failed"; error = Util.message(e); }
        meter.interrupt();
        synchronized (t) { t.status = status; t.error = error; }
        if (status.equals("removed") || status.equals("done")) Util.delete(new File(dir, t.id));
        save();
    }

    private void fetch(Task t) throws IOException {
        File work = new File(dir, t.id);
        new File(work, "app").mkdirs();
        if (t.files == null) {
            List<Object> extra = new ArrayList<>();
            String warning = "";
            try {
                List<Map<String, Object>> f = meta.files(t.appId, t.binaryId, t.versionCode);
                if (f != null) extra.addAll(f); else warning = "unknown";
            } catch (IOException e) { warning = "unknown"; }
            if (!warning.isEmpty()) {
                List<Object> known = Json.asList(catalog.version(t.appId, t.binaryId).get("files"));
                extra.addAll(known);
                warning = known.isEmpty() ? "Meta did not say whether this version needs extra game data (OBB) files. If the app starts without content, that is why."
                        : "The list of extra files came from OculusDB because Meta did not provide one.";
            }
            List<Object> all = new ArrayList<>();
            all.add(Json.map("id", t.binaryId, "name", "base.apk", "size", 0, "optional", false, "dlc", false));
            for (Object x : extra) if (!Json.bool(x, "dlc") || t.dlc) all.add(x);
            synchronized (t) { t.files = all; t.warning = warning; }
            save();
        }
        ApkInfo info = null;
        long before = 0;
        for (Object f : t.files) {
            if (Json.bool(f, "skipped")) continue;
            boolean base = f == t.files.get(0);
            String name = base ? "app/base.apk" : "obb/" + (Json.str(f, "name").isEmpty() ? "main." + info.versionCode + "." + info.packageName + ".obb" : Util.safeName(Json.str(f, "name")));
            File out = new File(work, name);
            out.getParentFile().mkdirs();
            try { file(t, Json.str(f, "id"), out, before); }
            catch (Refused e) {
                if (!Json.bool(f, "optional")) throw e;
                // DLC the account does not own, or a language pack that is gone. The app runs without it.
                Json.asMap(f).put("skipped", true);
                t.done.set(before);
                continue;
            }
            before += out.length();
            if (base) {
                info = ApkInfo.read(out);
                if (info.versionCode != t.versionCode) throw new UserError("Meta sent build " + info.versionCode + " instead of " + t.versionCode + ". Nothing was added to your library.");
            }
        }
        Map<String, Object> m = store.add(work, "download", t.name, Json.map("appId", t.appId, "binaryId", t.binaryId, "warning", t.warning));
        synchronized (t) { t.buildId = Json.str(m, "id"); t.total = Json.num(m, "size"); t.done.set(t.total); }
        Map<String, Object> known = catalog.summary(t.appId);
        if (known != null && Json.str(known, "package").isEmpty()) catalog.flag(t.appId, "package", info.packageName);
    }

    private String url(String id) { return settings.cdnUrl + "?id=" + Util.enc(id) + "&access_token=" + Util.enc(settings.token()); }

    private static void check(HttpURLConnection c, int status) throws IOException {
        if (status == 401 || status == 403) throw new Refused("Meta refused this download. Either your login expired, your account does not own this app, or Meta no longer offers this version.");
        if (status == 404 || status == 410) throw new Refused("Meta no longer has this file.");
        if (status == 400) throw new Refused("Meta rejected this download. Log in again and retry.");
        if (status >= 300) throw new IOException("Meta's download server answered HTTP " + status);
        String type = c.getContentType();
        if (type != null && (type.startsWith("text/html") || type.startsWith("application/json"))) throw new Refused("Meta sent a web page instead of the file. Log in again and retry.");
    }

    private void file(final Task t, final String id, final File out, final long before) throws IOException {
        final File state = new File(out.getPath() + ".state");
        if (out.exists() && !state.exists()) { t.done.set(before + out.length()); return; }
        long total = -1;
        String tag = "";
        for (int n = 1; ; n++) {
            if (t.stop) throw new Stopped();
            HttpURLConnection c = Http.open(url(id));
            try {
                c.setRequestProperty("Range", "bytes=0-0");
                int st = c.getResponseCode();
                check(c, st);
                String range = c.getHeaderField("Content-Range");
                if (st == 206 && range != null && range.matches("bytes 0-0/\\d+")) total = Long.parseLong(range.substring(range.indexOf('/') + 1));
                tag = c.getHeaderField("ETag") == null ? "" : c.getHeaderField("ETag");
                if (total < 0) { whole(t, c, out, state, before); return; }
                break;
            } catch (Refused | Stopped e) { throw e; }
            catch (IOException e) { if (n >= TRIES) throw e; pause(t, n); }
            finally { c.disconnect(); }
        }
        final int count = (int) ((total + CHUNK - 1) / CHUNK);
        final Set<Long> have = Collections.synchronizedSet(new TreeSet<Long>());
        if (state.exists()) try {
            Object s = Json.parse(Util.readText(state));
            if (Json.num(s, "total") == total && Json.num(s, "chunk") == CHUNK && Json.str(s, "tag").equals(tag)) for (Object o : Json.asList(Json.get(s, "have"))) have.add(((Number) o).longValue());
        } catch (IllegalArgumentException e) { /* start this file over */ }
        long got = 0;
        final ConcurrentLinkedQueue<Long> todo = new ConcurrentLinkedQueue<>();
        for (long i = 0; i < count; i++) if (have.contains(i)) got += Math.min(CHUNK, total - i * CHUNK); else todo.add(i);
        t.done.set(before + got);
        synchronized (t) { if (t.total < before + total) t.total = before + total; }
        if (out.getParentFile().getUsableSpace() < total - got + (64L << 20)) throw new UserError("Not enough free space: this file needs " + ((total - got) >> 20) + " MB more.");
        final long size = total;
        final String etag = tag;
        saveState(state, size, etag, have);
        try (RandomAccessFile r = new RandomAccessFile(out, "rw")) { r.setLength(size); }
        final AtomicReference<IOException> fail = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < Math.min(settings.connections(), todo.size()); w++) {
            Thread th = daemon("chunk").newThread(new Runnable() {
                public void run() {
                    try (RandomAccessFile r = new RandomAccessFile(out, "rw")) {
                        Long i;
                        while (fail.get() == null && (i = todo.poll()) != null) {
                            chunk(t, id, r, i * CHUNK, Math.min(size, (i + 1) * CHUNK), size, fail);
                            synchronized (state) { have.add(i); saveState(state, size, etag, have); }
                        }
                    } catch (IOException e) { fail.compareAndSet(null, e); }
                    catch (RuntimeException e) { fail.compareAndSet(null, new IOException(e)); }
                }
            });
            th.start();
            threads.add(th);
        }
        for (Thread th : threads) {
            boolean joined = false;
            while (!joined) try { th.join(); joined = true; } catch (InterruptedException e) { t.stop = true; }
        }
        if (fail.get() != null) throw fail.get();
        state.delete();
    }

    private static void saveState(File f, long total, String tag, Set<Long> have) throws IOException {
        List<Object> l;
        synchronized (have) { l = new ArrayList<Object>(have); }
        Util.writeText(f, Json.write(Json.map("total", total, "chunk", CHUNK, "tag", tag, "have", l)));
    }

    private void chunk(Task t, String id, RandomAccessFile r, long from, long to, long total, AtomicReference<IOException> fail) throws IOException {
        for (int n = 1; ; n++) {
            long at = from;
            HttpURLConnection c = Http.open(url(id));
            try {
                c.setRequestProperty("Range", "bytes=" + from + "-" + (to - 1));
                int st = c.getResponseCode();
                check(c, st);
                if (st != 206 || !("bytes " + from + "-" + (to - 1) + "/" + total).equals(c.getHeaderField("Content-Range"))) throw new IOException("Meta's download server sent the wrong part of the file");
                try (InputStream in = c.getInputStream()) {
                    byte[] b = new byte[1 << 16];
                    int k;
                    r.seek(from);
                    while (at < to && (k = in.read(b, 0, (int) Math.min(b.length, to - at))) > 0) {
                        r.write(b, 0, k);
                        at += k;
                        t.done.addAndGet(k);
                        if (t.stop || fail.get() != null) throw new Stopped();
                    }
                }
                if (at < to) throw new IOException("The connection dropped");
                return;
            } catch (IOException e) {
                t.done.addAndGet(from - at);
                if (e instanceof Refused || e instanceof Stopped || n >= TRIES) throw e;
                pause(t, n);
            } finally { c.disconnect(); }
        }
    }

    /** For a server that ignores ranges: one plain stream, which cannot be resumed. */
    private void whole(Task t, HttpURLConnection c, File out, File state, long before) throws IOException {
        long want = c.getContentLengthLong(), n = 0;
        Util.writeText(state, "{}");
        t.done.set(before);
        synchronized (t) { if (want > 0 && t.total < before + want) t.total = before + want; }
        try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(out)) {
            byte[] b = new byte[1 << 16];
            int k;
            while ((k = in.read(b)) > 0) {
                if (t.stop) throw new Stopped();
                o.write(b, 0, k);
                n += k;
                t.done.addAndGet(k);
            }
        }
        if (want > 0 && n != want) throw new IOException("The connection dropped");
        state.delete();
    }

    private static void pause(Task t, int n) throws Stopped {
        long end = System.currentTimeMillis() + RETRY_MS * n;
        while (System.currentTimeMillis() < end) {
            if (t.stop) throw new Stopped();
            try { Thread.sleep(50); } catch (InterruptedException e) { throw new Stopped(); }
        }
    }
}
