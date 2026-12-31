package com.antigravity.shell;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Shell execution for the environment bridge: /system/bin/sh -c with a
 * predictable environment, stdout+stderr merged into one readable stream.
 *
 * <p>Failures never throw: a failed call answers with the exception's
 * toString so callers (JS side) always get a string back.
 */
public final class ShellExec {

    private ShellExec() {}

    /** The predictable base environment for shell commands. */
    public static Map<String, String> getDefaultEnv() {
        Map<String, String> env = new HashMap<>();
        env.put("PATH", "/system/bin:/system/xbin:/sbin:/vendor/bin:"
                + "/data/local/bin:/data/data/com.termux/files/usr/bin");
        env.put("HOME", "/data/local/tmp");
        env.put("TMPDIR", "/data/local/tmp");
        env.put("LD_LIBRARY_PATH",
                "/system/lib64:/system/lib:/vendor/lib64:/vendor/lib");
        env.put("SHELL", "/system/bin/sh");
        env.put("LANG", "C.UTF-8");
        env.put("TERM", "xterm-256color");
        env.put("ANDROID_ROOT", "/system");
        env.put("AGENT", "antigravity");
        return env;
    }

    /**
     * Executes a command and returns its merged stdout+stderr.
     *
     * <p>Environment rules: the process keeps the app's own environment;
     * missing keys are filled from {@link #getDefaultEnv()}; when
     * {@code envOverrides} is non-null its entries win.
     */
    public static String exec(String cmd, Map<String, String> envOverrides) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "/system/bin/sh", "-c", cmd == null ? "" : cmd);
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            for (Map.Entry<String, String> e : getDefaultEnv().entrySet()) {
                if (!env.containsKey(e.getKey())) {
                    env.put(e.getKey(), e.getValue());
                }
            }
            if (envOverrides != null) {
                env.putAll(envOverrides);
            }
            process = pb.start();
            StringBuilder out = new StringBuilder();
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    out.append(line).append('\n');
                }
            } finally {
                reader.close();
            }
            process.waitFor();
            return out.toString();
        } catch (Exception e) {
            return e.toString();
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    /** Executes with the default environment only. */
    public static String exec(String cmd) {
        return exec(cmd, null);
    }
}
