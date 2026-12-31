package com.antigravity.client.net;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.util.Log;

/**
 * Watches the system default network and invokes listener on connectivity or
 * DNS transitions. Degrades gracefully to no-op if unavailable.
 * Adapted from Yhoanes/antigravity-android.
 */
public final class NetworkMonitor {

    private static final String TAG = "NetworkMonitor";

    public interface Listener {
        void onNetworkChanged(String reason);
    }

    private final Context appContext;
    private final Listener listener;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback callback;
    private boolean registered;

    public NetworkMonitor(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
    }

    public synchronized void register() {
        if (registered) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            ConnectivityManager c = (ConnectivityManager)
                    appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (c == null) return;
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { notifyChanged("network available"); }
                @Override public void onLost(Network n) { notifyChanged("network lost"); }
                @Override public void onLinkPropertiesChanged(Network n, LinkProperties lp) {
                    notifyChanged("link properties changed");
                }
            };
            c.registerDefaultNetworkCallback(cb);
            cm = c;
            callback = cb;
            registered = true;
            Log.i(TAG, "registered default network callback");
        } catch (Throwable t) {
            Log.w(TAG, "network monitor register failed: " + t.getMessage());
        }
    }

    public synchronized void unregister() {
        if (!registered || cm == null || callback == null) {
            registered = false;
            callback = null;
            return;
        }
        try {
            cm.unregisterNetworkCallback(callback);
        } catch (Throwable ignore) {
        } finally {
            registered = false;
            cm = null;
            callback = null;
        }
    }

    private void notifyChanged(String reason) {
        try {
            if (listener != null) listener.onNetworkChanged(reason);
        } catch (Throwable t) {
            Log.w(TAG, "network change listener failed", t);
        }
    }
}
