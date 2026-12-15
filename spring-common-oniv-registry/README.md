# spring-common-oniv-registry

Klien [oniv-application-registry](https://bitbucket.org/spheredevops/oniv-application-registry) untuk Spring Boot 2.7
(Java 11): REST `X-Registry-Key`, cache semua tenant satu aplikasi, snapshot file, delta refresh `modified_date_from`.
Aplikasi tidak lagi membuka koneksi ke database registry; alamat database tenant (node + nama) datang dari registry,
user / password tetap dari Vault aplikasi.

## Pemakaian

```groovy
implementation "com.github.onevour.spring-commons:spring-common-oniv-registry:2.0.9"
```

```yaml
onevour:
  registry:
    enabled: true
    url: http://oniv-application-registry:8095
    key: ${REGISTRY_KEY}          # kunci klien aplikasi (POST /internal/clients), simpan di Vault
    application: SALESMAN         # HR, ERP, SALESMAN, CSA, DASHBOARD
    snapshot-file: ./registry-snapshot.json   # kosong = tanpa snapshot
    refresh-interval: 1m          # 0 = tanpa refresh berkala
    refresh-overlap: 2m           # delta diminta mundur sebesar ini
    connect-timeout: 5s
    read-timeout: 10s
    page-size: 200
```

Bean yang tersedia: `RegistryClient` (semua endpoint registry untuk aplikasi itu) dan `TenantCache`.

## Perilaku

| Keadaan | Hasil |
| --- | --- |
| start, registry terjangkau | muat semua tenant (halaman `page-size`), tulis snapshot |
| start, registry tidak terjangkau, snapshot ada | cache dari snapshot (WARN); refresh berikutnya memuat ulang semua |
| start, registry tidak terjangkau, snapshot tidak ada | context gagal start (`IllegalStateException`) |
| refresh berkala | `modified_date_from = watermark - refresh-overlap`; versi lebih tua dari cache diabaikan |
| refresh gagal | WARN, cache lama tetap dipakai |
| `find(key)` tidak ada di cache | tanya registry sekali; hasil kosong diingat 30 detik |
| tulis (`saveTenant`, `changeStatus`, `startMove`, `finishMove`) | panggil `cache.put(hasil)` supaya cache langsung sama |

`TenantChangeListener` dipanggil untuk tenant baru / berubah setelah start, mis. untuk menutup pool lama bila
`before.getDatabase().samePlacement(after.getDatabase())` false.

Snapshot hanya berisi alamat database (host, port, nama database), tanpa kredensial; ditulis ke file sementara lalu
dipindah (atomic).

Tenant yang dihapus (soft delete) di registry tidak terlihat lewat delta; tenant tetap ada di cache sampai muat ulang
penuh (restart). Pakai status `SUSPENDED` untuk menghentikan tenant.
