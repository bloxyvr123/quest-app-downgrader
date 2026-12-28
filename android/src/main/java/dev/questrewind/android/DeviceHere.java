package dev.questrewind.android;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;

import dev.questrewind.core.DeviceBackend;
import dev.questrewind.core.Json;
import dev.questrewind.core.UserError;
import dev.questrewind.core.Util;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/** Manages apps on the headset this runs on. The system asks the wearer to confirm each install and uninstall. */
final class DeviceHere implements DeviceBackend {
    private final Context context;

    DeviceHere(Context c) { context = c; }

    private PackageManager pm() { return context.getPackageManager(); }

    @Override public Map<String, Object> status() {
        return Json.map("kind", "headset", "connected", true, "name", "This headset", "message", "", "canData", false, "canAdb", false);
    }

    @Override public List<Map<String, Object>> apps() {
        List<Map<String, Object>> l = new ArrayList<>();
        for (PackageInfo p : pm().getInstalledPackages(0)) {
            if (p.applicationInfo == null || (p.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0 || p.packageName.equals(context.getPackageName())) continue;
            l.add(Json.map("package", p.packageName, "name", String.valueOf(p.applicationInfo.loadLabel(pm())), "version", p.versionName == null ? "" : p.versionName, "versionCode", p.getLongVersionCode()));
        }
        return l;
    }

    @Override public long installed(String pkg) {
        try { return pm().getPackageInfo(pkg, 0).getLongVersionCode(); } catch (PackageManager.NameNotFoundException e) { return -1; }
    }

    private static File obbDir(String pkg) { return new File(Environment.getExternalStorageDirectory(), "Android/obb/" + Util.requirePackage(pkg)); }

    @Override public void pull(String pkg, File dir, boolean data, Log log) throws IOException {
        ApplicationInfo a;
        try { a = pm().getApplicationInfo(pkg, 0); } catch (PackageManager.NameNotFoundException e) { throw new UserError(pkg + " is not installed."); }
        Util.copyFile(new File(a.sourceDir), new File(dir, "app/base.apk"));
        if (a.splitSourceDirs != null) for (String s : a.splitSourceDirs) Util.copyFile(new File(s), new File(dir, "app/" + new File(s).getName()));
        // Without this permission the folder looks missing, and the backup would silently lack its game data.
        needInstallPermission();
        File obb = obbDir(pkg);
        if (!obb.exists()) return;
        File[] files = obb.listFiles();
        if (files == null) throw new IOException("The game data folder could not be read. Restart Quest Rewind and try again");
        if (files.length > 0) log.line("Copying game data (OBB)");
        for (File f : files) if (f.isFile()) Util.copyFile(f, new File(dir, "obb/" + f.getName()));
    }

    private void needInstallPermission() {
        if (pm().canRequestPackageInstalls()) return;
        context.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        throw new UserError("Allow Quest Rewind to install apps in the window that just opened, then restart Quest Rewind and try again.");
    }

    /** Runs one PackageInstaller request and waits for its final answer, showing the system's question when it asks for one. */
    private Intent ask(Request request) throws IOException {
        String action = context.getPackageName() + "." + UUID.randomUUID();
        final BlockingQueue<Intent> answers = new ArrayBlockingQueue<>(8);
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { answers.offer(i); }
        };
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(r, new IntentFilter(action), Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(r, new IntentFilter(action));
        try {
            // The installer adds its result to the intent, so it has to be mutable. It names our own package, so nobody else can receive it.
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            request.send(PendingIntent.getBroadcast(context, 0, new Intent(action).setPackage(context.getPackageName()), flags));
            while (true) {
                Intent i = answers.poll(10, TimeUnit.MINUTES);
                if (i == null) throw new IOException("Nobody answered the headset's question in time");
                if (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE) != PackageInstaller.STATUS_PENDING_USER_ACTION) return i;
                Intent question = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (question == null) throw new IOException("The headset did not show its confirmation");
                Context from = MainActivity.current != null ? MainActivity.current : context;
                from.startActivity(question.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        } catch (InterruptedException e) { throw new IOException("Interrupted"); }
        finally { context.unregisterReceiver(r); }
    }

    private interface Request { void send(PendingIntent answer) throws IOException; }

    @Override public void install(String pkg, List<File> apks, Log log) throws IOException {
        needInstallPermission();
        final PackageInstaller installer = pm().getPackageInstaller();
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(pkg);
        final int id = installer.createSession(p);
        Intent result;
        try (PackageInstaller.Session s = installer.openSession(id)) {
            for (File f : apks) {
                try (InputStream in = new FileInputStream(f); OutputStream out = s.openWrite(f.getName(), 0, f.length())) { Util.copy(in, out); s.fsync(out); }
            }
            log.line("Confirm the install in your headset");
            result = ask(answer -> s.commit(answer.getIntentSender()));
        } catch (IOException | RuntimeException e) {
            try { installer.abandonSession(id); } catch (RuntimeException ignored) { /* already closed */ }
            throw e;
        }
        int status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String text = String.valueOf(result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
        if (status == PackageInstaller.STATUS_SUCCESS) return;
        if (status == PackageInstaller.STATUS_FAILURE_ABORTED) throw new InstallFailed("The install was cancelled.", false);
        if (status == PackageInstaller.STATUS_FAILURE_STORAGE) throw new InstallFailed("The headset does not have enough free space.", false);
        throw new InstallFailed("The headset refused the install (" + text + ").", text.contains("UPDATE_INCOMPATIBLE"));
    }

    @Override public void uninstall(final String pkg, Log log) throws IOException {
        // Ask for everything the reinstall needs now, not after the app is already gone.
        needInstallPermission();
        log.line("Confirm the uninstall in your headset");
        Intent r = ask(answer -> pm().getPackageInstaller().uninstall(pkg, answer.getIntentSender()));
        if (r.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE) != PackageInstaller.STATUS_SUCCESS)
            throw new UserError("The app was not uninstalled. Nothing was changed.");
    }

    @Override public void pushObb(String pkg, List<File> files, Log log) throws IOException {
        File dir = obbDir(pkg);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("The game data folder could not be created. Restart Quest Rewind and try again");
        for (File f : files) Util.copyFile(f, new File(dir, f.getName()));
    }

    @Override public void pushData(String pkg, File data, Log log) { throw new UserError("Android does not let apps on the headset change another app's data files. Use the computer version for that."); }

    @Override public void launch(String pkg) {
        Intent i = pm().getLaunchIntentForPackage(pkg);
        if (i == null) throw new UserError("This app cannot be started from here.");
        context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Override public Object action(String name, Map<String, Object> args) {
        if (!name.equals("login")) throw new UserError("Unknown action.");
        context.startActivity(new Intent(context, LoginActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        return null;
    }
}
