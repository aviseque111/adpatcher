package com.adpatcher.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/** Receives the result of a PackageInstaller session and shows the system confirmation screen. */
public class InstallReceiver extends BroadcastReceiver {
    interface Listener { void onMessage(String msg); }

    static volatile Listener listener;

    private static void say(String s) {
        Listener l = listener;
        if (l != null) l.onMessage(s);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context ctx, Intent i) {
        int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        switch (status) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION:
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(confirm);
                }
                break;
            case PackageInstaller.STATUS_SUCCESS:
                say("Installed successfully.");
                break;
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                say("Install failed: " + msg + "\nThe original app is probably still installed with a "
                        + "different signature. Uninstall it first, then use \"Install last result\".");
                break;
            default:
                say("Install failed (" + status + "): " + msg);
        }
    }
}
