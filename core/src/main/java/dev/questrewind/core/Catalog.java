package dev.questrewind.core;

import java.io.File;
import java.io.IOException;
import java.util.*;

/**
 * The person's own database of apps and versions. It only ever grows: once a version has been seen it stays listed,
 * even if Meta or OculusDB drop it later. Methods return copies, so callers can serialise them freely.
 */
public class Catalog {
    private static final int MAX_EVENTS = 500;
    private final File file;
    private final Map<String, Object> apps;
    private final List<Object> events;

    public Catalog(File home) throws IOException {
        file = new File(home, "catalog.json");
        Map<String, Object> d = new LinkedHashMap<>();
        if (file.exists()) {
            try { d = Json.parseObject(Util.readText(file)); }
            catch (IllegalArgumentException e) { file.renameTo(new File(home, "catalog.broken.json")); }
        }
        apps = Json.asMap(d.get("apps"));
        events = Json.asList(d.get("events"));
    }

    private void save() throws IOException { Util.writeText(file, Json.write(export())); }

    public synchronized Map<String, Object> export() {
        return Json.map("format", "quest-rewind-catalog", "apps", apps, "events", events);
    }

    public synchronized String exportText() { return Json.write(export()); }

    private static Map<String, Object> copy(Object o) { return Json.parseObject(Json.write(o)); }

    /** An app without its version list, for overview pages. */
    private static Map<String, Object> summary(Object a) {
        Map<String, Object> m = new LinkedHashMap<>(Json.asMap(a));
        m.put("versionCount", Json.asMap(m.remove("versions")).size());
        m.remove("description");
        return m;
    }

    public synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> l = new ArrayList<>();
        for (Object a : apps.values()) l.add(summary(a));
        Collections.sort(l, new Comparator<Map<String, Object>>() {
            public int compare(Map<String, Object> a, Map<String, Object> b) { return Json.str(a, "name").compareToIgnoreCase(Json.str(b, "name")); }
        });
        return l;
    }

    public synchronized Map<String, Object> summary(String id) { return apps.containsKey(id) ? summary(apps.get(id)) : null; }

    public synchronized Map<String, Object> app(String id) {
        if (!apps.containsKey(id)) return null;
        Map<String, Object> a = copy(apps.get(id));
        List<Object> v = new ArrayList<>(Json.asMap(a.get("versions")).values());
        Collections.sort(v, new Comparator<Object>() {
            public int compare(Object x, Object y) {
                int c = Long.compare(Json.num(y, "versionCode"), Json.num(x, "versionCode"));
                return c != 0 ? c : Long.compare(Json.num(y, "created"), Json.num(x, "created"));
            }
        });
        a.put("versions", v);
        return a;
    }

    public synchronized Map<String, Object> version(String appId, String versionId) {
        Object v = Json.get(apps.get(appId), "versions", versionId);
        return v == null ? null : copy(v);
    }

    public synchronized Map<String, Object> byPackage(String pkg) {
        for (Object a : apps.values()) if (pkg.equals(Json.str(a, "package"))) return summary(a);
        return null;
    }

    public synchronized List<Object> events() {
        List<Object> r = new ArrayList<>(events);
        Collections.reverse(r);
        return r;
    }

    private Map<String, Object> ensure(String id) {
        if (!apps.containsKey(id)) apps.put(id, Json.map("id", id, "name", "App " + id, "added", System.currentTimeMillis(), "versions", new LinkedHashMap<String, Object>()));
        Map<String, Object> a = Json.asMap(apps.get(id));
        if (!(a.get("versions") instanceof Map)) a.put("versions", new LinkedHashMap<String, Object>());
        return a;
    }

    /** Copies non-empty fields only, so a source that knows less never erases what another one knew. */
    private static void fill(Map<String, Object> into, Map<String, Object> from, String... keys) {
        for (String k : keys) {
            Object v = from.get(k);
            if (v == null || "".equals(v) || v instanceof Number && ((Number) v).longValue() == 0) continue;
            into.put(k, v);
        }
    }

    public synchronized void putApps(List<Map<String, Object>> list, boolean owned) throws IOException {
        if (owned) for (Object a : apps.values()) Json.asMap(a).remove("owned");
        for (Map<String, Object> in : list) {
            Map<String, Object> a = ensure(Json.str(in, "id"));
            fill(a, in, "name", "package", "img", "platform", "publisher", "description");
            if (owned) a.put("owned", true);
        }
        save();
    }

    /**
     * Merges one refresh. channelIds is null when the channel list could not be read; availability is then left as it was.
     * Returns the versions that were not known before.
     */
    public synchronized List<Map<String, Object>> merge(String appId, Map<String, Object> info, Map<String, List<Map<String, Object>>> bySource, Set<String> channelIds) throws IOException {
        Map<String, Object> a = ensure(appId);
        if (info != null) fill(a, info, "name", "package", "img", "platform", "publisher", "description");
        Map<String, Object> versions = Json.asMap(a.get("versions"));
        boolean first = versions.isEmpty();
        List<Map<String, Object>> fresh = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> s : bySource.entrySet()) {
            for (Map<String, Object> in : s.getValue()) {
                String id = Json.str(in, "id");
                boolean isNew = !versions.containsKey(id);
                if (isNew) versions.put(id, Json.map("id", id, "firstSeen", System.currentTimeMillis(), "sources", new ArrayList<Object>()));
                Map<String, Object> v = Json.asMap(versions.get(id));
                fill(v, in, "version", "versionCode", "created", "size", "changelog", "channels", "files");
                if (!(v.get("sources") instanceof List)) v.put("sources", new ArrayList<Object>());
                List<Object> src = Json.asList(v.get("sources"));
                if (!src.contains(s.getKey())) src.add(s.getKey());
                if (Json.str(a, "package").isEmpty() && Util.isPackage(Json.str(in, "package"))) a.put("package", in.get("package"));
                if (isNew) fresh.add(v);
            }
        }
        if (channelIds != null) for (Map.Entry<String, Object> e : versions.entrySet()) {
            Map<String, Object> v = Json.asMap(e.getValue());
            boolean on = channelIds.contains(e.getKey());
            v.put("available", on);
            if (!on) v.remove("channels");
        }
        a.put("refreshed", System.currentTimeMillis());
        // The first import is history, not news.
        List<Map<String, Object>> news = new ArrayList<>();
        if (!first) for (Map<String, Object> v : fresh) {
            news.add(v);
            event("new_version", appId, Json.str(a, "name") + " " + Json.str(v, "version") + " is out (build " + Json.num(v, "versionCode") + ")");
        }
        save();
        return news;
    }

    public synchronized void flag(String appId, String key, Object value) throws IOException {
        if (!apps.containsKey(appId)) throw new UserError("Unknown app.");
        Map<String, Object> a = Json.asMap(apps.get(appId));
        if (value == null || Boolean.FALSE.equals(value)) a.remove(key); else a.put(key, value);
        save();
    }

    public synchronized void event(String type, String appId, String text) {
        events.add(Json.map("time", System.currentTimeMillis(), "type", type, "appId", appId, "text", text));
        while (events.size() > MAX_EVENTS) events.remove(0);
    }

    /** Adds someone else's exported catalog. Existing entries win; nothing is removed. */
    public synchronized int importFrom(Map<String, Object> d) throws IOException {
        if (!(d.get("apps") instanceof Map)) throw new UserError("That is not a Quest Rewind catalog file.");
        int added = 0;
        for (Map.Entry<String, Object> e : Json.asMap(d.get("apps")).entrySet()) {
            if (!e.getKey().matches("\\d+")) continue;
            Map<String, Object> in = Json.asMap(e.getValue());
            boolean known = apps.containsKey(e.getKey());
            Map<String, Object> a = ensure(e.getKey());
            if (!known) {
                fill(a, in, "name", "publisher", "description", "platform");
                if (Util.isPackage(Json.str(in, "package"))) a.put("package", in.get("package"));
                if (Json.str(in, "img").startsWith("https://")) a.put("img", in.get("img"));
            }
            Map<String, Object> versions = Json.asMap(a.get("versions"));
            for (Map.Entry<String, Object> ve : Json.asMap(in.get("versions")).entrySet()) {
                Map<String, Object> v = Json.asMap(ve.getValue());
                if (!ve.getKey().matches("\\d+") || versions.containsKey(ve.getKey()) || Json.num(v, "versionCode") <= 0) continue;
                versions.put(ve.getKey(), Json.map("id", ve.getKey(), "version", Json.str(v, "version"), "versionCode", Json.num(v, "versionCode"), "created", Json.num(v, "created"),
                        "size", Json.num(v, "size"), "changelog", Json.str(v, "changelog"), "firstSeen", System.currentTimeMillis(), "sources", new ArrayList<Object>(Collections.singletonList("import"))));
                added++;
            }
        }
        save();
        return added;
    }
}
