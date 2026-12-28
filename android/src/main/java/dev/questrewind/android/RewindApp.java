package dev.questrewind.android;

import android.app.Application;

import dev.questrewind.core.App;
import dev.questrewind.core.Settings;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;

/** Owns the one core instance, so it outlives the activity. */
public class RewindApp extends Application {
    Settings settings;
    App core;
    DeviceHere device;
    private String address;

    synchronized String address() throws IOException {
        if (address == null) {
            // Settings hold the login, so they go to private storage; builds are large and go to shared app storage.
            settings = new Settings(getFilesDir());
            File big = getExternalFilesDir(null);
            if (big == null) throw new IOException("The headset's storage is not available");
            device = new DeviceHere(this);
            core = new App(big, settings, device);
            int port = core.serve(InetAddress.getByName("127.0.0.1"), 0);
            address = "http://127.0.0.1:" + port + "/";
        }
        return address;
    }
}
