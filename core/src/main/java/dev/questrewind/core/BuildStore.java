package dev.questrewind.core;

import java.io.*;
import java.util.*;
import java.util.zip.*;

/**
 * Builds kept on disk: downloads, backups and imports. Each is a plain folder (app/, obb/, data/, build.json),
 * so it stays usable without this program.
 */
public class BuildStore {
    private final File root;
    private final File staging;

    public BuildStore(File home) {
        root = new File(home, "builds");
        staging = new File(home, "staging");
        root.mkdirs();
        // Anything here was cut off by a crash or shutdown and never became a build.
        Util.delete(staging);
        staging.mkdirs();
    }

    public File root() { return root; }

    public File stage() {
        File d = new File(staging, UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        new File(d, "app").mkdirs();
        return d;
    }

    /** Checks a staged folder and files it. The APK itself decides the package and version, not the label it came with. */
    public Map<String, Object> add(File staged, String kind, String name, Map<String, Object> extra) throws IOException {
        File base = new File(staged, "app/base.apk");
        ApkInfo info = ApkInfo.read(base);
        File[] apks = new File(staged, "app").listFiles();
        if (apks != null) for (File f : apks) {
            ApkInfo s = ApkInfo.read(f);
            if (!s.packageName.equals(info.packageName) || s.versionCode != info.versionCode) throw new UserError("The files of this build do not belong together.");
        }
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        File data = new File(staged, "data");
        Map<String, Object> m = Json.map("id", id, "package", info.packageName, "name", name == null || name.isEmpty() ? info.packageName : name,
                "version", info.versionName, "versionCode", info.versionCode, "kind", kind, "created", System.currentTimeMillis(),
                "sha256", Util.sha256(base), "obb", new ArrayList<Object>(names(new File(staged, "obb"))), "hasData", data.isDirectory(), "size", Util.size(staged));
        if (extra != null) m.putAll(extra);
        Util.writeText(new File(staged, "build.json"), Json.write(m));
        File dest = new File(new File(root, info.packageName), info.versionCode + "_" + id);
        dest.getParentFile().mkdirs();
        if (!staged.renameTo(dest)) {
            copyTree(staged, dest);
            Util.delete(staged);
        }
        return m;
    }

    private static void copyTree(File a, File b) throws IOException {
        if (a.isDirectory()) {
            b.mkdirs();
            File[] l = a.listFiles();
            if (l != null) for (File c : l) copyTree(c, new File(b, c.getName()));
        } else Util.copyFile(a, b);
    }

    private static List<String> names(File d) {
        String[] l = d.list();
        List<String> r = l == null ? new ArrayList<String>() : new ArrayList<>(Arrays.asList(l));
        Collections.sort(r);
        return r;
    }

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        File[] pkgs = root.listFiles();
        if (pkgs != null) for (File p : pkgs) {
            File[] dirs = p.listFiles();
            if (dirs != null) for (File d : dirs) {
                try { out.add(Json.parseObject(Util.readText(new File(d, "build.json")))); }
                catch (IOException | IllegalArgumentException e) { /* not one of our folders */ }
            }
        }
        Collections.sort(out, new Comparator<Map<String, Object>>() {
            public int compare(Map<String, Object> a, Map<String, Object> b) { return Long.compare(Json.num(b, "created"), Json.num(a, "created")); }
        });
        return out;
    }

    public File dir(String id) {
        if (id != null && id.matches("[a-f0-9]{12}")) {
            File[] pkgs = root.listFiles();
            if (pkgs != null) for (File p : pkgs) {
                File[] dirs = p.listFiles();
                if (dirs != null) for (File d : dirs) if (d.getName().endsWith("_" + id)) return d;
            }
        }
        throw new UserError("That build is no longer in your library.");
    }

    public Map<String, Object> get(String id) throws IOException { return Json.parseObject(Util.readText(new File(dir(id), "build.json"))); }

    public static List<File> apks(File dir) {
        List<File> l = new ArrayList<>();
        l.add(new File(dir, "app/base.apk"));
        for (String n : names(new File(dir, "app"))) if (!n.equals("base.apk")) l.add(new File(dir, "app/" + n));
        return l;
    }

    public static List<File> obbs(File dir) {
        List<File> l = new ArrayList<>();
        for (String n : names(new File(dir, "obb"))) l.add(new File(dir, "obb/" + n));
        return l;
    }

    /** Detects a file that rotted or was edited since it was stored. */
    public void verify(String id) throws IOException {
        Map<String, Object> m = get(id);
        File d = dir(id);
        File base = new File(d, "app/base.apk");
        if (!base.isFile() || !Util.sha256(base).equals(Json.str(m, "sha256"))) throw new UserError("The stored APK is damaged or was changed. Download it again.");
        for (Object o : Json.asList(m.get("obb"))) if (!new File(d, "obb/" + o).exists()) throw new UserError("A game data file is missing from this build: " + o);
    }

    public void note(String id, String note) throws IOException {
        Map<String, Object> m = get(id);
        m.put("note", note.length() > 500 ? note.substring(0, 500) : note);
        Util.writeText(new File(dir(id), "build.json"), Json.write(m));
    }

    public void delete(String id) { Util.delete(dir(id)); }

    /** Accepts a bare APK or a .zip made by export(). */
    public Map<String, Object> importFile(InputStream in, String fileName) throws IOException {
        File s = stage();
        try {
            File f = new File(s, "upload.tmp");
            try (OutputStream o = new FileOutputStream(f)) { Util.copy(in, o); }
            String name = fileName.replaceAll("(?i)\\.(apk|zip)$", "");
            Map<String, Object> extra = Json.map();
            boolean bundle;
            try (ZipFile z = new ZipFile(f)) {
                bundle = z.getEntry("app/base.apk") != null;
                if (bundle) {
                    ZipEntry meta = z.getEntry("build.json");
                    if (meta != null) try (InputStream mi = z.getInputStream(meta)) {
                        Map<String, Object> m = Json.parseObject(new String(Util.readAll(mi, 1 << 20), "UTF-8"));
                        name = Json.str(m, "name");
                        extra.put("note", Json.str(m, "note"));
                    } catch (IllegalArgumentException ignored) { /* the label is optional */ }
                    unzip(z, s);
                }
            } catch (ZipException e) { throw new UserError("That file is damaged, or is not an APK or an exported build."); }
            if (bundle) f.delete();
            else if (!f.renameTo(new File(s, "app/base.apk"))) throw new IOException("Could not store the file");
            return add(s, "import", name, extra);
        } finally { Util.delete(s); }
    }

    private static void unzip(ZipFile z, File into) throws IOException {
        String top = into.getCanonicalPath() + File.separator;
        Enumeration<? extends ZipEntry> en = z.entries();
        while (en.hasMoreElements()) {
            ZipEntry e = en.nextElement();
            String n = e.getName();
            if (e.isDirectory() || !(n.matches("(app|obb)/[^/\\\\]+") || n.startsWith("data/"))) continue;
            File t = new File(into, n);
            // An archive from someone else could hold "data/../../x"; never write outside the staging folder.
            if (!t.getCanonicalPath().startsWith(top)) throw new UserError("This archive contains unsafe file names.");
            t.getParentFile().mkdirs();
            try (InputStream in = z.getInputStream(e); OutputStream o = new FileOutputStream(t)) { Util.copy(in, o); }
        }
    }

    public void export(String id, OutputStream out) throws IOException {
        ZipOutputStream z = new ZipOutputStream(out);
        z.setLevel(Deflater.NO_COMPRESSION);
        File d = dir(id);
        zip(z, d, "");
        z.finish();
    }

    private static void zip(ZipOutputStream z, File f, String path) throws IOException {
        File[] l = f.listFiles();
        if (l == null) return;
        for (File c : l) {
            if (c.isDirectory()) { zip(z, c, path + c.getName() + "/"); continue; }
            z.putNextEntry(new ZipEntry(path + c.getName()));
            try (InputStream in = new FileInputStream(c)) { Util.copy(in, z); }
            z.closeEntry();
        }
    }
}
