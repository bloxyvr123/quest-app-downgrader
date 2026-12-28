package dev.questrewind.core;

import java.io.IOException;
import java.util.*;

/** Optional second source: the community's OculusDB, which remembers builds Meta no longer lists. Never sees the token. */
public class OculusDbApi {
    private final Settings settings;

    public OculusDbApi(Settings s) { settings = s; }

    private Object fetch(String path) throws IOException {
        Http.Response r = Http.send(settings.oculusDb() + path, null);
        if (r.status == 404) return null;
        if (r.status >= 400) throw new IOException("OculusDB answered HTTP " + r.status);
        try { return Json.parse(r.body); }
        catch (IllegalArgumentException e) { throw new IOException("OculusDB sent an unexpected answer"); }
    }

    private static String path(String s) { return Util.enc(s).replace("+", "%20"); }

    private Map<String, Object> app(Object o) {
        String img = Json.str(o, "imageLink");
        if (img.startsWith("/")) img = settings.oculusDb() + img;
        return Json.map("id", Json.str(o, "id"), "name", Json.str(o, "display_name"), "package", Json.str(o, "packageName"), "img", img.startsWith("https://") ? img : "",
                "platform", Json.str(o, "platform"), "publisher", Json.str(o, "publisher_name"), "description", Json.str(o, "display_long_description"));
    }

    private static boolean usable(Map<String, Object> a) { return Json.str(a, "id").matches("\\d+") && !Json.str(a, "name").isEmpty(); }

    public List<Map<String, Object>> search(String q) throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : Json.asList(fetch("/api/v1/search/" + path(q) + "?groups=Quest"))) if (usable(app(o))) out.add(app(o));
        return out;
    }

    public Map<String, Object> byPackage(String pkg) throws IOException {
        Map<String, Object> a = app(fetch("/api/v1/packagename/" + path(pkg)));
        return usable(a) ? a : null;
    }

    /** Returns {"app": .., "versions": [..]}. */
    public Map<String, Object> connected(String appId) throws IOException {
        Object r = fetch("/api/v1/connected/" + path(appId));
        Map<String, Object> found = null;
        for (Object o : Json.asList(Json.get(r, "applications"))) if (appId.equals(Json.str(o, "id"))) found = app(o);
        List<Object> versions = new ArrayList<>();
        for (Object o : Json.asList(Json.get(r, "versions"))) {
            String owner = Json.str(o, "parentApplication", "id");
            long code = Json.num(o, "versionCode");
            if (code <= 0 || !Json.str(o, "id").matches("\\d+") || !(owner.isEmpty() || owner.equals(appId))) continue;
            Map<String, Object> v = MetaApi.version(o, Json.str(o, "id"), code);
            List<Object> obbs = new ArrayList<>();
            for (Object b : Json.asList(Json.get(o, "obbList"))) {
                String id = Json.str(b, "id");
                if (id.isEmpty()) id = MetaApi.idFromUri(Json.str(b, "uri"));
                if (!id.isEmpty()) obbs.add(Json.map("id", id, "name", Json.str(b, "file_name"), "size", Json.num(b, "size"), "optional", !Json.bool(b, "is_required"), "dlc", false));
            }
            if (!obbs.isEmpty()) v.put("files", obbs);
            versions.add(v);
        }
        return Json.map("app", found, "versions", versions);
    }
}
