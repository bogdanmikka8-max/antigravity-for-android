package com.antigravity.client;

import org.junit.Test;

import java.net.URI;

import static org.junit.Assert.*;

/**
 * Unit tests for core Antigravity Android utilities (ProxySettings, RegionPatch,
 * and ChatPersistence filename/validation contracts).
 */
public class CoreUnitTests {

    @Test
    public void proxySettingsValidationAndParsing() throws Exception {
        assertNull(ProxySettings.validate(""));
        assertNull(ProxySettings.validate("http://1.2.3.4:8080"));
        assertNull(ProxySettings.validate("socks5://user:pass@127.0.0.1:1080"));
        assertNull(ProxySettings.validate("wss://relay.workers.dev/tunnel"));
        assertNotNull(ProxySettings.validate("ftp://1.2.3.4:21"));
        assertNotNull(ProxySettings.validate("http://1.2.3.4"));

        URI u = new URI("http://alice:s%40cret@10.0.0.1:3128");
        assertEquals("alice", ProxySettings.parseUser(u));
        assertEquals("s@cret", ProxySettings.parsePass(u));
    }

    @Test
    public void workerRelayDetection() {
        assertTrue(ProxySettings.isWorkerRelay("wss://my-worker.workers.dev/tunnel"));
        assertTrue(ProxySettings.isWorkerRelay("https://my-worker.workers.dev/tunnel?token=abc"));
        assertFalse(ProxySettings.isWorkerRelay("http://127.0.0.1:8080"));
        assertFalse(ProxySettings.isWorkerRelay(""));
    }

    @Test
    public void regionPatchGateInvariants() throws Exception {
        java.lang.reflect.Method gatesMethod = RegionPatch.class.getDeclaredMethod("gates");
        gatesMethod.setAccessible(true);
        Object[] gates = (Object[]) gatesMethod.invoke(null);
        assertEquals(7, gates.length);

        java.lang.reflect.Field sigField = gates[0].getClass().getDeclaredField("sig");
        java.lang.reflect.Field replField = gates[0].getClass().getDeclaredField("repl");
        sigField.setAccessible(true);
        replField.setAccessible(true);

        for (Object g : gates) {
            byte[] sig = (byte[]) sigField.get(g);
            byte[] repl = (byte[]) replField.get(g);
            assertEquals("Signature must be 12 bytes (3 ARM64 instructions)", 12, sig.length);
            assertEquals("Replacement must be 8 bytes (2 ARM64 instructions)", 8, repl.length);
        }
    }

    @Test
    public void semverVersionComparison() {
        int v100 = SettingsActivity.parseVersionNumber("v1.0");
        int v101 = SettingsActivity.parseVersionNumber("v1.0.1");
        int v110 = SettingsActivity.parseVersionNumber("v1.1");
        int v200 = SettingsActivity.parseVersionNumber("v2.0");
        assertTrue(v100 < v101);
        assertTrue(v101 < v110);
        assertTrue(v110 < v200);
    }
}
