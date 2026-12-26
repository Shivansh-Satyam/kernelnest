package dev.pocketvm.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** Installs a system without the screen: "os" and "release" as in the lists of the app, "folder" for its files. The result is written to "out". */
public final class TestInstall extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String os = i.getStringExtra("os"), release = i.getStringExtra("release");
        File out = new File(i.getStringExtra("out"));
        if (Installer.running) return;
        Installer.listener = new Installer.Listener() {
            @Override public void onProgress() { }
            @Override public void onDone(String error) {
                Installer.listener = null;
                try { Files.write(out.toPath(), (error == null ? "ok" : error).getBytes()); } catch (IOException e) { Log.e("TestInstall", "result", e); }
            }
        };
        Installer.start(c, i.getStringExtra("folder"), os.equals("ubuntu") ? Installer.download(release) : Installer.latest(os, release));
    }
}
