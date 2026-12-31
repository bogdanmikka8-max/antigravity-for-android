package com.antigravity.bridge;

import android.webkit.JavascriptInterface;

import com.antigravity.env.Environments;
import com.antigravity.shell.ShellExec;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * The environment bridge exposed to the Hub UI as
 * {@code window.AntigravityBridge}:
 *
 * <ul>
 *   <li>{@link #exec(String)} — run a shell command:
 *       {@code {"cmd":"...","env":{...}}} in, {@code {ok,output}} out;
 *   <li>{@link #execEnv(String, String)} — run a command inside a named
 *       environment (AGENT_ENV=envId);
 *   <li>{@link #environments()} — the whole 40-environment catalog;
 *   <li>{@link #version()} — the bridge layer version.
 * </ul>
 *
 * <p>Methods answer JSON strings and never throw: a failed call answers
 * {@code {"ok":false,"error":...}} so the page can always rely on the
 * bridge answering.
 */
public class AndroidBridge {

    /** Runs a shell command: {"cmd":"...","env":{...}} -> {ok, output}. */
    @JavascriptInterface
    public String exec(String request) {
        try {
            JSONObject req = new JSONObject(request == null ? "" : request);
            String cmd = req.optString("cmd", "");
            Map<String, String> env = new HashMap<>();
            JSONObject envJson = req.optJSONObject("env");
            if (envJson != null) {
                Iterator<String> keys = envJson.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    env.put(key, String.valueOf(envJson.opt(key)));
                }
            }
            String output = ShellExec.exec(cmd, env);
            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("output", output);
            return resp.toString();
        } catch (Exception e) {
            return error(e);
        }
    }

    /** Runs a command inside a named environment (AGENT_ENV=envId). */
    @JavascriptInterface
    public String execEnv(String envId, String cmd) {
        return Environments.run(envId, cmd);
    }

    /** The whole environment catalog: {"arc":"available",...}. */
    @JavascriptInterface
    public String environments() {
        try {
            JSONObject catalog = new JSONObject();
            for (Map.Entry<String, String> e : Environments.map().entrySet()) {
                catalog.put(e.getKey(), e.getValue());
            }
            return catalog.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    /** The bridge layer version. */
    @JavascriptInterface
    public String version() {
        return "v31";
    }

    private static String error(Exception e) {
        try {
            JSONObject resp = new JSONObject();
            resp.put("ok", false);
            resp.put("error", String.valueOf(e));
            return resp.toString();
        } catch (Exception inner) {
            return "{\"ok\":false}";
        }
    }
}
