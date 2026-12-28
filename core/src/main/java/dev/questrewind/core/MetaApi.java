package dev.questrewind.core;

import java.io.IOException;
import java.net.URI;
import java.util.*;

/**
 * Client for the GraphQL service behind Meta's own store pages.
 *
 * Results are read by shape, not by exact path: any object with an id and a version code is a build. Meta moves
 * lists around between query versions, and this keeps working when it does.
 */
public class MetaApi {
    /** The store website's public token. It can browse, but it cannot download. */
    private static final String STORE_TOKEN = "OC|752908224809889|";

    private final Settings settings;

    public MetaApi(Settings s) { settings = s; }

    public static class TokenExpired extends UserError {
        TokenExpired() { super("Meta says your login has expired. Log in again to get a new token."); }
    }

    private Map<String, Object> request(String token, String body) throws IOException {
        Http.Response r = Http.send(settings.graphUrl, "access_token=" + Util.enc(token) + "&" + body);
        Map<String, Object> j;
        try { j = Json.parseObject(r.body); }
        catch (IllegalArgumentException e) { throw new IOException("Meta sent an unexpected answer (HTTP " + r.status + ")"); }
        if (Json.num(j, "error", "code") == 190) throw new TokenExpired();
        if (j.get("error") != null) throw new IOException("Meta: " + Json.str(j, "error", "message"));
        if (r.status >= 400) throw new IOException("Meta answered HTTP " + r.status);
        List<Object> errors = Json.asList(j.get("errors"));
        // GraphQL can return usable data next to errors, so only give up when there is no data at all.
        if (!errors.isEmpty() && (j.get("data") == null || onlyNulls(j.get("data")))) throw new IOException("Meta: " + Json.str(errors.get(0), "message"));
        return j;
    }

    private static boolean onlyNulls(Object data) {
        for (Object x : Json.asMap(data).values()) if (x != null) return false;
        return true;
    }

    /** Public data: use the person's login when there is one, and fall back to the store token if it is rejected. */
    private Map<String, Object> query(String name, String docId, Map<String, Object> vars) throws IOException {
        String body = "doc_id=" + Util.enc(settings.docId(name, docId)) + "&variables=" + Util.enc(Json.write(vars));
        String mine = settings.token();
        if (!mine.isEmpty()) {
            try { return request(mine, body); } catch (IOException | UserError e) { /* try as a visitor */ }
        }
        return request(STORE_TOKEN, body);
    }

    private Map<String, Object> asUser(String name, String docId, Map<String, Object> vars) throws IOException {
        String t = settings.token();
        if (t.isEmpty()) throw new UserError("Log in with your Meta account first.");
        return request(t, "doc_id=" + Util.enc(settings.docId(name, docId)) + "&variables=" + Util.enc(Json.write(vars)));
    }

    /** Checks the login and returns the account's name. */
    public String whoAmI() throws IOException {
        Object user = Json.get(asUser("currentUser", "4149322231793299", Json.map()), "data", "viewer", "user");
        if (user == null) throw new TokenExpired();
        for (String k : new String[]{"alias", "display_name", "name", "id"}) if (!Json.str(user, k).isEmpty()) return Json.str(user, k);
        return "Meta user";
    }

    public List<Map<String, Object>> library() throws IOException {
        return apps(asUser("entitlements", "4850747515044496", Json.map()));
    }

    public List<Map<String, Object>> search(String q) throws IOException {
        return apps(asUser("search", "3928907833885295", Json.map("query", q, "hmdType", settings.hmd(), "firstSearchResultItems", 50)));
    }

    public Map<String, Object> details(String appId) throws IOException {
        Object j = query("details", "4282918028433524", Json.map("itemId", appId, "first", 1, "last", null, "after", null, "before", null,
                "forward", true, "ordering", null, "ratingScores", null, "hmdType", settings.hmd()));
        for (Map<String, Object> a : apps(j)) if (appId.equals(a.get("id"))) return a;
        return null;
    }

    public List<Map<String, Object>> versions(String appId) throws IOException {
        return binaries(query("versions", "2885322071572384", Json.map("applicationID", appId)));
    }

    /** Builds that a release channel still serves. These are the ones Meta normally lets an owner download. */
    public List<Map<String, Object>> channelVersions(String appId) throws IOException {
        Object j = query("channels", "3828663700542720", Json.map("applicationID", appId));
        List<Object> channels = Json.asList(Json.get(j, "data", "node", "release_channels", "nodes"));
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        IOException failure = null;
        for (Object ch : channels) {
            try {
                Object r = query("channelBuilds", "3973666182694273", Json.map("releaseChannelID", Json.str(ch, "id")));
                for (Map<String, Object> b : binaries(r)) {
                    Map<String, Object> known = out.get(Json.str(b, "id"));
                    if (known == null) { known = b; known.put("channels", new ArrayList<Object>()); out.put(Json.str(b, "id"), known); }
                    Json.asList(known.get("channels")).add(Json.str(ch, "channel_name"));
                }
            } catch (IOException e) { failure = e; }
        }
        // A partial list would mark real builds as unavailable, so report it as a failure instead.
        if (failure != null) throw failure;
        return new ArrayList<>(out.values());
    }

    /**
     * Every file a build needs. The first query fails on apps with a lot of DLC (Beat Saber), hence the second route.
     * Returns null when neither route could say; callers must not treat that as "no extra files".
     */
    public List<Map<String, Object>> files(String appId, String binaryId, long versionCode) throws IOException {
        IOException last = null;
        try {
            Object n = Json.get(asUser("binary", "4734929166632773", Json.map("binaryID", binaryId)), "data", "node");
            if (n != null) return fileList(n, Json.asList(Json.get(n, "asset_files", "nodes")), false);
        } catch (IOException e) { last = e; }
        try {
            Object n = Json.get(asUser("binaryMore", "24072064135771905", Json.map("binaryID", binaryId)), "data", "node");
            String doc = "query ($params: AppBinaryInfoArgs!) { app_binary_info(args: $params) { info { binary { ... on AndroidBinary { id version_code "
                    + "asset_files { edges { node { ... on AssetFile { file_name uri size } } } } } } } } }";
            Map<String, Object> vars = Json.map("params", Json.map("app_params", Collections.singletonList(Json.map("app_id", appId, "version_code", String.valueOf(versionCode)))));
            Object r = request(settings.token(), "doc=" + Util.enc(doc) + "&variables=" + Util.enc(Json.write(vars)));
            for (Object info : Json.asList(Json.get(r, "data", "app_binary_info", "info"))) {
                Object b = Json.get(info, "binary");
                if (n == null || !binaryId.equals(Json.str(b, "id")) && Json.num(b, "version_code") != versionCode) continue;
                List<Object> assets = new ArrayList<>();
                for (Object e : Json.asList(Json.get(b, "asset_files", "edges"))) assets.add(Json.get(e, "node"));
                boolean storeOnly = Json.get(n, "defaultAssetFileCount", "count_up_to") != null && Json.num(n, "defaultAssetFileCount", "count_up_to") == 0
                        && Json.num(n, "languagePackAssetFileCount", "count_up_to") == 0;
                return fileList(n, assets, storeOnly);
            }
        } catch (IOException e) { last = e; }
        if (last != null) throw last;
        return null;
    }

    private static List<Map<String, Object>> fileList(Object node, List<Object> assets, boolean allDlc) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        seen.add(Json.str(node, "id"));
        Object obb = Json.get(node, "obb_binary");
        if (obb != null && !Json.str(obb, "id").isEmpty()) {
            seen.add(Json.str(obb, "id"));
            out.add(Json.map("id", Json.str(obb, "id"), "name", Json.str(obb, "file_name"), "size", Json.num(obb, "size"), "optional", false, "dlc", false));
        }
        for (Object a : assets) {
            String id = Json.str(a, "id");
            if (id.isEmpty()) id = idFromUri(Json.str(a, "uri"));
            if (id.isEmpty() || !seen.add(id)) continue;
            String name = Json.str(a, "file_name");
            // Meta sometimes lists the APK itself again as an asset.
            if (name.toLowerCase(Locale.ROOT).endsWith(".apk")) continue;
            boolean dlc = allDlc || Json.get(a, "iap_item") != null || "STORE".equals(Json.str(a, "asset_file_type"));
            boolean required = !dlc && (Json.get(a, "is_required") == null || Json.bool(a, "is_required"));
            out.add(Json.map("id", id, "name", name, "size", Json.num(a, "size"), "optional", !required, "dlc", dlc));
        }
        return out;
    }

    static String idFromUri(String uri) {
        try {
            String q = URI.create(uri).getRawQuery();
            if (q != null) for (String p : q.split("&")) if (p.startsWith("id=") && p.substring(3).matches("\\d+")) return p.substring(3);
        } catch (IllegalArgumentException ignored) { /* not a usable link */ }
        return "";
    }

    static List<Map<String, Object>> binaries(Object root) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        collectBinaries(root, out);
        return new ArrayList<>(out.values());
    }

    private static void collectBinaries(Object o, Map<String, Map<String, Object>> out) {
        if (o instanceof List) { for (Object x : (List<?>) o) collectBinaries(x, out); return; }
        if (!(o instanceof Map)) return;
        long code = Math.max(Json.num(o, "version_code"), Json.num(o, "versionCode"));
        String id = Json.str(o, "id");
        if (code > 0 && id.matches("\\d+") && !out.containsKey(id)) out.put(id, version(o, id, code));
        for (Object x : ((Map<?, ?>) o).values()) collectBinaries(x, out);
    }

    static Map<String, Object> version(Object o, String id, long code) {
        String log = Json.str(o, "change_log");
        if (log.isEmpty()) log = Json.str(o, "changeLog");
        long size = Json.num(o, "size");
        return Json.map("id", id, "version", Json.str(o, "version"), "versionCode", code, "created", Json.num(o, "created_date"),
                "size", size > 0 ? size : Json.num(o, "required_space"), "changelog", log, "package", Json.str(o, "package_name"));
    }

    static List<Map<String, Object>> apps(Object root) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        collectApps(root, out);
        return new ArrayList<>(out.values());
    }

    private static void collectApps(Object o, Map<String, Map<String, Object>> out) {
        if (o instanceof List) { for (Object x : (List<?>) o) collectApps(x, out); return; }
        if (!(o instanceof Map)) return;
        String id = Json.str(o, "id"), name = Json.str(o, "display_name"), type = Json.str(o, "__typename");
        boolean app = type.isEmpty() ? Json.get(o, "platform") != null || Json.get(o, "cover_landscape_image") != null || Json.get(o, "cover_square_image") != null || Json.get(o, "release_channels") != null
                : "Application".equals(type);
        if (app && !name.isEmpty() && id.matches("\\d+") && !out.containsKey(id)) {
            String img = "";
            for (String k : new String[]{"cover_landscape_image", "cover_square_image", "cover_portrait_image"}) if (img.isEmpty()) img = Json.str(o, k, "uri");
            String pkg = Json.str(o, "package_name");
            if (pkg.isEmpty()) pkg = Json.str(o, "latest_supported_binary", "package_name");
            out.put(id, Json.map("id", id, "name", name, "package", pkg, "img", img, "platform", Json.str(o, "platform"),
                    "publisher", Json.str(o, "publisher_name"), "description", Json.str(o, "display_long_description")));
        }
        for (Object x : ((Map<?, ?>) o).values()) collectApps(x, out);
    }
}
