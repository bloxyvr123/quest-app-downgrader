package dev.questrewind.core;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** How the program reaches the headset: over ADB from a computer, or directly when it runs on the headset. */
public interface DeviceBackend {
    interface Log { void line(String s); }

    /** kind, connected, name, message, devices[], canData (can copy Android/data), canAdb. */
    Map<String, Object> status();

    /** Installed third-party apps: package, name (may be empty), version, versionCode. */
    List<Map<String, Object>> apps() throws IOException;

    /** Version code of an installed app, or -1. */
    long installed(String pkg) throws IOException;

    /** Copies the installed app into dir/app, dir/obb and, when asked and possible, dir/data. */
    void pull(String pkg, File dir, boolean data, Log log) throws IOException;

    /** Installs over whatever is there. Throws InstallFailed when the system refuses. */
    void install(String pkg, List<File> apks, Log log) throws IOException;

    void uninstall(String pkg, Log log) throws IOException;

    void pushObb(String pkg, List<File> files, Log log) throws IOException;

    void pushData(String pkg, File data, Log log) throws IOException;

    void launch(String pkg) throws IOException;

    /** Backend-specific actions such as "connect" or "pair". */
    Object action(String name, Map<String, Object> args) throws IOException;

    class InstallFailed extends IOException {
        public final boolean signature;
        public InstallFailed(String message, boolean signature) { super(message); this.signature = signature; }
    }
}
