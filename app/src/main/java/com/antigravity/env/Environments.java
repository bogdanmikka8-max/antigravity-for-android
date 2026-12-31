package com.antigravity.env;

import com.antigravity.shell.ShellExec;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The catalog of execution environments — every possible and impossible
 * one. Each environment is registered with a status:
 *
 * <ul>
 *   <li><b>available</b> — works out of the box on the device itself;
 *   <li><b>optional</b> — appears once the component is installed
 *       (Termux, a PRoot distro, a language toolchain);
 *   <li><b>remote</b> — execution goes to a remote machine or service;
 *   <li><b>experimental</b> — technically reachable, non-standard setup;
 *   <li><b>impossible</b> — cannot physically run; listed so the catalog
 *       is complete ("all of them: possible and impossible").
 * </ul>
 */
public final class Environments {

    private Environments() {}

    private static final Map<String, String> CATALOG = buildCatalog();

    private static Map<String, String> buildCatalog() {
        Map<String, String> catalog = new LinkedHashMap<>();
        // available right away on the device itself
        catalog.put("local-shell", "available");   // /system/bin/sh
        catalog.put("arc", "available");           // antigravity-arc
        catalog.put("arc-plus", "available");      // extended ARC container
        catalog.put("adb", "available");           // adb bridge
        catalog.put("browser", "available");      // in-app WebView JS sandbox
        catalog.put("mock", "available");         // built-in mock runner
        // appear once the component is installed
        catalog.put("termux", "optional");
        catalog.put("proot-debian", "optional");
        catalog.put("proot-ubuntu", "optional");
        catalog.put("proot-kali", "optional");
        catalog.put("proot-alpine", "optional");
        catalog.put("proot-arch", "optional");
        catalog.put("proot-fedora", "optional");
        catalog.put("python-venv", "optional");
        catalog.put("node", "optional");
        catalog.put("deno", "optional");
        catalog.put("bun", "optional");
        catalog.put("jvm", "optional");
        catalog.put("golang", "optional");
        catalog.put("rust", "optional");
        catalog.put("native-c", "optional");
        // execution goes to a remote machine / service
        catalog.put("docker", "remote");
        catalog.put("podman", "remote");
        catalog.put("kubernetes", "remote");
        catalog.put("ssh", "remote");
        catalog.put("aws-lambda", "remote");
        catalog.put("gcp-functions", "remote");
        catalog.put("azure-functions", "remote");
        catalog.put("jupyter", "remote");
        catalog.put("cuda", "remote");
        catalog.put("webhook", "remote");
        catalog.put("ci-github", "remote");
        catalog.put("iot", "remote");
        // experimental
        catalog.put("wasm", "experimental");
        catalog.put("qemu", "experimental");
        catalog.put("riscv", "experimental");
        catalog.put("quantum", "experimental");
        catalog.put("offline", "experimental");
        // impossible — for the completeness of the catalog
        catalog.put("timetravel", "impossible");
        catalog.put("infinite", "impossible");
        return Collections.unmodifiableMap(catalog);
    }

    /** The whole catalog (insertion order preserved), 40 environments. */
    public static Map<String, String> map() {
        return new LinkedHashMap<>(CATALOG);
    }

    /** Status by id; "unknown" when the id is not in the catalog. */
    public static String find(String id) {
        String status = CATALOG.get(id);
        return status != null ? status : "unknown";
    }

    /**
     * Runs a command in a named environment. v31: local execution with
     * AGENT_ENV=&lt;envId&gt; in the process environment, so both the shell
     * and the engine see which environment was requested.
     */
    public static String run(String envId, String cmd) {
        Map<String, String> env = ShellExec.getDefaultEnv();
        if (envId != null) {
            env.put("AGENT_ENV", envId);
        }
        return ShellExec.exec(cmd, env);
    }

    /** The environment used when none is requested. */
    public static String defaultEnv() {
        return "local-shell";
    }
}
