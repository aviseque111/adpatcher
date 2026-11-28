package com.adpatcher.app;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/** Installs one APK or a set of split APKs in a single PackageInstaller session. */
final class Installer {
    private Installer() {}

    static final String ACTION = "com.adpatcher.app.INSTALL_RESULT";

    interface Part {
        long size();
        InputStream open() throws IOException;
    }

    static void install(Context ctx, List<Part> parts) throws IOException {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        long total = 0;
        for (Part p : parts) total += p.size();
        params.setSize(total);

        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            byte[] buf = new byte[1 << 16];
            int i = 0;
            for (Part p : parts) {
                try (InputStream in = p.open();
                     OutputStream out = s.openWrite("part" + (i++) + ".apk", 0, p.size())) {
                    int k;
                    while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
                    s.fsync(out);
                }
            }
            Intent cb = new Intent(ctx, InstallReceiver.class).setAction(ACTION);
            PendingIntent pend = PendingIntent.getBroadcast(ctx, id, cb,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            s.commit(pend.getIntentSender());
        } catch (IOException | RuntimeException e) {
            try { pi.abandonSession(id); } catch (Exception ignored) { }
            throw e;
        }
    }
}
