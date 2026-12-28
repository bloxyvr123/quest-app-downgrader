package dev.questrewind.core;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.security.SecureRandom;
import java.util.*;

/** Settings on disk. The Meta token stays here and is never returned by the API. */
public class Settings {
    /** Where Meta's services live. Only tests replace these; the UI cannot, because the token is sent there. */
    public String graphUrl = "https://graph.oculus.com/graphql";
    public String cdnUrl = "https://securecdn.oculus.com/binaries/download/";

    private final File file;
    private final Map<String, Object> v;

    public Settings(File home) throws IOException {
        file = new File(home, "settings.json");
        Map<String, Object> m = new LinkedHashMap<>();
        if (file.exists()) {
            try { m = Json.parseObject(Util.readText(file)); }
            catch (IllegalArgumentException e) { file.renameTo(new File(home, "settings.broken.json")); }
        }
        v = m;
        if (Json.str(v, "key").isEmpty()) {
            byte[] b = new byte[24];
            new SecureRandom().nextBytes(b);
            v.put("key", Util.hex(b));
            save();
        }
    }

    private void save() throws IOException { Util.writeText(file, Json.write(v)); }

    public synchronized String key() { return Json.str(v, "key"); }
    public synchronized String token() { return Json.str(v, "token"); }
    public synchronized String adbPath() { return Json.str(v, "adbPath"); }
    public synchronized String hmd() { return def("hmd", "EUREKA"); }
    public synchronized String oculusDb() { return def("oculusDb", "https://oculusdb.rui2015.me"); }
    public synchronized boolean useOculusDb() { return !Boolean.FALSE.equals(v.get("useOculusDb")); }
    public synchronized int connections() { return (int) Math.max(1, Math.min(16, v.get("connections") == null ? 6 : Json.num(v, "connections"))); }
    public synchronized int checkHours() { return (int) Math.max(0, Math.min(168, v.get("checkHours") == null ? 6 : Json.num(v, "checkHours"))); }

    /** Meta changes its query ids now and then. "docIds" in settings.json overrides one without a new release. */
    public synchronized String docId(String name, String fallback) {
        String o = Json.str(v, "docIds", name);
        return o.isEmpty() ? fallback : o;
    }

    private String def(String k, String d) { String x = Json.str(v, k); return x.isEmpty() ? d : x; }

    public synchronized void set(String k, Object val) throws IOException { v.put(k, val); save(); }

    public synchronized void setToken(String raw) throws IOException {
        String t = raw == null ? "" : raw.trim();
        // People paste the whole cookie, a quoted value, or a URL-encoded one. Accept all three.
        int at = t.indexOf("oc_ac_at=");
        if (at >= 0) t = t.substring(at + 9);
        int semi = t.indexOf(';');
        if (semi >= 0) t = t.substring(0, semi);
        t = t.replace("\"", "").trim();
        if (t.contains("%")) {
            try { t = java.net.URLDecoder.decode(t, "UTF-8"); }
            catch (IllegalArgumentException e) { throw new UserError("That token looks damaged. Copy it again."); }
        }
        if (!t.isEmpty()) {
            if (t.contains("|")) throw new UserError("That is an app's token, not yours. Copy the value of the oc_ac_at cookie while you are logged in.");
            if (t.length() < 20 || !t.matches("[A-Za-z0-9_\\-.]+")) throw new UserError("That does not look like a Meta token. Copy the whole value of the oc_ac_at cookie.");
        }
        set("token", t);
    }

    public synchronized void update(Map<String, Object> in) throws IOException {
        Map<String, Object> next = new LinkedHashMap<>();
        for (String k : new String[]{"useOculusDb", "connections", "checkHours", "hmd", "adbPath", "oculusDb"}) if (in.containsKey(k)) next.put(k, in.get(k));
        if (next.containsKey("hmd") && !Json.str(next, "hmd").matches("[A-Z_0-9]{3,30}")) throw new UserError("Unknown headset type.");
        String db = Json.str(next, "oculusDb");
        if (!db.isEmpty()) {
            try {
                URI u = URI.create(db);
                boolean local = "127.0.0.1".equals(u.getHost()) || "localhost".equals(u.getHost());
                if (u.getHost() == null || !("https".equals(u.getScheme()) || (local && "http".equals(u.getScheme())))) throw new IllegalArgumentException();
            } catch (IllegalArgumentException e) { throw new UserError("The OculusDB address must start with https://"); }
            next.put("oculusDb", db.replaceAll("/+$", ""));
        }
        v.putAll(next);
        save();
    }

    public synchronized Map<String, Object> view() {
        return Json.map("loggedIn", !token().isEmpty(), "useOculusDb", useOculusDb(), "oculusDb", oculusDb(), "connections", connections(),
                "checkHours", checkHours(), "hmd", hmd(), "adbPath", adbPath());
    }
}
