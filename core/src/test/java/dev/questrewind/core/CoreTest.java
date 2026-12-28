package dev.questrewind.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.*;

import static dev.questrewind.core.Fakes.*;
import static org.junit.jupiter.api.Assertions.*;

class CoreTest {
    static final String APP = "1234567890";
    @TempDir File home;
    Services net;
    Settings settings;
    Headset headset = new Headset();
    App app;

    @BeforeEach void up() throws Exception {
        Downloader.CHUNK = 64 << 10;
        Downloader.RETRY_MS = 10;
        net = new Services();
        settings = net.settings(home);
        settings.setToken(TOKEN);
        for (long c : new long[]{3, 5}) { net.live.put(c, c * 100 + ""); net.files.put(c * 100 + "", apk(PKG, c, "1." + c, null, 700_000)); }
        app = new App(home, settings, headset);
    }

    @AfterEach void down() throws Exception { app.close(); net.close(); }

    Map<String, Object> await(String id, String... until) throws Exception {
        for (int i = 0; i < 1000; i++) {
            for (Object d : app.downloads.list()) if (Json.str(d, "id").equals(id) && List.of(until).contains(Json.str(d, "status"))) return Json.asMap(d);
            Thread.sleep(10);
        }
        return fail("Timed out: " + app.downloads.list());
    }

    Map<String, Object> download(String version, boolean dlc) throws Exception { return await(Json.str(app.downloads.start(APP, version, dlc), "id"), "done", "failed"); }

    Switcher switcher() { return new Switcher(headset, app.store); }

    String stored(long code) throws Exception {
        File s = app.store.stage();
        Files.write(new File(s, "app/base.apk").toPath(), apk(PKG, code, "1." + code, null, 1000));
        return Json.str(app.store.add(s, "download", "Example", null), "id");
    }

    // ---- tokens and settings ----

    @Test void acceptsEveryWayPeoplePasteTheCookie() throws Exception {
        for (String s : new String[]{TOKEN, " \"" + TOKEN + "\" ", "oc_ac_at=" + TOKEN + "; Path=/", "a=b; oc_ac_at=" + TOKEN}) { settings.setToken(s); assertEquals(TOKEN, settings.token()); }
        // QAVS only took FRL tokens, which is why it stopped working. Any user token is fine here.
        settings.setToken("FRL" + TOKEN);
        assertThrows(UserError.class, () -> settings.setToken("OC|752908224809889|"));
        assertThrows(UserError.class, () -> settings.setToken("hello"));
    }

    @Test void tokenIsNeitherShownNorSentToOculusDb() throws Exception {
        app.refresh(APP);
        assertFalse(Json.write(settings.view()).contains(TOKEN));
        assertFalse(net.oculusDbRequests.isEmpty());
        assertFalse(net.oculusDbRequests.toString().contains(TOKEN));
        assertFalse(Util.redact("https://x/?id=1&access_token=" + TOKEN + "&b=1").contains(TOKEN));
    }

    @Test void uiCannotRedirectTheToken() throws Exception {
        settings.update(Json.map("graphUrl", "https://evil.example", "cdnUrl", "https://evil.example"));
        assertFalse(Util.readText(new File(home, "settings.json")).contains("evil"));
        assertThrows(UserError.class, () -> settings.update(Json.map("oculusDb", "http://evil.example")));
    }

    // ---- catalog ----

    @Test void mergesSourcesAndMarksAvailability() throws Exception {
        Map<String, Object> a = Json.asMap(app.refresh(APP).get("app"));
        assertEquals("Example Game", a.get("name"));
        assertEquals(PKG, a.get("package"));
        List<Object> v = Json.asList(a.get("versions"));
        assertEquals(List.of(5L, 3L, 1L), v.stream().map(x -> Json.num(x, "versionCode")).toList());
        assertTrue(Json.bool(v.get(0), "available"));
        assertFalse(Json.bool(v.get(2), "available"));
        assertEquals("Notes 3", Json.str(v.get(1), "changelog"));
        assertEquals(1600000000L, Json.num(v.get(1), "created"));
    }

    @Test void worksWithoutOculusDbAndNeverForgets() throws Exception {
        app.refresh(APP);
        net.oculusDbUp = false;
        net.live.remove(3L);
        net.live.put(7L, "700");
        Map<String, Object> r = app.refresh(APP);
        assertTrue(Json.asMap(r.get("problems")).containsKey("OculusDB"));
        assertEquals(1L, Json.num(r, "new"));
        assertEquals(4, Json.asList(Json.get(r, "app", "versions")).size());
        assertEquals(1, app.catalog.events().size());
        assertEquals(4, Json.asList(new Catalog(home).app(APP).get("versions")).size());
    }

    @Test void aFailedChannelLookupDoesNotMarkVersionsUnavailable() throws Exception {
        app.refresh(APP);
        net.brokenDocs.add("3828663700542720");
        assertTrue(Json.bool(Json.asList(Json.get(app.refresh(APP), "app", "versions")).get(0), "available"));
    }

    @Test void fallsBackToTheStoreTokenWhenTheLoginExpired() throws Exception {
        settings.setToken("expiredexpiredexpiredexpired");
        assertEquals(3, Json.asList(Json.get(app.refresh(APP), "app", "versions")).size());
    }

    @Test void catalogsCanBeShared(@TempDir File other) throws Exception {
        app.refresh(APP);
        Catalog c = new Catalog(other);
        assertEquals(3, c.importFrom(Json.parseObject(app.catalog.exportText())));
        assertEquals(0, c.importFrom(Json.parseObject(app.catalog.exportText())));
        assertThrows(UserError.class, () -> c.importFrom(Json.map("x", 1)));
    }

    @Test void visitorsCanSearchWithoutAWarning() throws Exception {
        assertEquals(2, Json.asList(app.search("example").get("results")).size());
        settings.setToken("");
        Map<String, Object> r = app.search("example");
        assertEquals(1, Json.asList(r.get("results")).size());
        assertTrue(Json.asMap(r.get("problems")).isEmpty());
        settings.update(Json.map("useOculusDb", false));
        assertThrows(UserError.class, () -> app.search("example"));
    }

    @Test void archivesNewVersionsWhenAsked() throws Exception {
        app.refresh(APP);
        app.catalog.flag(APP, "archive", true);
        net.live.put(7L, "700");
        net.files.put("700", apk(PKG, 7, "1.7", null, 1000));
        app.refresh(APP);
        assertEquals("done", await(Json.str(app.downloads.list().get(0), "id"), "done", "failed").get("status"));
    }

    // ---- downloads ----

    @Test void downloadsApkAndGameDataThroughDroppedConnections() throws Exception {
        app.refresh(APP);
        byte[] obb = new byte[300_000];
        new Random(1).nextBytes(obb);
        net.files.put("9001", obb);
        net.assets = "[{\"id\":\"9001\",\"file_name\":\"main.3.obb\",\"is_required\":true,\"asset_file_type\":\"DEFAULT\"},{\"id\":\"9002\",\"file_name\":\"song.dlc\",\"asset_file_type\":\"STORE\"}]";
        net.drops.set(4);
        Map<String, Object> d = download("300", false);
        assertEquals("done", d.get("status"), d.toString());
        assertEquals(d.get("total"), d.get("done"));
        File dir = app.store.dir(Json.str(d, "buildId"));
        assertArrayEquals(net.files.get("300"), Files.readAllBytes(new File(dir, "app/base.apk").toPath()));
        assertArrayEquals(obb, Files.readAllBytes(new File(dir, "obb/main.3.obb").toPath()));
        assertEquals(1, new File(dir, "obb").list().length);
        assertEquals(0, new File(home, "downloads").list().length);
    }

    @Test void dlcTheAccountDoesNotOwnIsSkipped() throws Exception {
        app.refresh(APP);
        net.assets = "[{\"id\":\"9001\",\"file_name\":\"a.dlc\",\"asset_file_type\":\"STORE\"},{\"id\":\"9002\",\"file_name\":\"b.dlc\",\"asset_file_type\":\"STORE\"}]";
        net.files.put("9001", new byte[5000]);
        net.files.put("9002", new byte[5000]);
        net.forbidden.add("9002");
        Map<String, Object> d = download("300", true);
        assertEquals("done", d.get("status"), d.toString());
        assertArrayEquals(new String[]{"a.dlc"}, new File(app.store.dir(Json.str(d, "buildId")), "obb").list());
    }

    @Test void refusalsAreExplainedAndNotRetried() throws Exception {
        app.refresh(APP);
        net.forbidden.add("300");
        Map<String, Object> d = download("300", false);
        assertEquals("failed", d.get("status"));
        assertTrue(Json.str(d, "error").contains("does not own"));
        assertEquals(1, net.cdnHits.get());
        assertTrue(app.store.list().isEmpty());
    }

    @Test void aMissingFileListIsAWarningNotSilence() throws Exception {
        app.refresh(APP);
        net.brokenDocs.addAll(List.of("4734929166632773", "24072064135771905"));
        Map<String, Object> d = download("300", false);
        assertEquals("done", d.get("status"));
        assertTrue(Json.str(app.store.get(Json.str(d, "buildId")), "warning").contains("OBB"));
    }

    @Test void theWrongVersionIsRejected() throws Exception {
        app.refresh(APP);
        net.files.put("300", net.files.get("500"));
        assertTrue(Json.str(download("300", false), "error").contains("instead of 3"));
        assertTrue(app.store.list().isEmpty());
    }

    @Test void worksWithoutRangeSupport() throws Exception {
        app.refresh(APP);
        net.ranges = false;
        assertEquals("done", download("300", false).get("status"));
    }

    @Test void resumesAfterPauseAndRestart() throws Exception {
        app.refresh(APP);
        net.delay = 40;
        settings.set("connections", 1);
        String id = Json.str(app.downloads.start(APP, "300", false), "id");
        while (Json.num(app.downloads.list().get(0), "done") < 200_000) Thread.sleep(5);
        app.downloads.pause(id);
        long kept = Json.num(await(id, "paused"), "done");
        assertTrue(kept < 700_000);
        app.close();
        app = new App(home, settings, headset);
        assertEquals("paused", Json.str(app.downloads.list().get(0), "status"));
        int before = net.cdnHits.get();
        app.downloads.resume(id);
        Map<String, Object> d = await(id, "done", "failed");
        assertEquals("done", d.get("status"), d.toString());
        assertTrue(net.cdnHits.get() - before < 11, "finished chunks must not be fetched again");
        assertArrayEquals(net.files.get("300"), Files.readAllBytes(new File(app.store.dir(Json.str(d, "buildId")), "app/base.apk").toPath()));
    }

    // ---- switching versions ----

    @Test void goingBackKeepsABackupAndData() throws Exception {
        String old = stored(3);
        headset.has(5, apk(PKG, 5, "1.5", null, 1000));
        headset.obb.put("main.obb", new byte[]{1});
        headset.data.put("save.dat", new byte[]{2});
        switcher().install(old, true, false, true, s -> { });
        assertEquals(3, headset.code);
        assertArrayEquals(new byte[]{2}, headset.data.get("save.dat"));
        Map<String, Object> auto = app.store.list().stream().filter(b -> "auto".equals(b.get("kind"))).findFirst().orElseThrow();
        assertEquals(5L, Json.num(auto, "versionCode"));
        assertEquals(List.of("main.obb"), auto.get("obb"));
        assertTrue(Json.bool(auto, "hasData"));
    }

    @Test void nothingIsRemovedWhenTheBackupFails() throws Exception {
        String old = stored(3);
        headset.has(5, apk(PKG, 5, "1.5", null, 1000));
        headset.failPull = true;
        assertThrows(IOException.class, () -> switcher().install(old, true, false, true, s -> { }));
        assertEquals(List.of("pull"), headset.calls);
        assertEquals(5, headset.code);
    }

    @Test void aFailedInstallPutsTheOldVersionBack() throws Exception {
        String old = stored(3);
        headset.has(5, apk(PKG, 5, "1.5", null, 1000));
        headset.obb.put("main.obb", new byte[]{1});
        headset.data.put("save.dat", new byte[]{2});
        headset.refuse.add(3L);
        IOException e = assertThrows(IOException.class, () -> switcher().install(old, true, false, true, s -> { }));
        assertTrue(e.getMessage().contains("put back"));
        assertEquals(5, headset.code);
        assertEquals(Set.of("main.obb"), headset.obb.keySet());
        assertEquals(Set.of("save.dat"), headset.data.keySet());
    }

    @Test void aDamagedBuildIsCaughtBeforeAnythingIsRemoved() throws Exception {
        String old = stored(3);
        Files.write(new File(app.store.dir(old), "app/base.apk").toPath(), new byte[]{0}, java.nio.file.StandardOpenOption.APPEND);
        headset.has(5, apk(PKG, 5, "1.5", null, 1000));
        assertThrows(UserError.class, () -> switcher().install(old, true, false, true, s -> { }));
        assertTrue(headset.calls.isEmpty());
    }

    @Test void updatesDoNotUninstallAndSignatureClashesAreExplained() throws Exception {
        String next = stored(7);
        headset.has(5, apk(PKG, 5, "1.5", null, 1000));
        headset.otherSignature = true;
        assertTrue(assertThrows(UserError.class, () -> switcher().install(next, true, false, true, s -> { })).getMessage().contains("Clean install"));
        assertFalse(headset.calls.contains("uninstall"));
        switcher().install(next, true, true, true, s -> { });
        assertEquals(7, headset.code);
    }

    // ---- library files ----

    @Test void exportsAndImportsRoundTrip() throws Exception {
        File s = app.store.stage();
        Files.write(new File(s, "app/base.apk").toPath(), apk(PKG, 3, "1.3", null, 100));
        Files.write(new File(s, "app/split_config.apk").toPath(), apk(PKG, 3, "1.3", "config", 100));
        new File(s, "obb").mkdirs();
        Files.write(new File(s, "obb/a.obb").toPath(), new byte[]{1, 2});
        ByteArrayOutputStream z = new ByteArrayOutputStream();
        app.store.export(Json.str(app.store.add(s, "backup", "Example", null), "id"), z);
        Map<String, Object> in = app.store.importFile(new ByteArrayInputStream(z.toByteArray()), "x.zip");
        assertEquals("Example", in.get("name"));
        assertEquals(List.of("a.obb"), in.get("obb"));
        assertEquals(2, BuildStore.apks(app.store.dir(Json.str(in, "id"))).size());
    }

    @Test void hostileArchivesCannotEscape() throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(b)) {
            z.putNextEntry(new ZipEntry("app/base.apk"));
            z.write(apk(PKG, 3, "1.3", null, 100));
            z.putNextEntry(new ZipEntry("data/../../../evil"));
            z.write(1);
        }
        assertThrows(UserError.class, () -> app.store.importFile(new ByteArrayInputStream(b.toByteArray()), "x.zip"));
        assertFalse(new File(home, "evil").exists());
        assertThrows(UserError.class, () -> app.store.importFile(new ByteArrayInputStream("nope".getBytes()), "x.apk"));
        assertThrows(UserError.class, () -> app.store.dir("../../etc"));
        assertTrue(app.store.list().isEmpty());
        assertEquals(0, new File(home, "staging").list().length);
    }

    // ---- web server ----

    @Test void theApiNeedsTheKey() throws Exception {
        String base = "http://127.0.0.1:" + app.serve(java.net.InetAddress.getLoopbackAddress(), 0);
        java.net.http.HttpClient c = java.net.http.HttpClient.newHttpClient();
        var text = java.net.http.HttpResponse.BodyHandlers.ofString();
        java.util.function.Function<String, java.net.http.HttpRequest.Builder> r = p -> java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + p));
        assertTrue(c.send(r.apply("/").build(), text).body().contains("Quest Rewind"));
        assertEquals(401, c.send(r.apply("/api/state").build(), text).statusCode());
        assertEquals(401, c.send(r.apply("/api/state?key=" + settings.key()).build(), text).statusCode());
        var ok = c.send(r.apply("/api/state").header("X-Rewind-Key", settings.key()).build(), text);
        assertEquals(200, ok.statusCode());
        assertFalse(ok.body().contains(TOKEN));
        assertEquals(404, c.send(r.apply("/..%2f..%2fetc%2fpasswd").build(), text).statusCode());
        var up = c.send(r.apply("/api/build/import?name=Demo.apk").header("X-Rewind-Key", settings.key()).PUT(java.net.http.HttpRequest.BodyPublishers.ofByteArray(apk(PKG, 9, "1.9", null, 900_000))).build(), text);
        assertEquals(200, up.statusCode(), up.body());
        assertEquals("Demo", app.store.list().get(0).get("name"));
    }

    @Test void json() {
        String s = "{\"a\":[1,-2.5,true,null,\"x\\u00e9\\n\\\"\"],\"b\":{}}";
        assertEquals(Json.parse(s), Json.parse(Json.write(Json.parse(s))));
        for (String bad : new String[]{"", "{", "[1,]", "{\"a\"}", "nul", "1 2", "\"\\u12", "[".repeat(5000)}) assertThrows(IllegalArgumentException.class, () -> Json.parse(bad), bad);
    }
}
