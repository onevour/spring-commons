package com.onevour.core.crypto;

import com.onevour.core.crypto.aes.AESCrypto;
import com.onevour.core.crypto.key.AESKeyVaultLoader;
import com.onevour.core.crypto.key.RSAKeyVaultLoader;
import com.onevour.core.crypto.rsa.RSACrypto;
import com.onevour.core.crypto.vault.VaultException;
import com.onevour.core.crypto.vault.VaultTransitClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Vault palsu (HttpServer JDK): transit "membungkus" dengan membalik byte, cukup untuk menguji protokol klien. */
class VaultTransitClientTest {

    HttpServer server;
    String addr;
    final AtomicInteger latest = new AtomicInteger(1);
    final AtomicInteger logins = new AtomicInteger();
    final List<String> requests = new CopyOnWriteArrayList<>();
    volatile String validToken = "s.token-1";
    volatile long lease = 3600;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        addr = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String tok = ex.getRequestHeaders().getFirst("X-Vault-Token");
        requests.add(ex.getRequestMethod() + " " + path + " ns=" + ex.getRequestHeaders().getFirst("X-Vault-Namespace"));
        if (path.equals("/v1/auth/approle/login")) {
            if (!body.contains("\"role_id\":\"role-1\"") || !body.contains("\"secret_id\":\"secret-1\"")) {
                reply(ex, 400, "{\"errors\":[\"invalid role or secret ID\"]}");
                return;
            }
            validToken = "s.token-" + logins.incrementAndGet();
            reply(ex, 200, "{\"auth\":{\"client_token\":\"" + validToken + "\",\"lease_duration\":" + lease + ",\"renewable\":true}}");
            return;
        }
        if (!validToken.equals(tok)) {
            reply(ex, 403, "{\"errors\":[\"permission denied\"]}");
            return;
        }
        if (path.equals("/v1/transit/keys/hr")) {
            reply(ex, 200, "{\"data\":{\"name\":\"hr\",\"latest_version\":" + latest.get() + ",\"keys\":{\"1\":1}}}");
        } else if (path.equals("/v1/transit/encrypt/hr")) {
            byte[] p = Base64.getDecoder().decode(field(body, "plaintext"));
            reply(ex, 200, "{\"data\":{\"ciphertext\":\"" + wrap(p, latest.get()) + "\",\"key_version\":" + latest.get() + "}}");
        } else if (path.equals("/v1/transit/decrypt/hr")) {
            String c = field(body, "ciphertext");
            if (!c.startsWith("vault:v")) {
                reply(ex, 400, "{\"errors\":[\"invalid ciphertext: no prefix\"]}");
                return;
            }
            reply(ex, 200, "{\"data\":{\"plaintext\":\"" + Base64.getEncoder().encodeToString(unwrap(c)) + "\"}}");
        } else if (path.equals("/v1/transit/rewrap/hr")) {
            reply(ex, 200, "{\"data\":{\"ciphertext\":\"" + wrap(unwrap(field(body, "ciphertext")), latest.get()) + "\"}}");
        } else if (path.equals("/v1/transit/datakey/plaintext/hr")) {
            byte[] k = AESKeys.newKey(Integer.parseInt(body.replaceAll(".*\"bits\":(\\d+).*", "$1")));
            reply(ex, 200, "{\"data\":{\"plaintext\":\"" + Base64.getEncoder().encodeToString(k) + "\",\"ciphertext\":\"" + wrap(k, latest.get()) + "\"}}");
        } else {
            reply(ex, 404, "{\"errors\":[]}");
        }
    }

    static String wrap(byte[] p, int v) {
        byte[] r = new byte[p.length];
        for (int i = 0; i < p.length; i++) r[i] = p[p.length - 1 - i];
        return "vault:v" + v + ":" + Base64.getEncoder().encodeToString(r);
    }

    static byte[] unwrap(String c) {
        byte[] r = Base64.getDecoder().decode(c.substring(c.indexOf(':', 7) + 1));
        byte[] p = new byte[r.length];
        for (int i = 0; i < r.length; i++) p[i] = r[r.length - 1 - i];
        return p;
    }

    static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":\"([^\"]*)\"").matcher(json);
        assertTrue(m.find(), name + " tidak ada di " + json);
        return m.group(1);
    }

    static void reply(HttpExchange ex, int status, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    VaultTransitClient approle() {
        return VaultTransitClient.builder().address(addr).key("hr").appRole("role-1", "secret-1").namespace("team-a").build();
    }

    @Test
    void encryptDecryptRoundTripWithAppRole() {
        VaultTransitClient vault = approle();
        byte[] key = AESKeys.newKey(256);
        String wrapped = vault.encrypt(key);
        assertTrue(wrapped.startsWith("vault:v1:"));
        assertArrayEquals(key, vault.decrypt(wrapped));
        assertEquals(1, logins.get(), "token dipakai ulang, tidak login tiap panggilan");
        assertTrue(requests.stream().allMatch(r -> r.endsWith("ns=team-a")), "header namespace terkirim");
    }

    @Test
    void reloginOnceWhenTokenRevoked() {
        VaultTransitClient vault = approle();
        String wrapped = vault.encrypt(new byte[]{1, 2, 3});
        validToken = "s.revoked-elsewhere";
        assertArrayEquals(new byte[]{1, 2, 3}, vault.decrypt(wrapped));
        assertEquals(2, logins.get());
    }

    @Test
    void reloginWhenTokenNearlyExpired() {
        lease = 30; // di bawah ambang 60 detik
        VaultTransitClient vault = approle();
        vault.encrypt(new byte[]{1});
        vault.encrypt(new byte[]{2});
        assertEquals(2, logins.get());
    }

    @Test
    void staticTokenWithoutLogin() {
        VaultTransitClient vault = VaultTransitClient.builder().address(addr).key("hr").token("s.token-1").build();
        assertEquals(1, vault.latestVersion());
        assertEquals(0, logins.get());
        validToken = "s.other";
        VaultException e = assertThrows(VaultException.class, () -> vault.encrypt(new byte[]{1}));
        assertEquals(403, e.status());
        assertEquals(0, logins.get(), "token statis tidak bisa login ulang");
    }

    @Test
    void wrongSecretIdFailsClearly() {
        VaultTransitClient vault = VaultTransitClient.builder().address(addr).key("hr").appRole("role-1", "salah").build();
        VaultException e = assertThrows(VaultException.class, vault::refreshLatestVersion);
        assertTrue(e.getMessage().contains("login Vault AppRole gagal"));
        assertFalse(e.getMessage().contains("salah"), "secret_id tidak boleh muncul di pesan");
    }

    @Test
    void versionRotationAndRewrap() {
        VaultTransitClient vault = VaultTransitClient.builder().address(addr).key("hr").appRole("role-1", "secret-1")
                .latestVersionTtl(java.time.Duration.ZERO).build();
        String v1 = vault.encrypt("rahasia".getBytes(StandardCharsets.UTF_8));
        assertEquals(1, VaultTransitClient.version(v1));
        assertFalse(vault.needsRewrap(v1));
        latest.set(2);
        assertTrue(vault.needsRewrap(v1));
        String v2 = vault.rewrap(v1);
        assertEquals(2, VaultTransitClient.version(v2));
        assertEquals("rahasia", new String(vault.decrypt(v2), StandardCharsets.UTF_8));
    }

    @Test
    void vaultErrorMessageIsReportedWithoutPayload() {
        VaultTransitClient vault = approle();
        VaultException e = assertThrows(VaultException.class, () -> vault.decrypt("bukan-ciphertext"));
        assertEquals(400, e.status());
        assertTrue(e.getMessage().contains("invalid ciphertext"));
    }

    @Test
    void unreachableVault() {
        server.stop(0);
        VaultTransitClient vault = approle();
        VaultException e = assertThrows(VaultException.class, () -> vault.encrypt(new byte[]{1}));
        assertTrue(e.getMessage().contains("tidak bisa dihubungi"));
    }

    @Test
    void builderValidation() {
        assertThrows(IllegalArgumentException.class, () -> VaultTransitClient.builder().key("hr").token("t").build());
        assertThrows(IllegalArgumentException.class, () -> VaultTransitClient.builder().address(addr).token("t").build());
        assertThrows(IllegalArgumentException.class, () -> VaultTransitClient.builder().address(addr).key("hr").build());
        assertThrows(IllegalArgumentException.class, () -> VaultTransitClient.builder().address(addr).key("hr").appRole("r", " ").build());
    }

    @Test
    void secretIdFromFile(@org.junit.jupiter.api.io.TempDir Path dir) throws IOException {
        Path f = dir.resolve("secret-id");
        Files.write(f, "secret-1\n".getBytes(StandardCharsets.UTF_8));
        VaultTransitClient vault = VaultTransitClient.builder().address(addr).key("hr").appRoleSecretIdFile("role-1", f).build();
        assertEquals(1, vault.refreshLatestVersion());
    }

    @Test
    void aesKeyVaultLoaderUnwrapsKeyForAesGcm() throws Exception {
        VaultTransitClient vault = approle();
        String wrapped = AESKeyVaultLoader.newWrappedKey(vault, 256);
        AESCrypto aes = new AESCrypto("AES/GCM/NoPadding", new AESKeyVaultLoader(vault, wrapped));
        byte[] sealed = aes.encrypt("data karyawan".getBytes(StandardCharsets.UTF_8));
        AESCrypto again = new AESCrypto("AES/GCM/NoPadding", new AESKeyVaultLoader(vault, wrapped));
        assertEquals("data karyawan", new String(again.decryptBytes(sealed), StandardCharsets.UTF_8));
        assertEquals(32, unwrap(wrapped).length);
    }

    @Test
    void aesKeyVaultLoaderRejectsNonVaultValueAndNonAesKey() {
        VaultTransitClient vault = approle();
        assertThrows(IllegalArgumentException.class, () -> new AESKeyVaultLoader(vault, "plain-base64"));
        String notAes = vault.encrypt(new byte[7]);
        assertThrows(IllegalArgumentException.class, () -> new AESCrypto("AES/GCM/NoPadding", new AESKeyVaultLoader(vault, notAes)));
    }

    @Test
    void generateDataKey() {
        VaultTransitClient.DataKey dk = approle().generateDataKey(256);
        assertEquals(32, dk.plaintext().length);
        assertArrayEquals(dk.plaintext(), unwrap(dk.ciphertext()));
        assertThrows(IllegalArgumentException.class, () -> approle().generateDataKey(192));
    }

    @Test
    void rsaKeyVaultLoaderGeneratesAndLoadsWrappedPrivateKey() {
        VaultTransitClient vault = approle();
        RSAKeyVaultLoader.WrappedKeyPair kp = RSAKeyVaultLoader.newWrappedKeyPair(vault, 2048);
        assertTrue(kp.publicKeyPem().startsWith("-----BEGIN PUBLIC KEY-----"));
        assertTrue(kp.wrappedPrivateKey().startsWith("vault:v1:"));

        RSACrypto full = RSACrypto.of(new RSAKeyVaultLoader(vault, kp.publicKeyPem(), kp.wrappedPrivateKey()));
        RSACrypto encryptOnly = RSACrypto.of(new RSAKeyVaultLoader(vault, kp.publicKeyPem(), null));
        RSACrypto privateOnly = RSACrypto.of(new RSAKeyVaultLoader(vault, null, kp.wrappedPrivateKey()));
        byte[] sealed = encryptOnly.encryptOaep(new byte[]{4, 2});
        assertArrayEquals(new byte[]{4, 2}, privateOnly.decryptOaep(sealed));
        assertTrue(encryptOnly.verify(new byte[]{7}, privateOnly.sign(new byte[]{7})));
        assertArrayEquals(new byte[]{1}, full.decryptOaep(full.encryptOaep(new byte[]{1})));
    }

    @Test
    void rsaKeyVaultLoaderWrapsExistingKeyAndAcceptsBase64Public() {
        VaultTransitClient vault = approle();
        java.security.KeyPair kp = RSAKeys.newKeyPair(2048);
        String wrapped = RSAKeyVaultLoader.wrapPrivateKey(vault, kp.getPrivate());
        String pubB64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        RSACrypto rsa = RSACrypto.of(new RSAKeyVaultLoader(vault, pubB64, wrapped));
        assertArrayEquals(kp.getPrivate().getEncoded(), rsa.keyAdapter().decryptKey().getEncoded());
        assertArrayEquals(kp.getPublic().getEncoded(), rsa.keyAdapter().encryptKey().getEncoded());
    }

    @Test
    void rsaKeyVaultLoaderRejectsBadInput() {
        VaultTransitClient vault = approle();
        assertThrows(IllegalArgumentException.class, () -> new RSAKeyVaultLoader(vault, null, null));
        assertThrows(IllegalArgumentException.class, () -> new RSAKeyVaultLoader(vault, null, "MIIEv..."));
        String notKey = vault.encrypt(new byte[]{1, 2, 3});
        assertThrows(IllegalArgumentException.class, () -> RSACrypto.of(new RSAKeyVaultLoader(vault, null, notKey)));
    }
}
