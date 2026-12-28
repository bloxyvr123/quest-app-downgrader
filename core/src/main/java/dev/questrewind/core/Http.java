package dev.questrewind.core;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

final class Http {
    private Http() { }

    static final String AGENT = "QuestRewind/1.0";

    static final class Response {
        int status;
        String body;
    }

    static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", AGENT);
        return c;
    }

    static Response send(String url, String form) throws IOException {
        HttpURLConnection c = open(url);
        try {
            if (form != null) {
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                try (OutputStream o = c.getOutputStream()) { o.write(form.getBytes(StandardCharsets.UTF_8)); }
            }
            Response r = new Response();
            r.status = c.getResponseCode();
            try (InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream()) {
                r.body = in == null ? "" : new String(Util.readAll(in, 64L << 20), StandardCharsets.UTF_8);
            }
            return r;
        } finally { c.disconnect(); }
    }
}
