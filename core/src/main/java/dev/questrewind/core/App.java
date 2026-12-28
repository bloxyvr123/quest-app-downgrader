package dev.questrewind.core;

import java.io.*;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/** Ties everything together and exposes it to the web UI. */
public class App implements Closeable {
    public static final String VERSION = "1.0.0";

    public final Settings settings;
    public final Catalog catalog;
    public final BuildStore store;
    public final Downloader downloads;
    public final Jobs jobs = new Jobs();
    private final File home;
    private final MetaApi meta;
    private final OculusDbApi oculusDb;
    private final DeviceBackend device;
    private final Switcher switcher;
    private final ExecutorService pool = Executors.newCachedThreadPool(Downloader.daemon("lookup"));
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(Downloader.daemon("checks"));
    private WebServer web;

    public App(File home, Settings settings, DeviceBackend device) throws IOException {
        this.home = home;
        this.settings = settings;
        this.device = device;
        catalog = new Catalog(home);
        store = new BuildStore(home);
        meta = new MetaApi(settings);
        oculusDb = new OculusDbApi(settings);
        downloads = new Downloader(home, settings, meta, catalog, store);
        switcher = new Switcher(device, store);
    }

    public int serve(InetAddress bind, int port) throws IOException {
        web = new WebServer(bind, port, new WebServer.Handler() {
            public WebServer.Response handle(WebServer.Request r) throws Exception { return route(r); }
        });
        timer.scheduleWithFixedDelay(new Runnable() {
            public void run() { try { checkIfDue(); } catch (Exception e) { System.err.println("Update check failed: " + Util.message(e)); } }
        }, 1, 10, TimeUnit.MINUTES);
        return web.port();
    }

    @Override public void close() throws IOException { timer.shutdownNow(); pool.shutdownNow(); if (web != null) web.close(); }

    private void checkIfDue() throws IOException {
        long every = settings.checkHours() * 3600000L;
        if (every == 0) return;
        for (Map<String, Object> a : catalog.list()) if (Json.bool(a, "tracked") && System.currentTimeMillis() - Json.num(a, "refreshed") >= every) refresh(Json.str(a, "id"));
    }

    private interface Source { Object get() throws IOException; }

    private Future<Object> later(final Source s) { return pool.submit(new Callable<Object>() { public Object call() throws IOException { return s.get(); } }); }

    /** Waits for one source; a failure becomes an entry in problems, because the others may still have answered. */
    private static Object await(String name, Future<Object> f, Map<String, Object> problems) {
        if (f == null) return null;
        try { return f.get(90, TimeUnit.SECONDS); }
        catch (ExecutionException e) { problems.put(name, Util.message(e.getCause())); }
        catch (TimeoutException e) { f.cancel(true); problems.put(name, "Took too long to answer."); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); problems.put(name, "Interrupted."); }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object o) { return o == null ? new ArrayList<Map<String, Object>>() : (List<Map<String, Object>>) o; }

    private static String requireId(String id) {
        if (id == null || !id.matches("\\d{5,25}")) throw new UserError("Not a valid app id.");
        return id;
    }

    Map<String, Object> search(final String raw) throws IOException {
        String q = raw == null ? "" : raw.trim();
        // A pasted store link or a bare id goes straight to that app.
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:^|/)(\\d{10,25})(?:/|\\?|$)").matcher(q);
        if (m.find()) {
            Map<String, Object> r = refresh(m.group(1));
            return Json.map("results", Collections.singletonList(catalog.summary(m.group(1))), "problems", r.get("problems"));
        }
        if (q.length() < 2) throw new UserError("Type at least two characters.");
        final String text = q;
        // Meta only answers searches from people who are logged in.
        boolean member = !settings.token().isEmpty();
        if (!member && !settings.useOculusDb()) throw new UserError("Meta's search needs a login. Log in, turn on OculusDB in Settings, or paste the app's store link.");
        Future<Object> a = member ? later(new Source() { public Object get() throws IOException { return meta.search(text); } }) : null;
        Future<Object> b = settings.useOculusDb() ? later(new Source() { public Object get() throws IOException { return oculusDb.search(text); } }) : null;
        Map<String, Object> problems = Json.map();
        Map<String, Map<String, Object>> all = new LinkedHashMap<>();
        for (Map<String, Object> x : catalog.list()) if ((Json.str(x, "name") + " " + Json.str(x, "package")).toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT))) all.put(Json.str(x, "id"), x);
        for (List<Map<String, Object>> l : Arrays.asList(rows(await("Meta", a, problems)), rows(await("OculusDB", b, problems))))
            for (Map<String, Object> x : l) if (!all.containsKey(Json.str(x, "id"))) { x.remove("description"); all.put(Json.str(x, "id"), x); }
        return Json.map("results", new ArrayList<>(all.values()), "problems", problems);
    }

    /** Asks every source about one app and merges the answers. */
    Map<String, Object> refresh(final String id) throws IOException {
        requireId(id);
        Future<Object> all = later(new Source() { public Object get() throws IOException { return meta.versions(id); } });
        Future<Object> channels = later(new Source() { public Object get() throws IOException { return meta.channelVersions(id); } });
        Future<Object> info = later(new Source() { public Object get() throws IOException { return meta.details(id); } });
        Future<Object> community = settings.useOculusDb() ? later(new Source() { public Object get() throws IOException { return oculusDb.connected(id); } }) : null;
        Map<String, Object> problems = Json.map(), ignored = Json.map();
        Map<String, List<Map<String, Object>>> by = new LinkedHashMap<>();
        Object odb = await("OculusDB", community, problems);
        List<Map<String, Object>> fromDb = new ArrayList<>();
        for (Object v : Json.asList(Json.get(odb, "versions"))) fromDb.add(Json.asMap(v));
        by.put("oculusdb", fromDb);
        by.put("meta", rows(await("Meta version list", all, problems)));
        Object ch = await("Meta release channels", channels, problems);
        by.put("channel", rows(ch));
        Object app = await("Meta app details", info, ignored);
        Map<String, Object> facts = Json.map();
        facts.putAll(Json.asMap(Json.get(odb, "app")));
        for (Map.Entry<String, Object> e : Json.asMap(app).entrySet()) if (!"".equals(e.getValue())) facts.put(e.getKey(), e.getValue());
        boolean nothing = facts.isEmpty();
        for (List<Map<String, Object>> l : by.values()) nothing &= l.isEmpty();
        if (nothing && catalog.summary(id) == null) throw new UserError("No source knows this app. " + (problems.isEmpty() ? "" : "Problems: " + problems));
        Set<String> ids = null;
        // An empty list from an app that has builds means the lookup did not really work.
        if (!rows(ch).isEmpty()) { ids = new HashSet<>(); for (Map<String, Object> v : rows(ch)) ids.add(Json.str(v, "id")); }
        List<Map<String, Object>> news = catalog.merge(id, facts, by, ids);
        Map<String, Object> now = catalog.summary(id);
        if (Json.bool(now, "archive") && !settings.token().isEmpty()) for (Map<String, Object> v : news) {
            if (Json.bool(v, "available")) try { downloads.start(id, Json.str(v, "id"), false); } catch (UserError e) { System.err.println("Archiving skipped: " + e.getMessage()); }
        }
        return Json.map("app", catalog.app(id), "problems", problems, "new", news.size());
    }

    private List<Map<String, Object>> deviceApps() throws IOException {
        List<Map<String, Object>> l = device.apps();
        for (Map<String, Object> a : l) {
            Map<String, Object> known = catalog.byPackage(Json.str(a, "package"));
            if (known != null) { a.put("appId", known.get("id")); a.put("img", known.get("img")); if (Json.str(a, "name").isEmpty()) a.put("name", known.get("name")); }
            Object pin = Json.get(settingsPins(), Json.str(a, "package"));
            if (pin != null) { a.put("pin", pin); a.put("drifted", Json.num(pin, "versionCode") != Json.num(a, "versionCode")); }
        }
        Collections.sort(l, new Comparator<Map<String, Object>>() {
            private String key(Map<String, Object> m) { return Json.str(m, "name").isEmpty() ? "~" + Json.str(m, "package") : Json.str(m, "name"); }
            public int compare(Map<String, Object> a, Map<String, Object> b) { return key(a).compareToIgnoreCase(key(b)); }
        });
        return l;
    }

    private File pinFile() { return new File(home, "pins.json"); }

    private synchronized Map<String, Object> settingsPins() {
        try { return pinFile().exists() ? Json.parseObject(Util.readText(pinFile())) : Json.map(); } catch (IOException | IllegalArgumentException e) { return Json.map(); }
    }

    private synchronized void pin(String pkg, Map<String, Object> build) throws IOException {
        Map<String, Object> p = settingsPins();
        if (build == null) p.remove(pkg); else p.put(pkg, Json.map("versionCode", build.get("versionCode"), "version", build.get("version"), "buildId", build.get("id")));
        Util.writeText(pinFile(), Json.write(p));
    }

    private String nameOf(String pkg) {
        Map<String, Object> a = catalog.byPackage(pkg);
        return a == null ? pkg : Json.str(a, "name");
    }

    /** Finds the store entry for an installed app. */
    private String resolve(String pkg) throws IOException {
        Util.requirePackage(pkg);
        Map<String, Object> a = catalog.byPackage(pkg);
        if (a == null && settings.useOculusDb()) {
            a = oculusDb.byPackage(pkg);
            if (a != null) catalog.putApps(Collections.singletonList(a), false);
        }
        if (a == null) throw new UserError("Could not find " + pkg + " in the store. Search for it by name instead.");
        return Json.str(a, "id");
    }

    private Map<String, Object> health() {
        Map<String, Object> problems = Json.map();
        Future<Object> login = settings.token().isEmpty() ? null : later(new Source() { public Object get() throws IOException { return meta.whoAmI(); } });
        // Beat Saber: public, and has many versions, so an empty list means the query id went stale.
        Future<Object> store = later(new Source() { public Object get() throws IOException {
            if (meta.versions("2448060205267927").isEmpty()) throw new IOException("Meta answered, but with no versions. Its query id may have changed.");
            return "ok"; } });
        Future<Object> db = settings.useOculusDb() ? later(new Source() { public Object get() throws IOException { return oculusDb.search("beat saber").isEmpty() ? null : "ok"; } }) : null;
        List<Object> out = new ArrayList<>();
        Object who = await("login", login, problems);
        out.add(Json.map("name", "Meta login", "ok", who != null, "text", who != null ? "Logged in as " + who : login == null ? "Not logged in. You can browse, but not download." : problems.get("login")));
        Object s = await("store", store, problems);
        out.add(Json.map("name", "Meta version lists", "ok", s != null, "text", s != null ? "Working" : problems.get("store")));
        Object d = await("db", db, problems);
        out.add(Json.map("name", "OculusDB", "ok", d != null || db == null, "text", db == null ? "Turned off" : d != null ? "Working" : problems.containsKey("db") ? problems.get("db") + " The app works without it." : "Answered without results."));
        Map<String, Object> st = device.status();
        out.add(Json.map("name", "Headset", "ok", Json.bool(st, "connected"), "text", Json.str(st, Json.bool(st, "connected") ? "name" : "message")));
        long free = home.getUsableSpace();
        out.add(Json.map("name", "Free space", "ok", free > 5L << 30, "text", (free >> 30) + " GB free where your library is stored"));
        return Json.map("checks", out);
    }

    private static final Map<String, String> TYPES = new HashMap<>();
    static { TYPES.put("html", "text/html; charset=utf-8"); TYPES.put("js", "text/javascript; charset=utf-8"); TYPES.put("css", "text/css; charset=utf-8"); TYPES.put("svg", "image/svg+xml"); }

    private boolean authorised(WebServer.Request r, boolean link) {
        String k = r.headers.get("x-rewind-key");
        // Plain download links cannot send headers, so only those may carry the key in the address.
        if (k == null && link) k = r.query.get("key");
        return k != null && MessageDigest.isEqual(k.getBytes(StandardCharsets.UTF_8), settings.key().getBytes(StandardCharsets.UTF_8));
    }

    private WebServer.Response route(WebServer.Request r) throws Exception {
        if (!r.path.startsWith("/api/")) {
            String p = r.path.equals("/") ? "/index.html" : r.path;
            if (!p.matches("/[a-z]+\\.(html|js|css|svg)")) return WebServer.Response.json(404, Json.map("error", "Not found"));
            try (InputStream in = App.class.getResourceAsStream("/web" + p)) {
                if (in == null) return WebServer.Response.json(404, Json.map("error", "Not found"));
                return new WebServer.Response(200, TYPES.get(p.substring(p.lastIndexOf('.') + 1)), Util.readAll(in, 8 << 20));
            }
        }
        final String route = r.method + " " + r.path.substring(5);
        if (!authorised(r, route.equals("GET build/export") || route.equals("GET catalog/export")))
            return WebServer.Response.json(401, Json.map("error", "Open Quest Rewind from its own link, so the page gets its access key."));
        Object out = api(route, r);
        return out instanceof WebServer.Response ? (WebServer.Response) out : WebServer.Response.json(200, out == null ? Json.map("ok", true) : out);
    }

    private Object api(String route, WebServer.Request r) throws Exception {
        final Map<String, Object> in = r.method.equals("POST") ? r.json() : Json.map();
        final String id = r.method.equals("POST") ? Json.str(in, "id") : r.query.get("id");
        final String pkg = Json.str(in, "package");
        switch (route) {
            case "GET state": return Json.map("version", VERSION, "settings", settings.view(), "device", device.status(), "downloads", downloads.list(), "jobs", jobs.list(), "home", home.getPath());
            case "GET health": return health();
            case "POST settings": settings.update(in); return settings.view();
            case "POST login": {
                String before = settings.token();
                settings.setToken(Json.str(in, "token"));
                if (settings.token().isEmpty()) throw new UserError("Paste your token first.");
                try { return Json.map("name", meta.whoAmI()); }
                catch (MetaApi.TokenExpired e) { settings.set("token", before); throw new UserError("Meta did not accept that token. Log in again and copy a fresh one."); }
                catch (IOException e) { return Json.map("name", "", "warning", "Saved, but it could not be checked: " + Util.message(e)); }
            }
            case "POST logout": settings.setToken(""); return null;

            case "GET apps": return catalog.list();
            case "GET search": return search(r.query.get("q"));
            case "POST library": {
                List<Map<String, Object>> l = meta.library();
                if (l.isEmpty()) throw new UserError("Meta returned an empty library. Check that you logged in with the right account.");
                catalog.putApps(l, true);
                return Json.map("count", l.size());
            }
            case "GET app": return Json.map("app", catalog.app(requireId(id)));
            case "POST refresh": return refresh(id);
            case "POST flag": {
                String k = Json.str(in, "flag");
                if (!k.equals("tracked") && !k.equals("archive")) throw new UserError("Unknown option.");
                catalog.flag(requireId(id), k, Json.bool(in, "on"));
                if (k.equals("archive") && Json.bool(in, "on")) catalog.flag(id, "tracked", true);
                return catalog.summary(id);
            }
            case "GET events": return catalog.events();
            case "GET catalog/export": return WebServer.Response.file("quest-rewind-catalog.json", new WebServer.Stream() {
                public void to(OutputStream o) throws IOException { o.write(catalog.exportText().getBytes(StandardCharsets.UTF_8)); }
            });
            case "POST catalog/import": return Json.map("added", catalog.importFrom(in));

            case "POST download": return downloads.start(requireId(id), Json.str(in, "versionId"), Json.bool(in, "dlc"));
            case "POST download/pause": downloads.pause(id); return null;
            case "POST download/resume": downloads.resume(id); return null;
            case "POST download/remove": downloads.remove(id); return null;

            case "GET builds": return Json.map("builds", store.list(), "free", home.getUsableSpace(), "folder", store.root().getPath());
            case "PUT build/import": return store.importFile(r.body, r.query.containsKey("name") ? r.query.get("name") : "Imported app");
            case "GET build/export": {
                Map<String, Object> b = store.get(id);
                return WebServer.Response.file(Json.str(b, "name") + " " + Json.str(b, "version") + ".zip", new WebServer.Stream() {
                    public void to(OutputStream o) throws IOException { store.export(id, o); }
                });
            }
            case "POST build/note": store.note(id, Json.str(in, "note")); return null;
            case "POST build/delete": store.delete(id); return null;
            case "POST build/install": {
                final Map<String, Object> b = store.get(id);
                return jobs.start("Install " + Json.str(b, "name") + " " + Json.str(b, "version"), new Jobs.Work() {
                    public void run(Jobs.Job j) throws Exception {
                        switcher.install(id, !Boolean.FALSE.equals(in.get("backup")), Json.bool(in, "clean"), !Boolean.FALSE.equals(in.get("data")), j);
                        if (Json.bool(in, "pin")) pin(Json.str(b, "package"), b);
                    }
                });
            }

            case "GET device/apps": return deviceApps();
            case "POST device/resolve": return Json.map("id", resolve(pkg));
            case "POST device/backup": Util.requirePackage(pkg); return jobs.start("Back up " + nameOf(pkg), new Jobs.Work() {
                public void run(Jobs.Job j) throws Exception { switcher.backup(pkg, nameOf(pkg), "backup", !Boolean.FALSE.equals(in.get("data")), j); }
            });
            case "POST device/uninstall": Util.requirePackage(pkg); return jobs.start("Uninstall " + nameOf(pkg), new Jobs.Work() {
                public void run(Jobs.Job j) throws Exception {
                    if (!Boolean.FALSE.equals(in.get("backup"))) switcher.backup(pkg, nameOf(pkg), "auto", true, j);
                    device.uninstall(pkg, j);
                    pin(pkg, null);
                }
            });
            case "POST device/launch": device.launch(Util.requirePackage(pkg)); return null;
            case "POST device/unpin": pin(Util.requirePackage(pkg), null); return null;
            case "POST device/action": return device.action(Json.str(in, "name"), in);
            default: return WebServer.Response.json(404, Json.map("error", "Not found"));
        }
    }
}
