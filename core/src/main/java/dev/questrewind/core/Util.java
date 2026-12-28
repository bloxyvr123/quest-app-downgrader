package dev.questrewind.core;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.regex.Pattern;

public final class Util {
    private Util() { }

    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+");
    private static final Pattern SECRET = Pattern.compile("(access_token=|\"access_token\"\\s*:\\s*\"|token=)[^&\\s\"]+");

    public static boolean isPackage(String p) { return p != null && p.length() < 256 && PACKAGE.matcher(p).matches(); }

    /** Package names end up in shell commands and paths, so nothing else is allowed through. */
    public static String requirePackage(String p) {
        if (!isPackage(p)) throw new UserError("Not a valid package name: " + p);
        return p;
    }

    /** Reduces a server- or user-supplied name to one safe path component. */
    public static String safeName(String n) {
        String r = n == null ? "" : n.replaceAll("[^A-Za-z0-9._ -]", "_").trim();
        while (r.startsWith(".")) r = "_" + r.substring(1);
        if (r.length() > 180) r = r.substring(r.length() - 180);
        return r.isEmpty() ? "file" : r;
    }

    public static String redact(String s) { return s == null ? "" : SECRET.matcher(s).replaceAll("$1[hidden]"); }

    public static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (UnsupportedEncodingException e) { throw new IllegalStateException(e); }
    }

    public static byte[] readAll(InputStream in, long max) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        int n;
        while ((n = in.read(b)) > 0) {
            o.write(b, 0, n);
            if (o.size() > max) throw new IOException("Response is too large");
        }
        return o.toByteArray();
    }

    public static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] b = new byte[1 << 16];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
    }

    public static void copyFile(File from, File to) throws IOException {
        to.getParentFile().mkdirs();
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) { copy(in, out); }
    }

    public static String readText(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) { return new String(readAll(in, 256L << 20), StandardCharsets.UTF_8); }
    }

    /** Writes to a sibling file and renames, so a crash never leaves a half-written database. */
    public static void writeText(File f, String text) throws IOException {
        f.getParentFile().mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        Files.deleteIfExists(tmp.toPath());
        try {
            Files.createFile(tmp.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException windows) { /* the user profile folder is already private there */ }
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
            o.getFD().sync();
        }
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    public static String sha256(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) d.update(b, 0, n);
            return hex(d.digest());
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    public static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }

    public static long size(File f) {
        if (f.isFile()) return f.length();
        long t = 0;
        File[] l = f.listFiles();
        if (l != null) for (File c : l) t += size(c);
        return t;
    }

    public static void delete(File f) {
        if (!Files.isSymbolicLink(f.toPath())) {
            File[] l = f.listFiles();
            if (l != null) for (File c : l) delete(c);
        }
        f.delete();
    }

    public static String message(Throwable t) {
        String m = t.getMessage();
        if (t instanceof UnknownHostException) m = "Could not reach " + m + ". Check your internet connection.";
        else if (t instanceof SocketTimeoutException) m = "The connection timed out.";
        return redact(m == null || m.isEmpty() ? t.getClass().getSimpleName() : m);
    }
}
