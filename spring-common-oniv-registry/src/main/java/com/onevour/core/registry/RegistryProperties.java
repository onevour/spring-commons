package com.onevour.core.registry;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * onevour.registry.*: klien oniv-application-registry dengan cache tenant.
 * <pre>
 * onevour:
 *   registry:
 *     enabled: true
 *     url: http://oniv-application-registry:8095
 *     key: ${REGISTRY_KEY}            # kunci klien aplikasi, dari Vault
 *     application: SALESMAN
 *     snapshot-file: ./registry-snapshot.json
 *     refresh-interval: 1m
 * </pre>
 */
@ConfigurationProperties(prefix = "onevour.registry")
public class RegistryProperties {

    /** aktifkan klien + cache */
    private boolean enabled;

    /** alamat registry tanpa garis miring di akhir */
    private String url;

    /** kunci klien (X-Registry-Key) */
    private String key;

    /** kode aplikasi: HR, ERP, SALESMAN, CSA, DASHBOARD */
    private String application;

    /** salinan terakhir cache; dipakai saat start bila registry tidak terjangkau. Kosong = tanpa snapshot */
    private String snapshotFile = "./registry-snapshot.json";

    /** jeda delta refresh (modified_date_from); 0 = mati */
    private Duration refreshInterval = Duration.ofMinutes(1);

    /** delta diminta mundur sebesar ini dari modified_date terbesar, menutup transaksi yang commit terlambat */
    private Duration refreshOverlap = Duration.ofMinutes(2);

    private Duration connectTimeout = Duration.ofSeconds(5);

    private Duration readTimeout = Duration.ofSeconds(10);

    /** ukuran halaman saat memuat semua tenant (maks registry 200) */
    private int pageSize = 200;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getKey() {
        return key;
    }

    public void setKey(String key) {
        this.key = key;
    }

    public String getApplication() {
        return application;
    }

    public void setApplication(String application) {
        this.application = application;
    }

    public String getSnapshotFile() {
        return snapshotFile;
    }

    public void setSnapshotFile(String snapshotFile) {
        this.snapshotFile = snapshotFile;
    }

    public Duration getRefreshInterval() {
        return refreshInterval;
    }

    public void setRefreshInterval(Duration refreshInterval) {
        this.refreshInterval = refreshInterval;
    }

    public Duration getRefreshOverlap() {
        return refreshOverlap;
    }

    public void setRefreshOverlap(Duration refreshOverlap) {
        this.refreshOverlap = refreshOverlap;
    }

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    public Duration getReadTimeout() {
        return readTimeout;
    }

    public void setReadTimeout(Duration readTimeout) {
        this.readTimeout = readTimeout;
    }

    public int getPageSize() {
        return pageSize;
    }

    public void setPageSize(int pageSize) {
        this.pageSize = pageSize;
    }
}
