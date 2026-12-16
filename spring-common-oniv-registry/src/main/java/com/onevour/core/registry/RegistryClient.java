package com.onevour.core.registry;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.onevour.core.registry.model.RegistryDatabase;
import com.onevour.core.registry.model.RegistryNode;
import com.onevour.core.registry.model.RegistryNodeRequest;
import com.onevour.core.registry.model.RegistryPage;
import com.onevour.core.registry.model.RegistrySite;
import com.onevour.core.registry.model.RegistrySiteRequest;
import com.onevour.core.registry.model.RegistryTenant;
import com.onevour.core.registry.model.RegistryTenantLookup;
import com.onevour.core.registry.model.RegistryTenantRequest;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * klien REST oniv-application-registry untuk satu aplikasi (onevour.registry.application). Tidak menyimpan apa pun;
 * cache ada di {@link TenantCache}. Semua kegagalan dibungkus {@link RegistryException}.
 */
@Slf4j
public class RegistryClient {

    public static final String KEY_HEADER = "X-Registry-Key";

    public static final String TRACE_HEADER = "X-Trace-Id";

    private final HttpClient http;

    private final ObjectMapper mapper;

    private final String baseUrl;

    private final String key;

    private final String application;

    private final Duration readTimeout;

    public RegistryClient(RegistryProperties properties) {
        this(HttpClient.newBuilder().connectTimeout(properties.getConnectTimeout()).build(), properties);
    }

    RegistryClient(HttpClient http, RegistryProperties properties) {
        boolean configured = Objects.nonNull(properties.getUrl()) && Objects.nonNull(properties.getKey())
                && Objects.nonNull(properties.getApplication());
        if (!configured) {
            throw new IllegalStateException("onevour.registry.url, key, dan application wajib diisi");
        }
        this.http = http;
        this.mapper = mapper();
        this.baseUrl = properties.getUrl().replaceAll("/+$", "");
        this.key = properties.getKey();
        this.application = properties.getApplication();
        this.readTimeout = properties.getReadTimeout();
    }

    /** mapper snake_case yang sama dengan JSON registry; juga dipakai untuk file snapshot */
    public static ObjectMapper mapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        return mapper;
    }

    public String getApplication() {
        return application;
    }

    // ** tenant

    public Optional<RegistryTenant> tenant(String tenantKey) {
        return optional(() -> get(tenantPath(tenantKey), RegistryTenant.class));
    }

    /** ULID oniv-account company atau site */
    public Optional<RegistryTenantLookup> tenantByOnivId(String onivTenantId) {
        return optional(() -> get(tenantsPath() + "/oniv/" + encode(onivTenantId), RegistryTenantLookup.class));
    }

    public Optional<RegistryTenant> tenantByLoginCode(String loginCode) {
        return optional(() -> get(tenantsPath() + "/login-code/" + encode(loginCode), RegistryTenant.class));
    }

    public Optional<RegistryTenant> tenantByCompanyCode(String companyCode) {
        return optional(() -> get(tenantsPath() + "/company-code/" + encode(companyCode), RegistryTenant.class));
    }

    /**
     * satu halaman tenant urut tenant_key; modifiedFrom (epoch millis, boleh null) = hanya yang dibuat / diubah sejak itu
     */
    public RegistryPage<RegistryTenant> tenantPage(int page, int size, Long modifiedFrom) {
        String query = "?page=" + page + "&size=" + size + "&sort=tenant_key,asc";
        if (Objects.nonNull(modifiedFrom)) {
            query = query + "&modified_date_from=" + modifiedFrom;
        }
        JavaType type = mapper.getTypeFactory().constructParametricType(RegistryPage.class, RegistryTenant.class);
        return send(request(tenantsPath() + "/page" + query).GET(), type);
    }

    public RegistryTenant saveTenant(String tenantKey, RegistryTenantRequest request) {
        return send(request(tenantPath(tenantKey)).PUT(body(request)), type(RegistryTenant.class));
    }

    /** status ACTIVE / READ_ONLY / SUSPENDED */
    public RegistryTenant changeStatus(String tenantKey, String status, String suspendReason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        body.put("suspend_reason", suspendReason);
        return send(request(tenantPath(tenantKey) + "/status").PUT(body(body)), type(RegistryTenant.class));
    }

    /** mulai pindah; placement tetap di asal sampai {@link #finishMove} DONE */
    public RegistryTenant startMove(String tenantKey, String dbKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("db_key", dbKey);
        return send(request(tenantPath(tenantKey) + "/move").POST(body(body)), type(RegistryTenant.class));
    }

    /** DONE = placement pindah ke tujuan; FAILED = tetap di asal */
    public RegistryTenant finishMove(String tenantKey, String status, String error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        body.put("error", error);
        return send(request(tenantPath(tenantKey) + "/move/result").POST(body(body)), type(RegistryTenant.class));
    }

    public List<RegistrySite> sites(String tenantKey) {
        return send(request(tenantPath(tenantKey) + "/sites").GET(), listOf(RegistrySite.class));
    }

    public RegistrySite saveSite(String tenantKey, String siteId, RegistrySiteRequest request) {
        String path = tenantPath(tenantKey) + "/sites/" + encode(siteId);
        return send(request(path).PUT(body(request)), type(RegistrySite.class));
    }

    // ** katalog

    public List<RegistryNode> nodes() {
        return send(request(applicationPath() + "/nodes").GET(), listOf(RegistryNode.class));
    }

    public RegistryNode saveNode(String nodeKey, RegistryNodeRequest request) {
        String path = applicationPath() + "/nodes/" + encode(nodeKey);
        return send(request(path).PUT(body(request)), type(RegistryNode.class));
    }

    public List<RegistryDatabase> databases() {
        return send(request(applicationPath() + "/databases").GET(), listOf(RegistryDatabase.class));
    }

    public Optional<RegistryDatabase> database(String dbKey) {
        return optional(() -> get(applicationPath() + "/databases/" + encode(dbKey), RegistryDatabase.class));
    }

    /** database utama aplikasi (tabel global); kosong bila belum ditandai di registry */
    public Optional<RegistryDatabase> mainDatabase() {
        return optional(() -> get(applicationPath() + "/databases?main=true", RegistryDatabase.class));
    }

    public RegistryDatabase saveDatabase(String dbKey, String nodeKey, String databaseName) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("node_key", nodeKey);
        body.put("database_name", databaseName);
        String path = applicationPath() + "/databases/" + encode(dbKey);
        return send(request(path).PUT(body(body)), type(RegistryDatabase.class));
    }

    // ** http

    private String applicationPath() {
        return "/internal/applications/" + encode(application);
    }

    private String tenantsPath() {
        return applicationPath() + "/tenants";
    }

    private String tenantPath(String tenantKey) {
        return tenantsPath() + "/" + encode(tenantKey);
    }

    private <T> T get(String path, Class<T> type) {
        return send(request(path).GET(), type(type));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(readTimeout)
                .header(KEY_HEADER, key)
                .header("Accept", "application/json");
    }

    private HttpRequest.BodyPublisher body(Object value) {
        try {
            return HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(value), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalArgumentException("body registry tidak bisa dibuat", e);
        }
    }

    private <T> T send(HttpRequest.Builder builder, JavaType type) {
        HttpRequest request = builder.header("Content-Type", "application/json").build();
        HttpResponse<String> response = exchange(request);
        String traceId = response.headers().firstValue(TRACE_HEADER).orElse(null);
        JsonNode envelope = readEnvelope(response, traceId);
        boolean success = response.statusCode() >= 200 && response.statusCode() < 300;
        if (!success) {
            throw failure(request, response.statusCode(), envelope, traceId);
        }
        return mapper.convertValue(envelope.path("result"), type);
    }

    private HttpResponse<String> exchange(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RegistryException("registry dibatalkan: " + request.method() + " " + request.uri().getPath(), e);
        } catch (IOException e) {
            throw new RegistryException("registry tidak terjangkau: " + request.method() + " " + request.uri().getPath(), e);
        }
    }

    private JsonNode readEnvelope(HttpResponse<String> response, String traceId) {
        String text = response.body();
        if (Objects.isNull(text) || text.isEmpty()) {
            return mapper.createObjectNode();
        }
        try {
            return mapper.readTree(text);
        } catch (IOException e) {
            throw new RegistryException(response.statusCode(), null, "response registry bukan JSON", traceId);
        }
    }

    private RegistryException failure(HttpRequest request, int status, JsonNode envelope, String traceId) {
        String code = envelope.path("errors").path("code").asText(null);
        String message = envelope.path("message").asText("registry HTTP " + status);
        log.debug("registry {} {} gagal {} {} trace {}", request.method(), request.uri().getPath(), status, code, traceId);
        return new RegistryException(status, code, message, traceId);
    }

    private <T> Optional<T> optional(Lookup<T> lookup) {
        try {
            return Optional.ofNullable(lookup.call());
        } catch (RegistryException e) {
            if (e.isNotFound()) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private JavaType type(Class<?> type) {
        return mapper.getTypeFactory().constructType(type);
    }

    private JavaType listOf(Class<?> type) {
        return mapper.getTypeFactory().constructCollectionType(List.class, type);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private interface Lookup<T> {
        T call();
    }
}
