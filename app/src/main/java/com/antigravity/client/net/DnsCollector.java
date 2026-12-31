package com.antigravity.client.net;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Collects active Android DNS servers (IPv4 first, IPv6 after, deduplicated,
 * scoped IPv6 dropped, 1.1.1.1 / 8.8.8.8 fallback) and writes resolv.conf /
 * hosts atomically so language_server and glibc never read partial files.
 * Adapted from Yhoanes/antigravity-android.
 */
public final class DnsCollector {

    private static final String TAG = "DnsCollector";

    private DnsCollector() {}

    public static List<String> collectDnsServers(Context context) {
        List<String> ipv4 = new ArrayList<>();
        List<String> ipv6 = new ArrayList<>();
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network active = cm.getActiveNetwork();
                if (active != null) addDns(ipv4, ipv6, cm.getLinkProperties(active));
                for (Network network : cm.getAllNetworks()) {
                    addDns(ipv4, ipv6, cm.getLinkProperties(network));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "DNS discovery failed", e);
        }
        if (!ipv4.contains("1.1.1.1")) ipv4.add("1.1.1.1");
        if (!ipv4.contains("8.8.8.8")) ipv4.add("8.8.8.8");
        List<String> out = new ArrayList<>(ipv4.size() + ipv6.size());
        out.addAll(ipv4);
        out.addAll(ipv6);
        return out;
    }

    private static void addDns(List<String> ipv4, List<String> ipv6, LinkProperties lp) {
        if (lp == null) return;
        for (InetAddress addr : lp.getDnsServers()) {
            if (addr == null) continue;
            String ip = addr.getHostAddress();
            if (ip == null || ip.isEmpty() || ip.indexOf('%') >= 0) continue;
            if (addr instanceof Inet4Address) {
                if (!ipv4.contains(ip)) ipv4.add(ip);
            } else if (addr instanceof Inet6Address) {
                if (!ipv6.contains(ip)) ipv6.add(ip);
            }
        }
    }

    public static void writeResolvConfAtomic(Context ctx, File out) throws IOException {
        List<String> servers = collectDnsServers(ctx);
        StringBuilder sb = new StringBuilder("options timeout:2 attempts:2 rotate\n");
        for (String s : servers) {
            sb.append("nameserver ").append(s).append('\n');
        }
        writeAtomic(out, sb.toString());
        Log.i(TAG, "resolv.conf written with " + servers);
    }

    public static void writeAtomic(File out, String content) throws IOException {
        File parent = out.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        try {
            java.nio.file.Path p = out.toPath();
            if (java.nio.file.Files.isSymbolicLink(p)) {
                java.nio.file.Files.deleteIfExists(p);
            }
        } catch (Exception ignore) {}
        File tmp = new File(out.getParentFile(), "." + out.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        }
        if (!tmp.renameTo(out)) {
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }
}
