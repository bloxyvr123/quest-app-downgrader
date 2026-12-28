package dev.questrewind.core;

import java.io.File;
import java.io.IOException;
import java.util.Map;

/**
 * Puts a stored build on the headset. Android refuses to install an older version over a newer one, so going back means
 * uninstalling first. The rules here: check the target before touching anything, back up first, and if the install
 * fails after an uninstall, put the old version back.
 */
public class Switcher {
    private final DeviceBackend device;
    private final BuildStore store;

    public Switcher(DeviceBackend d, BuildStore s) { device = d; store = s; }

    public Map<String, Object> backup(String pkg, String name, String kind, boolean data, DeviceBackend.Log log) throws IOException {
        File s = store.stage();
        try {
            log.line("Backing up " + name);
            device.pull(Util.requirePackage(pkg), s, data, log);
            Map<String, Object> m = store.add(s, kind, name, null);
            if (!pkg.equals(Json.str(m, "package"))) throw new IOException("The backup holds a different app");
            log.line("Saved " + Json.str(m, "version") + " to your library");
            return m;
        } finally { Util.delete(s); }
    }

    /** clean forces an uninstall first; withData also carries the app's data files through the backup and back. */
    public void install(String buildId, boolean backupFirst, boolean clean, boolean withData, DeviceBackend.Log log) throws IOException {
        Map<String, Object> target = store.get(buildId);
        String pkg = Util.requirePackage(Json.str(target, "package")), name = Json.str(target, "name");
        long code = Json.num(target, "versionCode");
        log.line("Checking the stored files");
        store.verify(buildId);
        File dir = store.dir(buildId);
        boolean canData = withData && Json.bool(device.status(), "canData");
        long now = device.installed(pkg);
        boolean remove = now >= 0 && (clean || now > code);
        Map<String, Object> old = null;
        if (now >= 0 && backupFirst) old = backup(pkg, name, "auto", canData, log);
        if (remove) {
            log.line("Removing build " + now);
            device.uninstall(pkg, log);
        }
        try {
            log.line("Installing " + Json.str(target, "version") + " (build " + code + ")");
            put(pkg, dir, log);
            long after = device.installed(pkg);
            if (after != code) throw new IOException("The headset reports build " + after + " instead of " + code);
        } catch (IOException | RuntimeException e) {
            if (e instanceof DeviceBackend.InstallFailed && ((DeviceBackend.InstallFailed) e).signature && !remove)
                throw new UserError("The installed app is signed differently (for example, it was modded), so it cannot be replaced directly. Try again with \"Clean install\" on. Your installed app was not changed.");
            if (remove && old != null) {
                log.line("That failed: " + Util.message(e));
                log.line("Putting your previous version back");
                File back = store.dir(Json.str(old, "id"));
                try {
                    if (device.installed(pkg) >= 0) device.uninstall(pkg, log);
                    put(pkg, back, log);
                    if (Json.bool(old, "hasData")) data(pkg, back, log);
                } catch (IOException | RuntimeException again) {
                    throw new IOException("The install failed, and so did putting the old version back (" + Util.message(again) + "). Your backup is safe in the library: install it from there.");
                }
                throw new IOException("The install failed, so your previous version was put back. Reason: " + Util.message(e));
            }
            throw e;
        }
        // Data stored with the chosen build wins; otherwise carry over what the app had a minute ago.
        if (canData && Json.bool(target, "hasData")) data(pkg, dir, log);
        else if (canData && remove && old != null && Json.bool(old, "hasData")) data(pkg, store.dir(Json.str(old, "id")), log);
        log.line("Done. " + name + " is now on " + Json.str(target, "version"));
    }

    private void put(String pkg, File dir, DeviceBackend.Log log) throws IOException {
        device.install(pkg, BuildStore.apks(dir), log);
        if (!BuildStore.obbs(dir).isEmpty()) {
            log.line("Copying game data (OBB)");
            device.pushObb(pkg, BuildStore.obbs(dir), log);
        }
    }

    /** Best effort: the app itself is installed and working at this point. */
    private void data(String pkg, File dir, DeviceBackend.Log log) {
        try {
            log.line("Restoring data files");
            device.pushData(pkg, new File(dir, "data"), log);
        } catch (IOException | RuntimeException e) { log.line("Data files could not be restored: " + Util.message(e) + ". They are still in the backup."); }
    }
}
