package com.antigravity.client;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
* — boot recovery. The phone reboots, the stack comes back by
 * itself: no manual app open needed anymore.
 *
* Rules of engagement with Android:
 * - RECEIVE_BOOT_COMPLETED is a normal permission — granted at install.
 * - On API 26+ we may start a *foreground* service from a boot receiver
 * only via startForegroundService(); CoreService calls startForeground
 * in onStartCommand immediately, which satisfies the 5-second rule.
 * - If the process was killed mid-boot before (rare), the receiver still
 * fires because it is manifest-declared.
 * - Failure here must never crash the boot path: everything is wrapped.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            String action = intent.getAction() == null ? "" : intent.getAction();
            boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action);
            // Also catch package REPLACED (app updated to a new version):
            // the old process died mid-update; bring the stack back.
            boolean replaced = Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
            if (!boot && !replaced) return;

            boolean enabled = BootSettings.isEnabled(context);
            Log.i(TAG, (boot ? "boot" : "update") + " received, auto-start "
                    + (enabled ? "ON" : "OFF (user disabled)"));
            if (!enabled) return;

            Supervisor.attach(context);
            Supervisor.event("info", "boot",
                    (boot ? "BOOT_COMPLETED" : "MY_PACKAGE_REPLACED") + " — starting stack");

            Intent svc = new Intent(context, CoreService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
        } catch (Exception e) {
            // Never crash the phone's boot path; the user can still open
            // the app manually (the pre- behavior).
            Log.w(TAG, "boot start failed: " + e);
            try {
                Supervisor.event("warn", "boot", "auto-start failed: " + e);
            } catch (Exception ignore) {}
        }
    }
}
