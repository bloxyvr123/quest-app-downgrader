package dev.questrewind.core;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Minimal HTTP server for the UI. Android has no built-in one, and this is all the app needs. */
public class WebServer implements Closeable {
    public static final class Request {
        public String method, path;
        public final Map<String, String> query = new HashMap<>();
        public final Map<String, String> headers = new HashMap<>();
        public InputStream body;

        public Map<String, Object> json() throws IOException {
            byte[] b = Util.readAll(body, 64L << 20);
            return b.length == 0 ? Json.map() : Json.parseObject(new String(b, StandardCharsets.UTF_8));
        }
    }

    public interface Stream { void to(OutputStream out) throws IOException; }

    public static final class Response {
        final int status;
        final String type;
        final byte[] bytes;
        String download;
        Stream stream;
        public Response(int s, String t, byte[] b) { status = s; type = t; bytes = b; }
        public static Response json(int s, Object o) { return new Response(s, "application/json; charset=utf-8", Json.write(o).getBytes(StandardCharsets.UTF_8)); }
        public static Response file(String name, Stream st) {
            Response r = new Response(200, "application/octet-stream", null);
            r.download = Util.safeName(name);
            r.stream = st;
            return r;
        }
    }

    public interface Handler { Response handle(Request r) throws Exception; }

    private final ServerSocket socket;
    private final Handler handler;
    private final ExecutorService pool = Executors.newCachedThreadPool(Downloader.daemon("web"));

    public WebServer(InetAddress bind, int port, Handler h) throws IOException {
        socket = new ServerSocket(port, 50, bind);
        handler = h;
        Downloader.daemon("web-accept").newThread(new Runnable() {
            public void run() {
                while (!socket.isClosed()) try {
                    final Socket s = socket.accept();
                    pool.submit(new Runnable() { public void run() { serve(s); } });
                } catch (IOException e) { /* closed, or a client that left early */ }
            }
        }).start();
    }

    public int port() { return socket.getLocalPort(); }

    @Override public void close() throws IOException { socket.close(); pool.shutdownNow(); }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') {
            if (c != '\r') b.append((char) c);
            if (b.length() > 16384) throw new IOException("Header is too long");
        }
        return c < 0 && b.length() == 0 ? null : b.toString();
    }

    private void serve(Socket s) {
        try {
            s.setSoTimeout(60000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            String first = line(in);
            if (first == null) return;
            String[] p = first.split(" ");
            if (p.length != 3) return;
            Request r = new Request();
            r.method = p[0];
            int q = p[1].indexOf('?');
            r.path = URLDecoder.decode(q < 0 ? p[1] : p[1].substring(0, q), "UTF-8");
            if (q >= 0) for (String kv : p[1].substring(q + 1).split("&")) {
                int e = kv.indexOf('=');
                if (e > 0) r.query.put(kv.substring(0, e), URLDecoder.decode(kv.substring(e + 1), "UTF-8"));
            }
            String h;
            while ((h = line(in)) != null && !h.isEmpty()) {
                if (r.headers.size() > 100) return;
                int c = h.indexOf(':');
                if (c > 0) r.headers.put(h.substring(0, c).trim().toLowerCase(Locale.ROOT), h.substring(c + 1).trim());
            }
            String len = r.headers.get("content-length");
            final long[] left = {len == null ? 0 : Long.parseLong(len)};
            if ("100-continue".equalsIgnoreCase(r.headers.get("expect"))) s.getOutputStream().write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            final InputStream raw = in;
            r.body = new InputStream() {
                @Override public int read() throws IOException { byte[] b = new byte[1]; return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff; }
                @Override public int read(byte[] b, int o, int n) throws IOException {
                    if (left[0] <= 0) return -1;
                    int k = raw.read(b, o, (int) Math.min(n, left[0]));
                    if (k < 0) throw new EOFException("The upload was cut off");
                    left[0] -= k;
                    return k;
                }
            };
            Response a;
            try { a = handler.handle(r); }
            catch (UserError | IllegalArgumentException e) { a = Response.json(400, Json.map("error", Util.message(e))); }
            catch (Exception e) { a = Response.json(500, Json.map("error", Util.message(e))); }
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            StringBuilder b = new StringBuilder("HTTP/1.1 " + a.status + " x\r\nContent-Type: " + a.type + "\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\n"
                    + "Content-Security-Policy: default-src 'self'; img-src 'self' https: data:; style-src 'self' 'unsafe-inline'\r\n");
            if (a.bytes != null) b.append("Content-Length: ").append(a.bytes.length).append("\r\n");
            if (a.download != null) b.append("Content-Disposition: attachment; filename=\"").append(a.download).append("\"\r\n");
            out.write(b.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
            if (!"HEAD".equals(r.method)) { if (a.bytes != null) out.write(a.bytes); else a.stream.to(out); }
            out.flush();
            s.shutdownOutput();
            // Read off what is left of a rejected upload, or the browser reports a reset instead of our error.
            byte[] junk = new byte[65536];
            while (left[0] > 0 && r.body.read(junk) > 0) { /* discard */ }
        } catch (IOException | RuntimeException e) { /* the browser went away */ }
        finally { try { s.close(); } catch (IOException ignored) { /* already closed */ } }
    }
}
