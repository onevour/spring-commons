package com.onevour.core.crypto.vault;

import lombok.extern.slf4j.Slf4j;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Klien HashiCorp Vault Transit lewat HTTP biasa ({@link HttpClient} JDK 11, JSON sendiri), tanpa Spring Vault.
 * <p>
 * Auth: token statis ({@link Builder#token(String)}) atau AppRole ({@link Builder#appRole(String, String)}). Token AppRole
 * diperbarui otomatis saat sisa umurnya kurang dari 60 detik, dan sekali lagi bila Vault membalas 403 (token dicabut).
 * Master key tidak pernah keluar dari Vault; plaintext dan token tidak pernah di-log.
 *
 * <pre>
 * VaultTransitClient vault = VaultTransitClient.builder()
 *         .address("https://vault.internal:8200")
 *         .key("oniv-hr-storage")
 *         .appRole(roleId, secretId)
 *         .caCert(Paths.get("/etc/vault/ca.pem"))
 *         .build();
 * String wrapped = vault.encrypt(dataKey);     // "vault:v1:..."
 * byte[] dataKey = vault.decrypt(wrapped);
 * </pre>
 */
@Slf4j
public class VaultTransitClient {

    private static final Pattern VERSION = Pattern.compile("^vault:v(\\d+):");
    private static final Duration RENEW_BEFORE = Duration.ofSeconds(60);

    private final String address;
    private final String mount;
    private final String key;
    private final String namespace;
    private final String staticToken;
    private final String roleId;
    private final String secretId;
    private final String approlePath;
    private final Duration readTimeout;
    private final Duration latestTtl;
    private final HttpClient http;
    private final Clock clock;

    private String token;
    private Instant tokenExpiry = Instant.MIN;
    private Integer latest;
    private Instant latestAt = Instant.MIN;

    private VaultTransitClient(Builder b) {
        if (isBlank(b.address)) throw new IllegalArgumentException("alamat Vault kosong");
        if (isBlank(b.key)) throw new IllegalArgumentException("nama key Vault Transit kosong");
        boolean approle = !isBlank(b.roleId);
        if (approle && isBlank(b.secretId)) throw new IllegalArgumentException("AppRole Vault tanpa secret_id");
        if (!approle && isBlank(b.token)) throw new IllegalArgumentException("Vault tanpa auth: isi token atau AppRole");
        this.address = stripEnd(b.address.trim(), "/");
        this.mount = strip(isBlank(b.mount) ? "transit" : b.mount.trim(), "/");
        this.key = b.key.trim();
        this.namespace = isBlank(b.namespace) ? null : b.namespace.trim();
        this.staticToken = approle ? null : b.token.trim();
        this.roleId = approle ? b.roleId.trim() : null;
        this.secretId = approle ? b.secretId.trim() : null;
        this.approlePath = strip(isBlank(b.approlePath) ? "approle" : b.approlePath.trim(), "/");
        this.readTimeout = b.readTimeout;
        this.latestTtl = b.latestTtl;
        this.clock = b.clock;
        HttpClient.Builder h = HttpClient.newBuilder().connectTimeout(b.connectTimeout);
        if (Objects.nonNull(b.sslContext)) h.sslContext(b.sslContext);
        this.http = Objects.nonNull(b.httpClient) ? b.httpClient : h.build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public String address() {
        return address;
    }

    public String mount() {
        return mount;
    }

    public String key() {
        return key;
    }

    /** bungkus data biner dengan key transit; hasil "vault:vN:..." */
    public String encrypt(byte[] plaintext) {
        return encrypt(plaintext, null);
    }

    /** dengan context (hanya untuk key transit derived=true); null = tanpa context */
    public String encrypt(byte[] plaintext, byte[] context) {
        Objects.requireNonNull(plaintext, "plaintext");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plaintext", b64(plaintext));
        body.put("context", Objects.isNull(context) ? null : b64(context));
        return data(post("/v1/" + mount + "/encrypt/" + key, body, "enkripsi"), "ciphertext");
    }

    public byte[] decrypt(String ciphertext) {
        return decrypt(ciphertext, null);
    }

    public byte[] decrypt(String ciphertext, byte[] context) {
        Objects.requireNonNull(ciphertext, "ciphertext");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ciphertext", ciphertext);
        body.put("context", Objects.isNull(context) ? null : b64(context));
        return Base64.getDecoder().decode(data(post("/v1/" + mount + "/decrypt/" + key, body, "dekripsi"), "plaintext"));
    }

    /** bungkus ulang ke versi key terbaru tanpa membuka plaintext ke aplikasi */
    public String rewrap(String ciphertext) {
        return rewrap(ciphertext, null);
    }

    public String rewrap(String ciphertext, byte[] context) {
        Objects.requireNonNull(ciphertext, "ciphertext");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ciphertext", ciphertext);
        body.put("context", Objects.isNull(context) ? null : b64(context));
        return data(post("/v1/" + mount + "/rewrap/" + key, body, "rewrap"), "ciphertext");
    }

    /** kunci data baru dari Vault (transit/datakey/plaintext): plaintext untuk dipakai, ciphertext untuk disimpan */
    public DataKey generateDataKey(int bits) {
        if (bits != 128 && bits != 256 && bits != 512) {
            throw new IllegalArgumentException("bits datakey Vault harus 128, 256 atau 512, bukan " + bits);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("bits", bits);
        Map<String, Object> res = post("/v1/" + mount + "/datakey/plaintext/" + key, body, "datakey");
        return new DataKey(Base64.getDecoder().decode(data(res, "plaintext")), data(res, "ciphertext"));
    }

    /** true bila ciphertext dibungkus versi key yang lebih lama dari versi terbaru */
    public boolean needsRewrap(String ciphertext) {
        return version(ciphertext) < latestVersion();
    }

    /** versi key dari ciphertext "vault:vN:..." */
    public static int version(String ciphertext) {
        Matcher m = VERSION.matcher(Objects.isNull(ciphertext) ? "" : ciphertext);
        if (!m.find()) throw new IllegalArgumentException("bukan ciphertext Vault Transit");
        return Integer.parseInt(m.group(1));
    }

    /** true bila teks berbentuk ciphertext Vault Transit */
    public static boolean isCiphertext(String text) {
        return Objects.nonNull(text) && VERSION.matcher(text).find();
    }

    /** latest_version key transit, di-cache (default 5 menit) */
    public synchronized int latestVersion() {
        if (Objects.isNull(latest) || Instant.now(clock).isAfter(latestAt.plus(latestTtl))) refreshLatestVersion();
        return latest;
    }

    /** baca ulang latest_version; juga memeriksa login dan keberadaan key (cocok untuk cek saat startup) */
    public synchronized int refreshLatestVersion() {
        Map<String, Object> res = send("GET", "/v1/" + mount + "/keys/" + key, null, "baca key " + key);
        Object d = res.get("data");
        Object v = d instanceof Map ? ((Map<?, ?>) d).get("latest_version") : null;
        if (!(v instanceof Number)) throw new VaultException("key Vault Transit " + mount + "/" + key + " tidak ditemukan", 0);
        latest = ((Number) v).intValue();
        latestAt = Instant.now(clock);
        return latest;
    }

    private Map<String, Object> post(String path, Map<String, Object> body, String what) {
        return send("POST", path, body, what);
    }

    private Map<String, Object> send(String method, String path, Map<String, Object> body, String what) {
        Response r = call(method, path, body, token(), what);
        if (r.status == 403 && Objects.nonNull(roleId)) {
            // token dicabut / kedaluwarsa: login ulang sekali
            synchronized (this) {
                token = null;
            }
            r = call(method, path, body, token(), what);
        }
        if (r.status / 100 != 2) throw new VaultException("Vault " + what + " gagal: HTTP " + r.status + " " + errors(r.body), r.status);
        return r.json();
    }

    /** token aktif; AppRole login ulang bila belum ada / hampir habis */
    synchronized String token() {
        if (Objects.nonNull(staticToken)) return staticToken;
        if (Objects.nonNull(token) && Instant.now(clock).isBefore(tokenExpiry.minus(RENEW_BEFORE))) return token;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("role_id", roleId);
        body.put("secret_id", secretId);
        Response r = call("POST", "/v1/auth/" + approlePath + "/login", body, null, "login");
        if (r.status / 100 != 2) throw new VaultException("login Vault AppRole gagal: HTTP " + r.status + " (cek role_id / secret_id)", r.status);
        Object a = r.json().get("auth");
        Map<?, ?> auth = a instanceof Map ? (Map<?, ?>) a : null;
        if (Objects.isNull(auth) || !(auth.get("client_token") instanceof String)) throw new VaultException("login Vault AppRole gagal: tidak ada token", r.status);
        token = (String) auth.get("client_token");
        long lease = auth.get("lease_duration") instanceof Number ? ((Number) auth.get("lease_duration")).longValue() : 0;
        // lease 0 = token tanpa batas waktu
        tokenExpiry = lease > 0 ? Instant.now(clock).plusSeconds(lease) : Instant.MAX;
        return token;
    }

    private Response call(String method, String path, Map<String, Object> body, String token, String what) {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(address + path)).timeout(readTimeout)
                .header("Accept", "application/json");
        if (Objects.nonNull(token)) req.header("X-Vault-Token", token);
        if (Objects.nonNull(namespace)) req.header("X-Vault-Namespace", namespace);
        if (Objects.isNull(body)) req.method(method, HttpRequest.BodyPublishers.noBody());
        else req.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8));
        try {
            HttpResponse<String> res = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Response(res.statusCode(), res.body());
        } catch (IOException e) {
            throw new VaultException("Vault " + address + " tidak bisa dihubungi (" + what + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VaultException("panggilan Vault terputus (" + what + ")", e);
        }
    }

    private static String data(Map<String, Object> res, String field) {
        Object d = Objects.nonNull(res) ? res.get("data") : null;
        Object v = d instanceof Map ? ((Map<?, ?>) d).get(field) : null;
        if (!(v instanceof String)) throw new VaultException("balasan Vault tanpa " + field, 0);
        return (String) v;
    }

    // pesan error Vault (bukan data kunci)
    private static String errors(String body) {
        String b = Objects.isNull(body) ? "" : body.replaceAll("\\s+", " ");
        return b.length() > 200 ? b.substring(0, 197) + "..." : b;
    }

    private static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    private static boolean isBlank(String s) {
        return Objects.isNull(s) || s.trim().isEmpty();
    }

    private static String stripEnd(String s, String c) {
        while (s.endsWith(c)) s = s.substring(0, s.length() - c.length());
        return s;
    }

    private static String strip(String s, String c) {
        while (s.startsWith(c)) s = s.substring(c.length());
        return stripEnd(s, c);
    }

    /** SSLContext yang hanya mempercayai sertifikat CA dari file PEM (mis. VAULT_CACERT) */
    public static SSLContext sslContext(Path caPem) {
        try (InputStream in = Files.newInputStream(caPem)) {
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            int i = 0;
            for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(in)) ks.setCertificateEntry("vault-ca-" + i++, c);
            if (i == 0) throw new IllegalArgumentException("file CA " + caPem + " tidak berisi sertifikat");
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, tmf.getTrustManagers(), null);
            return ssl;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("file CA " + caPem + " tidak bisa dibaca sebagai sertifikat PEM", e);
        }
    }

    /** kunci data dari {@link #generateDataKey(int)}; kosongkan {@link #plaintext()} setelah dipakai */
    public static final class DataKey {
        private final byte[] plaintext;
        private final String ciphertext;

        DataKey(byte[] plaintext, String ciphertext) {
            this.plaintext = plaintext;
            this.ciphertext = ciphertext;
        }

        public byte[] plaintext() {
            return plaintext;
        }

        public String ciphertext() {
            return ciphertext;
        }
    }

    private static final class Response {
        final int status;
        final String body;

        Response(int status, String body) {
            this.status = status;
            this.body = body;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> json() {
            if (Objects.isNull(body) || body.trim().isEmpty()) return new LinkedHashMap<>();
            try {
                Object v = Json.parse(body);
                if (v instanceof Map) return (Map<String, Object>) v;
            } catch (IllegalArgumentException e) {
                // jatuh ke error di bawah
            }
            throw new VaultException("balasan Vault bukan objek JSON (HTTP " + status + ")", status);
        }
    }

    public static final class Builder {
        private String address;
        private String mount = "transit";
        private String key;
        private String namespace;
        private String token;
        private String roleId;
        private String secretId;
        private String approlePath = "approle";
        private SSLContext sslContext;
        private HttpClient httpClient;
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration readTimeout = Duration.ofSeconds(10);
        private Duration latestTtl = Duration.ofMinutes(5);
        private Clock clock = Clock.systemUTC();

        private Builder() {
        }

        /** mis. https://vault.internal:8200 (VAULT_ADDR) */
        public Builder address(String address) {
            this.address = address;
            return this;
        }

        /** mount secrets engine transit; default "transit" */
        public Builder mount(String mount) {
            this.mount = mount;
            return this;
        }

        /** nama key transit */
        public Builder key(String key) {
            this.key = key;
            return this;
        }

        /** Vault Enterprise namespace (X-Vault-Namespace); opsional */
        public Builder namespace(String namespace) {
            this.namespace = namespace;
            return this;
        }

        /** token statis (mis. VAULT_TOKEN); diabaikan bila AppRole diisi */
        public Builder token(String token) {
            this.token = token;
            return this;
        }

        public Builder appRole(String roleId, String secretId) {
            this.roleId = roleId;
            this.secretId = secretId;
            return this;
        }

        /** secret_id dibaca dari file (mis. VAULT_SECRET_ID_FILE, hasil response wrapping/agent) */
        public Builder appRoleSecretIdFile(String roleId, Path secretIdFile) {
            try {
                return appRole(roleId, new String(Files.readAllBytes(secretIdFile), StandardCharsets.UTF_8).trim());
            } catch (IOException e) {
                throw new IllegalArgumentException("file secret_id Vault " + secretIdFile + " tidak bisa dibaca", e);
            }
        }

        /** mount auth AppRole; default "approle" */
        public Builder appRolePath(String path) {
            this.approlePath = path;
            return this;
        }

        public Builder sslContext(SSLContext sslContext) {
            this.sslContext = sslContext;
            return this;
        }

        /** percayai hanya CA dari file PEM ini (VAULT_CACERT); null = truststore JVM */
        public Builder caCert(Path caPem) {
            this.sslContext = Objects.isNull(caPem) ? null : VaultTransitClient.sslContext(caPem);
            return this;
        }

        /** HttpClient sendiri (mis. proxy); sslContext dan connectTimeout lalu diabaikan */
        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        public Builder connectTimeout(Duration d) {
            this.connectTimeout = Objects.requireNonNull(d);
            return this;
        }

        public Builder readTimeout(Duration d) {
            this.readTimeout = Objects.requireNonNull(d);
            return this;
        }

        /** lama cache latest_version; default 5 menit */
        public Builder latestVersionTtl(Duration d) {
            this.latestTtl = Objects.requireNonNull(d);
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        public VaultTransitClient build() {
            return new VaultTransitClient(this);
        }
    }
}
