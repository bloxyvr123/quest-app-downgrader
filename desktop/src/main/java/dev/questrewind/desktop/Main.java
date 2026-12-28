package dev.questrewind.desktop;

import dev.questrewind.core.App;
import dev.questrewind.core.Settings;

import java.awt.Desktop;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.BindException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.channels.FileLock;

public final class Main {
    private static final String HELP = """
            Quest Rewind: browse, download, back up and switch versions of your Quest apps.

              --port N     port for the web page (default 7780)
              --home DIR   where settings and builds are stored (default ~/.quest-rewind)
              --lan        also accept connections from other devices on your network
              --no-open    do not open the browser
            """;

    public static void main(String[] args) throws Exception {
        int port = 7780;
        boolean lan = false, open = true;
        File home = new File(System.getProperty("user.home"), ".quest-rewind");
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--home" -> home = new File(args[++i]).getAbsoluteFile();
                case "--lan" -> lan = true;
                case "--no-open" -> open = false;
                default -> { System.out.print(HELP); return; }
            }
        }
        home.mkdirs();
        // Two copies sharing one folder would overwrite each other's catalog.
        RandomAccessFile lockFile = new RandomAccessFile(new File(home, "lock"), "rw");
        FileLock lock = lockFile.getChannel().tryLock();
        Settings settings = new Settings(home);
        if (lock == null) {
            System.out.println("Quest Rewind is already running. Opening it.");
            show("http://127.0.0.1:" + port + "/#key=" + settings.key(), open);
            return;
        }
        App app = new App(home, settings, new AdbBackend(settings, home));
        InetAddress bind = lan ? InetAddress.getByName("0.0.0.0") : InetAddress.getByName("127.0.0.1");
        int actual;
        try { actual = app.serve(bind, port); }
        catch (BindException e) { System.err.println("Port " + port + " is in use. Try another one with --port."); System.exit(1); return; }
        System.out.println("Quest Rewind is running. Keep this window open, and close it to stop.");
        if (lan) System.out.println("Other devices can connect. Anyone with the link can control it, and the connection is not encrypted, so use it only on a network you trust.");
        show("http://127.0.0.1:" + actual + "/#key=" + settings.key(), open);
        Thread.currentThread().join();
    }

    private static void show(String url, boolean open) {
        System.out.println(url);
        try { if (open && Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) Desktop.getDesktop().browse(URI.create(url)); }
        catch (IOException | RuntimeException e) { System.out.println("Open the link above in your browser."); }
    }
}
