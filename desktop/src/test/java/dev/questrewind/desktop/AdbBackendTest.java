package dev.questrewind.desktop;

import dev.questrewind.core.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Runs the real backend against a stand-in adb script that records its arguments. */
@DisabledOnOs(OS.WINDOWS)
class AdbBackendTest {
    @TempDir File home;
    AdbBackend adb;

    @BeforeEach void up() throws Exception {
        script("");
        Settings s = new Settings(home);
        s.set("adbPath", new File(home, "adb").getPath());
        adb = new AdbBackend(s, home);
    }

    void script(String cases) throws IOException {
        File f = new File(home, "adb");
        Files.writeString(f.toPath(), "#!/bin/sh\necho \"$*\" >> '" + home + "/calls'\ncase \"$*\" in\n" + cases + """
                "devices -l") echo 'List of devices attached'; echo '1WMHH000 device usb:1 product:eureka model:Quest_3 device:eureka';;
                *"pm list packages -3") echo package:com.a.b; echo package:com.c.d;;
                *"--show-versioncode com.a.b") echo 'package:com.a.b.extra versionCode:9'; echo 'package:com.a.b versionCode:12';;
                *"pm path com.a.b") echo 'package:/data/app/x/base.apk'; echo 'package:/data/app/x/split_config.arm64_v8a.apk';;
                esac
                """);
        f.setExecutable(true);
    }

    String calls() throws IOException { return Files.readString(new File(home, "calls").toPath()); }

    @Test void findsTheHeadsetAndExactVersions() throws Exception {
        assertEquals("Quest 3", adb.status().get("name"));
        assertEquals(12, adb.installed("com.a.b"));
        assertEquals(-1, adb.installed("com.c.d"));
    }

    @Test void readsThePackageDump() {
        String dump = "Packages:\n  Package [com.a.b] (1f):\n    versionCode=12 minSdk=29 targetSdk=32\n    versionName=1.2 beta\n  Package [com.sys] (2f):\n    versionCode=1 minSdk=1\nHidden system packages:\n  Package [com.a.b] (3f):\n    versionCode=1 minSdk=1\n";
        List<Map<String, Object>> l = AdbBackend.parseApps(dump, Set.of("com.a.b"));
        assertEquals(1, l.size());
        assertEquals(12L, l.get(0).get("versionCode"));
        assertEquals("1.2 beta", l.get(0).get("version"));
    }

    @Test void pullsEverySplit() throws Exception {
        adb.pull("com.a.b", new File(home, "out"), false, s -> { });
        assertTrue(calls().contains("pull /data/app/x/split_config.arm64_v8a.apk"));
        assertTrue(calls().contains("pull /sdcard/Android/obb/com.a.b"));
        assertFalse(calls().contains("Android/data"));
    }

    @Test void explainsInstallFailures() throws Exception {
        script("*install*) echo 'adb: failed to install x.apk: Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package signatures do not match]'; exit 1;;\n");
        var e = assertThrows(DeviceBackend.InstallFailed.class, () -> adb.install("com.a.b", List.of(new File("x.apk")), s -> { }));
        assertTrue(e.signature);
    }

    @Test void unauthorisedHeadsetsAreExplained() throws Exception {
        script("\"devices -l\") echo 'List of devices attached'; echo '1WMHH000 unauthorized usb:1';;\n");
        assertTrue(Json.str(adb.status(), "message").contains("Allow USB debugging"));
        assertThrows(UserError.class, () -> adb.apps());
    }

    @Test void shellInjectionIsRejected() {
        for (String p : new String[]{"com.a;reboot", "com.a b", "$(x).y", "a", "com.a'.b"}) assertThrows(UserError.class, () -> adb.uninstall(p, s -> { }));
        assertThrows(UserError.class, () -> adb.action("connect", Json.map("address", "-H evil")));
    }
}
