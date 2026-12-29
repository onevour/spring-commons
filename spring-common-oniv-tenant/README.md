# spring-common-oniv-tenant

Satu mekanisme database tenant untuk semua aplikasi yang terintegrasi dengan oniv-account: ERP (sds-desktop-api),
HR (sds-absence-api), Salesman (sds-mobile-api), CSA (csa-express-api), dan DRC (drc-mobile). Tujuannya **paham satu,
paham semua**: config, tabel, path provisioning, role Vault, dan alur pindah DB sama di setiap aplikasi; yang berbeda
hanya hook data bisnis.

Aturan bersama ada di engineering-standard `standards/oniv-tenant-database.md`. Dokumen ini menjelaskan cara memakai
library-nya.

Library ini memakai:

- [`spring-common-oniv-registry`](../spring-common-oniv-registry/README.md): peta tenant dan database dibaca dari
  oniv-application-registry (`reg_tenant`, `reg_tenant_site`, `reg_database`, `reg_node`).
- [`spring-common-vault-db`](../spring-common-vault-db/README.md): user database dari Vault, dirotasi tanpa restart.

Library ini tidak dipakai oleh sds-dashboard-api, oniv-application-registry, dan drc-admin-api, karena ketiganya
berdiri sendiri dan tidak punya database tenant.

## Isi

- [Prinsip](#prinsip)
- [Pemakaian](#pemakaian)
- [Konfigurasi](#konfigurasi)
- [Database utama dan database tenant](#database-utama-dan-database-tenant)
- [Routing: TenantContext dan TenantRouting](#routing-tenantcontext-dan-tenantrouting)
- [Hook aplikasi](#hook-aplikasi)
- [Provisioning API](#provisioning-api)
- [Pindah database](#pindah-database)
- [Status tenant dan maintenance](#status-tenant-dan-maintenance)
- [User database dan Vault](#user-database-dan-vault)
- [Kode status error](#kode-status-error)
- [Checklist aplikasi baru](#checklist-aplikasi-baru)
- [Batasan yang diketahui](#batasan-yang-diketahui)

## Prinsip

1. **Tidak ada alamat atau user database di config.** Tidak ada host, URL, nama database, user, atau password di
   `application.yaml`, env, maupun Consul. Database utama dan database tenant berasal dari registry; user berasal dari
   Vault. Satu-satunya pengecualian adalah `app.database.local`, dan hanya untuk profil `local` / `test`.
2. **Peta tenant hanya di satu tempat**, yaitu `reg_tenant` di registry. oniv-account satu-satunya penulis registry.
   Aplikasi hanya membaca, tanpa tabel peta lokal.
3. **Path provisioning sama di semua aplikasi**, yaitu `/api/internal/provisioning/tenants/...` dengan header
   `X-Provisioning-Key`.
4. **Role provisioner per aplikasi per node**, yaitu `<role>-provisioner[-<node>]`. Kunci node berlaku per produk
   (`n1-shared` CSA dan `n1-shared` Salesman adalah server berbeda), jadi provisioner tidak dibagi antar aplikasi.
5. **Pindah DB = maintenance.** Selama data tenant dipindah, tidak ada yang boleh membaca atau menulis data tenant itu.
6. **Versi library sama** di semua aplikasi.

## Pemakaian

```groovy
// sementara, sampai tag JitPack dirilis
repositories { mavenLocal() }
dependencies {
    implementation 'com.onevour.core:spring-common-oniv-tenant:2.1.0'
}
// setelah rilis:
// implementation 'com.github.onevour.spring-commons:spring-common-oniv-tenant:<tag>'
```

Untuk publikasi lokal dari repo ini:

```bash
./gradlew :spring-common-oniv-tenant:test :spring-common-oniv-tenant:publishToMavenLocal
```

Aplikasi wajib menyediakan Spring Boot 2.7 web, JDBC, HikariCP, `spring-vault-core`, Jackson, serta driver database
(PostgreSQL atau MariaDB). Library ini hanya mendeklarasikannya sebagai `compileOnly`.

Auto-config `OnivTenantAutoConfiguration` aktif bila `app.database.engine` diisi. Auto-config ini berjalan sebelum
`DataSourceAutoConfiguration`, jadi `spring.datasource.*` tidak dipakai dan sebaiknya dihapus.

## Konfigurasi

Satu-satunya config database aplikasi:

```yaml
app:
  database:
    engine: postgresql          # postgresql (ERP, HR) atau mariadb (Salesman, CSA, DRC)
    vault:
      role: sds-absence-api     # role runtime node utama; node lain = <role>-<node>
    migrate-on-start: true      # opsional, default true

onevour:
  registry:
    enabled: true               # wajib di dev / prod: database utama dibaca dari registry
    url: http://oniv-application-registry:8095
    application: HR
    # key dari Vault KV (onevour.registry.key)
  vault:
    database:
      enabled: true             # wajib di dev / prod: user database dari Vault
      mode: static
```

Kunci provisioning `app.provisioning.key` disimpan di Vault KV `secret/<aplikasi>/<profil>`, tidak di yaml atau env.

Profil `local` dan `test` (laptop, test) boleh memakai database utama sendiri tanpa registry dan tanpa Vault:

```yaml
app:
  database:
    local:
      url: ${DB_URL:jdbc:postgresql://localhost:5432/sds_absence}
      username: ${DB_USERNAME:postgres}
      password: ${DB_PASSWORD:postgres}
```

Bila `app.database.local.url` diisi di profil lain, aplikasi menolak start. Engine di URL wajib sama dengan
`app.database.engine`.

Nilai lain sudah ditetapkan library dan tidak bisa diubah per aplikasi:

| Nilai | Isi |
| --- | --- |
| pool per database | maksimal 10 koneksi, idle 10 menit, connect timeout 10 detik |
| zona waktu sesi | PostgreSQL `SET TIME ZONE 'UTC'`, MariaDB `SET time_zone = '+00:00'` |
| cache site per tenant | 30 detik; registry tidak terjangkau = daftar terakhir dipakai |

Satu-satunya nilai TLS (2.6.1), bersama per lingkungan di Consul `config/application,<profile>`, bukan per aplikasi:
`app.database.tls.ca-path` = file PEM CA server DB untuk pindah wajib TLS (lihat "Pindah wajib TLS (2.6.1)"). Kosong =
PostgreSQL `~/.postgresql/root.crt` user proses, MariaDB truststore JVM. Hanya huruf, angka, `_ . / : \ -`.

## Database utama dan database tenant

**Database utama** adalah database `reg_database` aplikasi itu yang bertanda `is_main` di registry (migrasi registry
V5). Database ini dibaca sekali saat start dan dipakai untuk tabel global aplikasi serta tabel `oniv_tenant_move`.
Bila registry belum menandai database utama, aplikasi gagal start dengan pesan
`registry belum menandai database utama aplikasi ini (reg_database is_main)`.

**Database tenant** adalah `reg_tenant.database` milik tenant. Satu database bisa berisi banyak tenant (`SHARED`) atau
satu tenant saja (`DEDICATED`, `ISOLATED`). Pool dibuka saat pertama dipakai, satu pool per `node/nama database`
(`DatabasePlacement.poolKey()`), sehingga tenant di database yang sama berbagi pool.

Bean yang tersedia:

| Bean | Guna |
| --- | --- |
| `TenantDataSource dataSource` (`@Primary`) | DataSource untuk JPA, JdbcTemplate, dan transaksi aplikasi; memilih database dari `TenantContext` |
| `HikariDataSource mainDataSource` | pool database utama, untuk kode yang selalu bekerja di database utama |
| `MainDatabase` | placement database utama (`getPlacement()`, `isLocal()`) |
| `TenantRouting` | tenant, site, dan database dari registry beserta pool-nya |
| `NodeCatalog`, `TenantPools`, `TenantDatabaseCreator` | dipakai library; aplikasi jarang memakainya langsung |

## Routing: TenantContext dan TenantRouting

`TenantDataSource` memilih database per koneksi dengan urutan berikut:

1. Bila `TenantContext.current()` berisi tenant key, dipakai database tenant itu.
2. Bila tidak ada tenant tetapi `TenantContext.currentDatabase()` berisi kunci database, dipakai database itu.
3. Bila keduanya kosong, dipakai database utama.

```java
// aplikasi per tenant (ERP, Salesman, CSA, DRC): filter request mengisi tenant
TenantContext.run(tenantKey, () -> service.doWork());
String hasil = TenantContext.call(tenantKey, () -> repository.find(...));

// aplikasi per database (HR): kunci = reg_database.db_key
TenantContext.callInDatabase("shared2", () -> job.execute());
```

`TenantContext` disimpan per thread. Isi konteks **sebelum** transaksi dibuka, karena koneksi yang sudah terikat
transaksi tidak berpindah database. Selalu bersihkan konteks di akhir request (`TenantContext.clear()` di `finally`);
`call` / `run` / `callInDatabase` mengembalikan konteks sebelumnya secara otomatis.

`TenantRouting` dipakai untuk membaca registry:

| Method | Isi |
| --- | --- |
| `find(key)` | tenant (`RoutedTenant`) dari tenant key; kunci `company-site` diselesaikan lewat site company |
| `require(key)` | seperti `find`, tetapi 404 bila tidak ada, 423 bila tidak aktif, 409 bila belum punya database |
| `findByOnivTenantId(id)`, `findByLoginCode(code)` | cari tenant dari id oniv atau kode login |
| `sites(tenant)` | site company dari `reg_tenant_site` (cache 30 detik) |
| `all()`, `usableKeys()` | semua tenant aplikasi, dan kunci tenant yang aktif atau read-only |
| `dataSource(tenant)` | pool database tenant |
| `databases()`, `sameDatabase(tenant)` | satu tenant per database (dilewati bila sedang pindah); tenant lain di database yang sama |
| `databaseKeys()`, `databaseDataSource(dbKey)` | kunci `reg_database.db_key` yang dipakai aplikasi dan pool-nya (404 bila kunci tidak terdaftar) |
| `evict(key)`, `put(tenant)` | buang atau isi cache satu tenant |

`RoutedTenant` memberi `isActive()`, `isUsable()` (aktif atau read-only), `isReadOnly()` (READ_ONLY atau sedang pindah),
dan `isMoving()` (sedang pindah DB).

## Hook aplikasi

Hanya tiga interface ini yang boleh berbeda antar aplikasi. Provisioning API aktif bila aplikasi menyediakan bean
`TenantSchema` **dan** `TenantSeeder`.

### TenantSchema

```java
@Component
public class HrTenantSchema implements TenantSchema {
    @Override
    public void migrate(DataSource dataSource, RoutedTenant tenant) {
        // Flyway lokasi tenant, tanpa data dummy; wajib idempoten
    }
}
```

`migrate` dipanggil saat tenant dibuat, saat database tujuan pindah DB disiapkan, dan saat start untuk semua tenant
bila `app.database.migrate-on-start=true`. Tenant yang gagal dimigrasi saat start hanya dicatat di log; tenant lain
tetap berjalan. Banyak tenant bisa berada di satu database, jadi sebaiknya migrasi dilakukan sekali per `poolKey`.

### TenantSeeder

Isi data bisnis tenant. Semua method wajib idempoten, karena oniv-account mengulang job yang gagal. Fitur yang tidak
di-override menjawab 404 dengan `"error": "NOT_IMPLEMENTED"`.

| Method | Dipanggil oleh | Catatan |
| --- | --- | --- |
| `tenantKey(request)` | `POST /tenants` sebelum seed | isi bila kunci sudah diketahui (mis. id dari sequence); library mendaftarkan tenant lalu menjalankan `seed` di dalam `TenantContext`-nya, sehingga JPA bisa dipakai |
| `seed(ds, tenant, request)` | `POST /tenants` | company, site pertama, admin; wajib mengisi `external_id` (= tenant key registry) |
| `modules(...)` | `PUT /tenants/{id}/modules` | daftar juga disimpan di atribut registry `modules` |
| `limits(...)` | `PUT /tenants/{id}/limits` | juga disimpan di atribut registry `limits` |
| `codes(...)` | `PUT /tenants/{id}/codes` | CID / SID dari oniv; balikan `site_id` aplikasi |
| `statusChanged(...)` | suspend / resume | registry sudah berubah; mis. cabut sesi login |
| `siteTenantKey(parent, request)` | `POST /tenants/{id}/sites` | aplikasi per site: site = tenant baru di database company |
| `addSite`, `updateSite`, `siteStatus` | endpoint site | site tambahan, perubahan site, status site |
| `createUser`, `userActive` | endpoint user | user anggota dari oniv. 2.10.0: `userActive(ds, tenant, accountId, siteId, active)`, wajib diganti oleh aplikasi yang tenant-nya memuat beberapa site; bawaan memanggil `userActive` tanpa site. 2.6.0: `ProvisionUserRequest` opsional `external_id` (kode bisnis cabang, unik per site), `previous_account_id` / `previous_login` (akun MANAGED lama setelah pindah site, fallback MOVE_USER: tautkan data lama) |
| `moveUser(ds, tenant, previousAccountId, request)` | `POST /tenants/{id}/users/{previousAccountId}/move` (2.6.0, MOVE_USER) | akun MANAGED pindah site = akun baru: tautkan user lama ke `account_id` baru; idempoten (previous, baru); balikan `user_id`. Bawaan **501**: oniv menjalankan fallback CREATE_USER + deactivate |
| `updateUser(ds, tenant, accountId, request)` | `PUT /tenants/{id}/users/{accountId}` (2.6.0, UPDATE_USER) | `external_id` / nama berubah; `login` hanya informasi. Bawaan **501**: oniv mencatat unsupported |

Semua hook untuk tenant yang sudah dikenal berjalan di dalam `TenantContext` tenant itu, dan `DataSource` yang
diberikan adalah database tenant itu.

### TenantDataMover

Aplikasi hanya menyebut tabel tenant dan syarat barisnya. Salin dan hapus dikerjakan library (`TenantRows`), sama di
semua aplikasi dan engine.

```java
@Component
public class CsaTenantDataMover implements TenantDataMover {
    @Override
    public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) throws SQLException {
        List<TenantTable> tables = new ArrayList<>();
        for (String name : TenantTables.withColumns(connection, "company_id", "site_id")) {
            tables.add(TenantTable.rows(name, "`company_id` = ? AND `site_id` = ?", company, site));
        }
        return tables;
    }
}
```

| Bagian | Arti |
| --- | --- |
| `tables(connection, tenant, COPY / REMOVE / PURGE)` | daftar tabel, induk dulu; hapus memakai urutan terbalik. Tabel yang tidak boleh dihapus tidak dimasukkan ke daftar `REMOVE`. `PURGE` (2.4.0) = semua baris tenant, termasuk company / site / user / sesi |
| `TenantTable.rows(name, where, params...)` | baris tenant; parameter `?` berurutan, `Collection` diikat sebagai array (PostgreSQL `= any(?)`) |
| `TenantTable.all(name)` | semua baris (katalog global) |
| `.onlyIfTargetEmpty()` | disalin hanya bila tujuan belum punya barisnya (katalog, data company yang dipakai beberapa site) |
| `.removeOnly()` | tidak disalin, hanya dihapus (sesi login, kode sekali pakai) |
| `.newIds(col)` / `.newIdsWhenTargetShared(col)` | kolom auto id tidak disalin, tujuan memberi id baru (urutan tetap). Hanya untuk tabel tanpa anak yang merujuk id itu |
| `prepare(connection)` | dijalankan di awal setiap transaksi (mis. HR menyalakan `app.bypass_rls`) |
| `beforeCopy(source, target, tables)` | cek tambahan sebelum baris pertama ditulis (mis. ERP menyebut username yang sudah dipakai company lain) |
| `TenantTables.columns / withColumns / foreignParents / order` | bantuan mencari tabel dari skema dan mengurutkan induk dulu |

Tanpa bean ini, pindah DB menjawab 404 NOT_IMPLEMENTED.

## Provisioning API

Base path selalu `/api/internal/provisioning`. Library menghitung mapping dari `server.servlet.context-path`:

| context-path | mapping controller |
| --- | --- |
| kosong | `/api/internal/provisioning` |
| `/api` | `/internal/provisioning` |
| lainnya | aplikasi menolak start |

Header `X-Provisioning-Key` dibandingkan constant-time dengan `app.provisioning.key`. Kunci kosong atau kurang dari 16
karakter berarti API mati dan semua panggilan dijawab 403. `{id}` di path boleh berupa tenant key registry
(`external_id`) atau `tenant_id` oniv.

| Method | Path | Hasil |
| --- | --- | --- |
| POST | `/tenants` | 200 `{external_id, login_url, admin_username, site_id, ...}` |
| GET | `/tenants/{id}` | status tenant dan status pindah DB |
| PUT | `/tenants/{id}/modules` | 204 |
| PUT | `/tenants/{id}/limits` | 204 |
| PUT | `/tenants/{id}/codes` | 200 `{site_id}` |
| POST | `/tenants/{id}/suspend` | 204; body `{reason, mode}`, `mode` = `SUSPENDED` (default) atau `READ_ONLY` |
| POST | `/tenants/{id}/resume` | 204 |
| POST | `/tenants/{id}/move` | 202; pindah berjalan di latar. Body `{database, online, tls_required}`; `online: true` = pindah online (2.6.0); `tls_required: true` = semua koneksi pindah TLS terverifikasi (2.6.1), 422 `MOVE_TLS_REQUIRED` / `MOVE_TLS_FAILED` bila cek awal TLS gagal |
| POST | `/tenants/{id}/move/cutover` | (2.6.0) 202; pindah online yang `READY`, setelah oniv mencatat `MOVING` |
| POST | `/tenants/{id}/placement/evict` | 204; baca ulang tenant dari registry |
| POST | `/tenants/{id}/head-office` | pindah kantor pusat company produk (sejak 2.7.0): body `{move_id, from_tenant_id, to_tenant_id, from_site_id, to_site_id, reason}`, jawab `200 {status: DONE \| ALREADY_DONE}`. Registry `oniv_tenant_id` harus from atau to (selain itu 409 `TENANT_MISMATCH`). Hook `TenantSeeder.headOfficeMoved`, idempoten dan dua arah (batal = from / to ditukar). Tanpa hook: 404 `NOT_IMPLEMENTED` |
| POST | `/tenants/{id}/exports` | ekspor data tenant untuk pelanggan (sejak 2.7.0): body `{export_id, oniv_tenant_id}`, jawab `202 {status: RUNNING}` lalu dikerjakan di belakang; `200` bila sudah `READY`. Idempoten per `export_id`. Hook `TenantSeeder.exportExcluded()` (tabel / kolom rahasia) wajib; tanpa hook 404 `NOT_IMPLEMENTED` |
| GET | `/tenants/{id}/exports/{export_id}` | status ekspor: `RUNNING`, `READY` (`rows`, `tables`, `files`, `size_bytes`), `FAILED` (`error`; POST lagi = ulang) |
| GET | `/tenants/{id}/exports/{export_id}/file` | isi ZIP (`application/zip`): `tables/NNN-<tabel>.csv` (UTF-8 BOM, CRLF), `files/<store>/<key>`, `manifest.json` |
| DELETE | `/tenants/{id}/exports/{export_id}` | hapus ZIP + catatan; purge tenant menghapus semua ekspornya |
| POST | `/tenants/{tenantKey}/purge` | (2.4.0) 200 `{tenant_key, status, mode, tables, rows, duration_ms}`; body `{oniv_tenant_id, reason}`. Lihat [Purge](#purge-240) |
| POST | `/tenants/{id}/sites` | 200 `{site_id, login_url}` |
| PUT | `/tenants/{id}/sites/{siteId}` | 204 |
| PUT | `/tenants/{id}/sites/{siteId}/modules` | 204 (`siteModules`, langganan per site) |
| PUT | `/tenants/{id}/sites/{siteId}/limits` | 204 (`siteLimits`) |
| POST | `/tenants/{id}/sites/{siteId}/suspend` | 204 |
| POST | `/tenants/{id}/sites/{siteId}/resume` | 204 |
| POST | `/tenants/{id}/users` | 200 `{user_id}` |
| POST | `/tenants/{id}/users/{accountId}/deactivate` | 204; body opsional `{site_id}` (2.10.0): hanya akses di site itu, tanpa `site_id` seluruh tenant. 2.10.1: tanpa body diterima dengan Content-Type apa pun (2.10.0 menolak Content-Type form 415), body rusak 400 |
| POST | `/tenants/{id}/users/{accountId}/activate` | 204; body opsional `{site_id}` (2.10.0): hanya akses di site itu, tanpa `site_id` seluruh tenant. 2.10.1: tanpa body diterima dengan Content-Type apa pun (2.10.0 menolak Content-Type form 415), body rusak 400 |
| POST | `/tenants/{id}/users/{previousAccountId}/move` | (2.6.0) 200 `{user_id}`; body `{tenant_id, site_id, site_code, previous_account_id, previous_login, account_id, login, external_id, name, account_type}`; 400 tanpa `account_id` / akun sama / `previous_account_id` beda path; 501 bila aplikasi belum mendukung |
| PUT | `/tenants/{id}/users/{accountId}` | (2.6.0) 204; body `{tenant_id, account_id, login, external_id, name}`; 400 bila `account_id` beda path; 501 bila aplikasi belum mendukung |

Alur `POST /tenants`:

1. Payload `database` (`key` node, `name`, `engine`, `host`, `port`, `tier`) dari oniv-account dibaca menjadi
   `DatabasePlacement`.
2. Database fisik dibuat dengan user provisioner node (`TenantDatabaseCreator`). Bila sudah ada, database lama dipakai.
3. `TenantSchema.migrate`, lalu `TenantSeeder.seed`.
4. oniv-account mencatat hasilnya di registry. Sampai saat itu library menyimpan tenant sementara di cache.

Respons gagal berbentuk `{"message": "..."}` dengan status dari `TenantDatabaseException`. Rute pengguna (create,
move, update, activate, deactivate) menjawab 409 selama tenant maintenance pindah database (registry MOVING); oniv
mengulang job setelahnya.

## Pindah database

oniv-account menandai tenant `MOVING` di registry, lalu memanggil `POST /tenants/{id}/move` dengan body
`{"database": {...}}`. Pekerjaan berjalan di latar (`TenantMoveService`), satu pindah pada satu waktu, dan dicatat di
tabel `oniv_tenant_move` di database utama (dibuat otomatis).

| Langkah | Isi |
| --- | --- |
| `READ_ONLY` | tenant maintenance; tunggu semua instance membaca ulang registry dan request yang berjalan selesai |
| `COPYING` | database tujuan dibuat, `TenantSchema.migrate`, lalu baris disalin per batch (`TenantRows.copy`) |
| `SWITCHING` | `GET /tenants/{id}` menjawab DONE dengan database tujuan; tunggu oniv mengganti database di registry |
| `CLEANING` | registry sudah di tujuan; tunggu instance lain, lalu baris tenant dihapus dari database asal (`TenantRows.remove`) |
| `DONE` / `FAILED` | selesai, atau gagal |

### Pindah online (2.6.0)

Body `{"database": {...}, "online": true}`: tenant **tidak** maintenance selama salin. Library memasang trigger log
perubahan di database asal (`oniv_tenant_move_change`, PostgreSQL dan MariaDB), menyalin per chunk keyset 10.000 baris
yang bisa dilanjutkan (`oniv_tenant_move_table`), lalu mengejar perubahan. `GET /tenants/{id}` menjawab `SYNCING`, lalu
`READY`, dengan `move_progress`. oniv mencatat `MOVING`, memanggil `POST /tenants/{id}/move/cutover`, dan menunggu
`DONE` / `FAILED` seperti pindah biasa. Batas di `onevour.tenant.move.*` (`MoveLimits`): kejar 2 jam, maintenance
cutover 10 menit. Tabel yang disalin utuh saat cutover (tanpa primary key, `newIds`, syarat tenant bukan kolom langsung) dihitung dulu:
di atas `full-copy-max-rows` (100.000 per tabel) atau perkiraan di atas `cutover-target` (5 menit, 10.000 baris/detik)
= 409 `ONLINE_MOVE_NOT_SUITABLE` tanpa trigger, dan FAILED bila tumbuh melewati batas saat READY.
**Jangan deploy migrasi skema selama tenant pindah online** (`TenantMoveService.isSyncing`). Rincian:
[docs/large-tenant-design.md §4](docs/large-tenant-design.md).

Cara `TenantRows` menyalin, sama di semua aplikasi:

1. Database asal dibaca dalam satu transaksi baca (satu snapshot), bertahap per 500 baris.
2. Sebelum menulis apa pun: tabel tujuan yang sudah berisi baris tenant ini menggagalkan pindah, lalu `beforeCopy`.
3. Tujuan ditulis dan di-commit per 500 baris. Tenant besar tidak menahan satu transaksi panjang di server tujuan, jadi
   aman juga untuk server lain atau jarak jauh.
4. Trigger aplikasi (PostgreSQL) dimatikan hanya di dalam transaksi batch itu dan menyala lagi sebelum commit. MariaDB
   mematikan cek foreign key untuk sesi itu saja.
5. Jumlah baris per tabel dicocokkan (asal, disalin, tujuan), lalu sequence tujuan dinaikkan.
6. Gagal di tengah: semua baris tenant yang sudah masuk tujuan dihapus lagi (anak dulu), sehingga tujuan kembali
   seperti semula.

Pindah ke server lain berjalan dengan cara yang sama, karena library membuka pool ke kedua node. Syaratnya: node tujuan
terdaftar di `reg_node`, engine sama (beda engine = 422), role Vault `<role>-<node>` dan `<role>-provisioner-<node>` ada,
dan server aplikasi bisa menjangkau node itu. Id baris tidak diubah (kecuali tabel `newIds`), jadi key unik yang sudah
dipakai tenant lain di tujuan menggagalkan pindah dengan pesan jelas.

Bila gagal sebelum registry diganti, tenant tetap di database asal dan salinan di tujuan dihapus. Saat aplikasi start,
pindah yang terputus di `READ_ONLY` / `COPYING` ditandai `FAILED`, sedangkan yang terputus di `SWITCHING` / `CLEANING`
dilanjutkan.

### Pindah wajib TLS (2.6.1)

Pindah lintas data center wajib TLS. Library tidak tahu letak data center server DB, jadi oniv-account (yang mencatat
`data_center` dan `tls_required` per server DB) mengirim field opsional `tls_required` di body move, untuk pindah biasa
maupun online:

```json
{"database": {"key": "pg-sgp", "name": "erp_4_a", "host": "...", "port": 5432, "tier": "DEDICATED"},
 "online": true, "tls_required": true}
```

`tls_required: true`:

1. **Semua** koneksi pindah ke asal dan tujuan memakai TLS dengan sertifikat diverifikasi (CA + nama host): salin,
   trigger penangkap, Flyway tujuan, hapus salinan / asal (pool terpisah `TenantPools.getVerified`, user runtime
   sama), dan `CREATE DATABASE` tujuan (user provisioner, `TenantDatabaseCreator.ensure(placement, true)`).
   - PostgreSQL: `sslmode=verify-full` (+ `sslrootcert=<app.database.tls.ca-path>`).
   - MariaDB Connector/J 3.x: `sslMode=verify-full` (+ `serverSslCert=<app.database.tls.ca-path>`).
2. Cek awal sinkron sebelum catatan pindah, trigger, atau salinan dibuat: satu koneksi TLS ke database asal dan ke
   server tujuan. Gagal = `422` dengan `error`:
   - `MOVE_TLS_REQUIRED`: server DB tidak menerima TLS;
   - `MOVE_TLS_FAILED`: verifikasi gagal (CA tidak dipercaya, nama host tidak cocok, file CA tidak terbaca, handshake).
3. Gagal TLS di tengah pindah = `FAILED` seperti gagal lain, `move_error` diawali kode yang sama. **Tidak pernah**
   dicoba ulang tanpa TLS.
4. Disimpan di `oniv_tenant_move.tls_required`: pindah yang dilanjutkan setelah restart tetap TLS. Permintaan
   `tls_required` ke tujuan yang sama dengan pindah tanpa TLS yang sedang berjalan = `409`.

Tanpa `tls_required` (pindah di dalam satu data center, atau oniv lama) = URL dan pool persis seperti 2.6.0. Koneksi
runtime aplikasi ke database tenant setelah pindah tidak diubah 2.6.1.

## Status tenant dan maintenance

| Status registry | Library | Aplikasi (filter / interceptor) |
| --- | --- | --- |
| `ACTIVE` | normal | normal |
| `READ_ONLY` | pool tetap dibuka | tulis ditolak 403 `SUBSCRIPTION_READ_ONLY`, baca boleh |
| `SUSPENDED` | `TenantDataSource` menolak 423 | semua request ditolak 403 `SUBSCRIPTION_SUSPENDED` |
| sedang pindah (`move.status = MOVING`) | `TenantDataSource` menolak 503; hook provisioning menjawab 409 (oniv mengulang) | **maintenance**: baca dan tulis ditolak 403 `TENANT_MOVING` |

Aturan maintenance berlaku untuk request, job, dan listener: selama pindah, data tenant tidak boleh dibaca maupun
ditulis. `GET /tenants/{id}` dan `placement/evict` tetap boleh, supaya oniv bisa memantau pindah. ERP masih mengizinkan
logout selama maintenance.

Status site (`reg_tenant_site.status`) dibaca lewat `TenantRouting.sites(tenant)`. Status yang berlaku untuk sebuah
site adalah yang paling ketat dari status company dan status site itu.

## User database dan Vault

| Node | Runtime (pool, Flyway, pindah data) | Provisioner (CREATE DATABASE) |
| --- | --- | --- |
| node database utama | `<app.database.vault.role>` | `<app.database.vault.role>-provisioner` |
| node lain | `<app.database.vault.role>-<node>` | `<app.database.vault.role>-provisioner-<node>` |

Role runtime dan role provisioner dibuat satu per aplikasi per node. Database baru dibuat dengan pemilik user runtime node itu. Password static role dirotasi Vault,
dan pool memakai password baru tanpa restart (`spring-common-vault-db`).

Di profil `local` satu user `app.database.local` dipakai untuk semua node, sekaligus sebagai provisioner.

## Company dan site central (`OnivManaged`)

`OnivManaged` ada di artefak tanpa dependensi `com.onevour.core:spring-common-oniv-central` (ikut lewat library ini).
Aplikasi tanpa routing tenant (admin DRC, SDS dashboard) memakai artefak itu saja, supaya aturan dan pesannya sama.

Company dan site hanya dibuat, dihapus dan diganti namanya di admin Oniv Account; aplikasi menerimanya lewat
provisioning. Aturan yang sama di semua aplikasi:

- Layanan CRUD company / site aplikasi menolak tambah dan hapus, dan menolak nama (serta company induk site) yang
  berbeda: `OnivManaged.changed(requested, stored)` (null, beda huruf besar atau spasi tepi = tidak berubah) dengan
  pesan `OnivManaged.createMessage / deleteMessage / changedMessage` dan kode `OnivManaged.CODE` (`ONIV_MANAGED`),
  lewat exception 403 milik aplikasi. Pengaturan lain (alamat, akun, nomor seri) tetap di aplikasi.
- UPDATE_SITE: `TenantSeeder.updateSite` bawaan merapikan `site_name` dan `name` (nama perusahaan) lalu memanggil
  `renameSite(ds, tenant, siteId, siteName, companyName)`; aplikasi hanya menulis ke tabelnya, memotong ke panjang
  kolom dengan `OnivManaged.name(value, max)` dan tidak menulis bila sama. Aplikasi yang tidak menyimpan nama
  company / site tidak meng-override apa pun: jawaban 404 NOT_IMPLEMENTED, oniv-account melewatinya.

## Kode status error

`TenantDatabaseException` membawa status HTTP:

| Status | Arti |
| --- | --- |
| 400 | payload tidak lengkap atau tidak valid (`database.key`, `database.name`, host, port, `mode`) |
| 403 | kunci provisioning salah atau API provisioning mati |
| 404 | tenant atau database tidak terdaftar di registry; dengan `"error": "NOT_IMPLEMENTED"`: fitur tidak disediakan aplikasi (hook tidak di-override) |
| 409 | tenant belum punya database, pindah lain sedang berjalan, atau tenant sedang maintenance |
| 422 | engine database tidak cocok dengan aplikasi; dengan `"error": "MOVE_TLS_REQUIRED"` / `"MOVE_TLS_FAILED"`: pindah `tls_required` tidak bisa TLS terverifikasi ke asal / tujuan (2.6.1) |
| 423 | tenant tidak aktif (SUSPENDED) saat membuka database |
| 503 | tenant sedang maintenance (pindah database) |

Aplikasi sebaiknya memetakan 423 dan 503 ke respons 403 miliknya sendiri (`SUBSCRIPTION_SUSPENDED`, `TENANT_MOVING`),
supaya klien hanya melihat satu bentuk error.

## Checklist aplikasi baru

1. Tambah dependency dan hapus library database lama (routing sendiri, registry lokal, `spring.datasource.*`).
2. `application.yaml`: hanya `app.database.engine` dan `app.database.vault.role`; `app.database.local` hanya di profil
   `local`.
3. Registry: database utama aplikasi ditandai `is_main`, dan semua tenant lama sudah ada di `reg_tenant`.
4. Vault: role runtime `<role>[-<node>]`, role `<role>-provisioner[-<node>]`, dan `app.provisioning.key` di KV.
5. Implementasikan `TenantSchema`, `TenantSeeder`, dan `TenantDataMover` (cukup daftar tabel), lengkap dengan unit test.
6. Filter request: isi `TenantContext`, tolak `SUSPENDED`, `READ_ONLY` (tulis), dan sedang pindah (semua method).
7. Job dan listener: lewati tenant yang sedang pindah.
8. oniv-account: URL provisioning aplikasi = `<base>/api/internal/provisioning`.
9. Consul: hapus key database lama.

## Batasan yang diketahui

- Tenant yang sedang dibuat hanya disimpan di cache sampai oniv-account menulis registry. Bila aplikasi restart di
  antara keduanya, panggilan ulang bisa membuat data ganda atau dijawab 409.
- `require()` belum menyelesaikan oniv id milik site.
- Purge per site (site tambahan yang dicabut sementara company tetap jalan) belum ada; purge selalu seluruh tenant.
- Satu pindah DB pada satu waktu per instance; catatan pindah ada di `oniv_tenant_move` database utama.
- Selama batch PostgreSQL berjalan pada tabel ber-trigger, `ALTER TABLE ... DISABLE TRIGGER` mengunci tabel itu sebentar
  (satu batch) untuk tenant lain di database yang sama. User runtime harus pemilik tabel.


## Langganan per site (2.3.0)

Setiap site punya langganan sendiri di oniv. Modul / limit company (`PUT /tenants/{id}/modules`, `/limits`) =
gabungan semua site; modul / limit satu site lewat `PUT /tenants/{id}/sites/{siteId}/modules` dan `/limits` (hook
`TenantSeeder.siteModules` / `siteLimits`, default tidak melakukan apa-apa). oniv juga menulis `modules` / `limits`
ke atribut site registry (`RegistrySite.attributes`, registry V6); tenant site ("TENANT-SITE", termasuk site utama)
memakai atribut company yang ditimpa atribut site per kunci.

## Purge (2.4.0)

Hapus permanen tenant yang dicabut oniv (job `PURGE` setelah masa tunggu 90 hari, atau "hapus permanen sekarang"
staff). Dikerjakan `TenantPurgeService`, sama di semua aplikasi. Rancangan: [docs/purge-design.md](docs/purge-design.md).

`POST /api/internal/provisioning/tenants/{tenantKey}/purge` dengan body `{"oniv_tenant_id": "<ULID>", "reason": "..."}`.

Pengaman:

1. `{tenantKey}` = tenant key aplikasi (external_id oniv, mis. `S001`), **bukan ULID**: ULID site bisa dipakai tenant
   lain setelah layanan ditambah lagi. Path berbentuk ULID ditolak `400`.
2. `oniv_tenant_id` wajib sama dengan `oniv_tenant_id` tenant di registry, kalau tidak `409 TENANT_MISMATCH`.
3. Tenant wajib `SUSPENDED` dengan atribut registry `removal.purge_after` (ditulis oniv saat mencabut) yang sudah lewat;
   kalau tidak `409 TENANT_NOT_REMOVED`. Tenant yang ditangguhkan karena tagihan tidak pernah lolos.
4. Tenant yang sedang pindah DB `409`.

Cara hapus:

| Tier | Hasil |
| --- | --- |
| `SHARED` | baris tenant dihapus per tabel (`TenantDataMover.tables(.., PURGE)`, anak dulu); database tetap |
| `DEDICATED` / `ISOLATED` | baris dihapus, pool ditutup, lalu database dihapus (`DatabaseDialect.dropDatabase`, PostgreSQL `WITH (FORCE)`) dengan user provisioner node, hanya bila tidak ada tenant lain (selain site tenant itu) di database yang sama |

File di luar database (foto, lampiran, dokumen di object storage) dihapus **async** lewat antrean, lihat "Hapus file
tenant (2.4.1)". `TenantSeeder.beforePurge` (2.4.0) masih ada tetapi Runnable-nya berjalan di dalam request purge; jangan
dipakai untuk file. Setelah baris terhapus `TenantSeeder.purged(tenant)` dipanggil (cache, push). Aman
diulang: tenant yang sudah tidak terdaftar, atau database khususnya sudah tidak ada, dijawab `ALREADY_PURGED`. Aplikasi
yang `TenantDataMover`-nya tidak mendukung `PURGE` menjawab 404 NOT_IMPLEMENTED. Registry dilepas oniv setelah purge
sukses (`DELETE` tenant registry).

## Hapus file tenant (2.4.1)

Menghapus banyak objek storage lambat, jadi purge tidak menunggunya. Aplikasi hanya:

1. mengembalikan file tenant dari `TenantSeeder.purgeFiles(dataSource, tenant)`: `List<TenantFile>` (`store` = nama
   storage versi aplikasi, mis. `s3`; `key` = kunci objek, maks. 1024). Dipanggil di dalam TenantContext sebelum baris
   dihapus; hanya file tenant itu;
2. menyediakan satu bean `TenantFileStore` (`delete(TenantFile)`): objek yang sudah tidak ada = selesai, gagal lain =
   lempar exception.

Library:

| Langkah | Isi |
| --- | --- |
| sebelum hapus baris | file disimpan di tabel `oniv_tenant_file_purge` database utama sebagai `WAITING` (tidak digandakan bila purge diulang) |
| setelah baris terhapus | file tenant itu `PENDING`; jawaban purge membawa `files_queued` dan `files_pending` |
| worker (tiap 30 detik) | klaim 100 per batch dengan `SELECT .. FOR UPDATE SKIP LOCKED` (aman di banyak instance), `TenantFileStore.delete`, lalu `DONE` |
| gagal | diulang dengan jeda 30 dtk x 2^(n-1), maks. 1 jam; setelah 10 percobaan `FAILED` dengan `last_error` |
| instance mati | `RUNNING` lebih dari 10 menit dikembalikan ke `PENDING` |

Tenant punya file tetapi aplikasi tidak punya `TenantFileStore` = purge `501` sebelum ada yang terhapus. Purge yang gagal
di tengah meninggalkan `WAITING` yang tidak pernah dihapus worker; purge ulang (termasuk jawaban `ALREADY_PURGED`)
melepasnya. Worker mencatat jumlah per status di log bila berubah. DDL sama untuk PostgreSQL dan MariaDB 10.6+.


## Ekspor data pelanggan (2.7.0)

- Baris yang diekspor = baris purge (`TenantDataMover.tables(.., PURGE)`), dibaca per 10.000 baris urut primary key.
  Semua tabel dibaca dalam satu transaksi read-only (PostgreSQL REPEATABLE READ, MariaDB `START TRANSACTION WITH
  CONSISTENT SNAPSHOT`): konsisten antar tabel tanpa mengunci tulis, tetapi menahan vacuum / undo selama ekspor.
  `onevour.tenant.export.snapshot=false` atau engine menolak = per chunk; `manifest.json` `consistency` menyebut mode.
- Antrean: `POST` mencatat `QUEUED` di `oniv_tenant_export`; satu ekspor `RUNNING` per aplikasi (semua instance),
  sisanya menunggu. Antrean dipompa saat ada permintaan, saat ekspor selesai, dan setiap 30 detik; tidak hilang saat
  restart (pelari mati = heartbeat basi 10 menit, diambil lagi).
- Batas ukuran `onevour.tenant.export.max-bytes` (baku 2 GB, 0 = tanpa batas): perkiraan ukuran tenant
  (`TenantSizeService`) dicek sebelum mulai, dan ZIP berhenti bila melewatinya saat ditulis; keduanya `FAILED`
  `EXPORT_TOO_LARGE` tanpa file setengah jadi. Storage lokal dengan ruang kosong kurang dari perkiraan + 512 MB =
  `EXPORT_NO_SPACE`. ZIP ditulis stream langsung ke storage (tidak di memori).
- Aplikasi wajib menyebut rahasia: `exportExcluded()` mengembalikan `ExportExclusions.none().table("sesi").columns("users", "password", "mfa_secret")`.
- File lampiran ikut bila aplikasi punya `TenantFileStore.open` (daftar dari `purgeFiles`); yang tidak terbaca dicatat
  di `manifest.json` `files.missing`.
- Tempat file, berurutan: bean `TenantExportStorage` (bucket ekspor), `onevour.tenant.export.local-dir` (volume yang
  di-mount), bean `TenantArchiveStorage` (bucket arsip, key di bawah `exports/`), `onevour.tenant.archive.local-dir`.
  Tidak ada satu pun = 404 `NOT_IMPLEMENTED`; tidak pernah di folder sementara container. Matikan:
  `onevour.tenant.export.enabled=false`. Catatan di tabel `oniv_tenant_export` (database utama).
