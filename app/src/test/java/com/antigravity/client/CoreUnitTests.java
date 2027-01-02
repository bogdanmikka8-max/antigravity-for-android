package com.antigravity.client;

import org.junit.Test;

import java.lang.reflect.Method;
import java.net.URI;

import static org.junit.Assert.*;

/**
 * Unit tests for core Antigravity Android utilities (ProxySettings, RegionPatch,
 * AutoTunnelClient split-routing, UnlockProxy regression guards, and semver parsing).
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
        Method gatesMethod = RegionPatch.class.getDeclaredMethod("gates");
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
    public void autoTunnelSplitRoutingPredicates() {
        assertTrue(AutoTunnelClient.isGoogleAiHost("daily-cloudcode-pa.googleapis.com"));
        assertTrue(AutoTunnelClient.isGoogleAiHost("generativelanguage.googleapis.com"));
        assertTrue(AutoTunnelClient.isGoogleAiHost("accounts.google.com"));
        assertTrue(AutoTunnelClient.isGoogleAiHost("antigravity.google"));
        assertFalse(AutoTunnelClient.isGoogleAiHost("api.github.com"));
        assertFalse(AutoTunnelClient.isGoogleAiHost("github.com"));
        assertFalse(AutoTunnelClient.isGoogleAiHost("127.0.0.1"));
        assertFalse(AutoTunnelClient.isGoogleAiHost(null));

        assertTrue(AutoTunnelClient.isLocalOrLan("127.0.0.1"));
        assertTrue(AutoTunnelClient.isLocalOrLan("localhost"));
        assertTrue(AutoTunnelClient.isLocalOrLan("::1"));
        assertTrue(AutoTunnelClient.isLocalOrLan("192.168.1.15"));
        assertTrue(AutoTunnelClient.isLocalOrLan("10.0.0.2"));
        assertTrue(AutoTunnelClient.isLocalOrLan("172.16.5.4"));
        assertTrue(AutoTunnelClient.isLocalOrLan("172.31.255.1"));
        assertFalse(AutoTunnelClient.isLocalOrLan("172.32.0.1"));
        assertFalse(AutoTunnelClient.isLocalOrLan("8.8.8.8"));
        assertFalse(AutoTunnelClient.isLocalOrLan("daily-cloudcode-pa.googleapis.com"));
    }

    @Test
    public void socketUrlConnectionDeclaresGetResponseCode() throws Exception {
        Class<?> sockConn = null;
        for (Class<?> inner : UnlockProxy.class.getDeclaredClasses()) {
            if ("SocketUrlConnection".equals(inner.getSimpleName())) {
                sockConn = inner;
                break;
            }
        }
        assertNotNull("UnlockProxy.SocketUrlConnection must exist", sockConn);
        Method m = sockConn.getDeclaredMethod("getResponseCode");
        assertEquals(int.class, m.getReturnType());
    }

    @Test
    public void unlockProxyRewriteJsonStripsGeoTiers() {
        String raw = "{\"ineligibleTiers\":[{\"reasonCode\":\"UNSUPPORTED_LOCATION\",\"tierId\":\"free-tier\"}]}";
        String out = UnlockProxy.rewriteJson(raw);
        assertNotNull(out);
        assertFalse(out.contains("UNSUPPORTED_LOCATION"));
    }

    @Test
    public void semverVersionComparison() {
        int v100 = SettingsActivity.parseVersionNumber("v1.0");
        int v101 = SettingsActivity.parseVersionNumber("v1.0.1");
        int v110 = SettingsActivity.parseVersionNumber("v1.1");
        int v130 = SettingsActivity.parseVersionNumber("v1.3");
        int v190 = SettingsActivity.parseVersionNumber("v1.9");
        int v200 = SettingsActivity.parseVersionNumber("v2.0");
        int v210 = SettingsActivity.parseVersionNumber("v2.1");
        int v220 = SettingsActivity.parseVersionNumber("v2.2");
        assertTrue(v100 < v101);
        assertTrue(v101 < v110);
        assertTrue(v110 < v130);
        assertTrue(v130 < v190);
        assertTrue(v190 < v200);
        assertTrue(v200 < v210);
        assertTrue(v210 < v220);
        assertNotNull(AutoTunnelClient.shortBadge());
    }

    @Test
    public void manifestHasZeroSensitivePermissions() throws Exception {
        java.io.File manifest = new java.io.File("src/main/AndroidManifest.xml");
        if (!manifest.isFile()) {
            manifest = new java.io.File("app/src/main/AndroidManifest.xml");
        }
        assertTrue("AndroidManifest.xml must exist", manifest.isFile());
        String xml = new String(java.nio.file.Files.readAllBytes(manifest.toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        String[] forbidden = {
                "MANAGE_EXTERNAL_STORAGE",
                "READ_EXTERNAL_STORAGE",
                "WRITE_EXTERNAL_STORAGE",
                "READ_MEDIA_IMAGES",
                "READ_MEDIA_VIDEO",
                "READ_MEDIA_AUDIO",
                "RECORD_AUDIO",
                "REQUEST_INSTALL_PACKAGES",
                "requestLegacyExternalStorage"
        };
        for (String perm : forbidden) {
            assertFalse("Forbidden sensitive manifest entry found: " + perm, xml.contains(perm));
        }
    }

    @Test
    public void personalTunnelInputDetection() {
        assertTrue(AutoTunnelSettings.isPersonalTunnelInput("vless://uuid@example.com:443?security=reality#EU"));
        assertTrue(AutoTunnelSettings.isPersonalTunnelInput("trojan://pass@host:443"));
        assertTrue(AutoTunnelSettings.isPersonalTunnelInput("ss://YWVz@1.2.3.4:8388"));
        assertTrue(AutoTunnelSettings.isPersonalTunnelInput("vmess://eyJ2IjoiMiJ9"));
        assertTrue(AutoTunnelSettings.isPersonalTunnelInput("https://sub.example.com/list.txt"));
        assertFalse(AutoTunnelSettings.isPersonalTunnelInput("socks5://1.2.3.4:1080"));
        assertFalse(AutoTunnelSettings.isPersonalTunnelInput("http://1.2.3.4:8080"));
        assertFalse(AutoTunnelSettings.isPersonalTunnelInput("https://worker.workers.dev/tunnel"));
    }

    @Test
    public void chatPersistenceZipRoundTripAndSecurity() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("ag-zip-test").toFile();
        java.io.File src = new java.io.File(root, "src");
        java.io.File conv = new java.io.File(src, "conversations");
        assertTrue(conv.mkdirs());
        java.nio.file.Files.write(new java.io.File(conv, "chat1.pb").toPath(), "hello-chat".getBytes());
        byte[] sqliteHdr = "SQLite format 3\0extra-bytes".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        java.io.File db = new java.io.File(src, "conversation_summaries.db");
        java.nio.file.Files.write(db.toPath(), sqliteHdr);
        assertTrue(ChatPersistence.isValidSqliteFile(db));

        java.io.File zipFile = new java.io.File(root, "export.zip");
        int zipped = ChatPersistence.zipDirectoryTree(src, zipFile);
        assertEquals(2, zipped);

        java.io.File dst = new java.io.File(root, "dst");
        try (java.io.FileInputStream fis = new java.io.FileInputStream(zipFile)) {
            int restored = ChatPersistence.extractChatsZipVerified(fis, dst);
            assertEquals(2, restored);
        }
        assertTrue(new java.io.File(dst, "conversations/chat1.pb").isFile());
        assertTrue(ChatPersistence.isValidSqliteFile(new java.io.File(dst, "conversation_summaries.db")));

        // Verify Zip-Slip traversal is rejected
        java.io.ByteArrayOutputStream badBos = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(badBos)) {
            zos.putNextEntry(new java.util.zip.ZipEntry("../evil.txt"));
            zos.write("bad".getBytes());
            zos.closeEntry();
        }
        try {
            ChatPersistence.extractChatsZipVerified(new java.io.ByteArrayInputStream(badBos.toByteArray()), dst);
            fail("Zip-Slip path must throw IOException");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("путь"));
        }
    }
}
