# Rancangan: purge tenant di spring-common-oniv-tenant

Status: **disetujui Zul 2026-12-21**, dibuat di 2.4.0 (seluruh tenant; purge per site menyusul). Keputusan Zul 2026-12-21: purge dibuat di library, sama di semua
aplikasi oniv (ERP, HR, Salesman, CSA, DRC).

**Terkait:** `oniv-account-api/docs/provisioning-contract.md` (POST purge),
`engineering-standard/standards/oniv-tenant-database.md`, skill `oniv-business-domain` (INV pencabutan 90 hari).

## 1. Masalah sekarang

- `ProvisioningController.purge` selalu melempar `NotSupportedException("purge")`, yang dijawab 404. Akibatnya semua
  pencabutan berakhir dengan job PURGE FAILED, dan tidak ada data yang pernah dihapus. Contoh di dev: SANITAS HO
  ERP S001, job FAILED 2026-12-21.
- oniv memanggil `POST /tenants/{ULID oniv}/purge`. Setelah sebuah site memakai layanan yang sama lagi (mis. HO
  bergabung ke E002), **ULID yang sama sudah menunjuk tenant lain di aplikasi**. Purge yang diulang dengan ULID itu
  akan menghapus data tenant yang salah.

## 2. Aturan keras

1. **Purge dikunci dengan tenant aplikasi, bukan ULID.** `{id}` di path wajib berupa tenant key registry, yaitu
   `external_id` oniv (mis. `S001`, `E002-S001`). Bentuk ULID ditolak `400`. ULID oniv tetap dikirim di body sebagai
   pengaman ganda: bila ULID itu tidak sama dengan `oniv_tenant_id` milik tenant di registry, purge ditolak `409`.
2. **Hanya tenant yang sedang dicabut.** Purge ditolak `409 TENANT_NOT_REMOVED` kecuali registry menunjukkan tenant
   `SUSPENDED` dan atribut `removal.purge_after` ada dan sudah lewat (zona site). Atribut ini ditulis oniv saat
   mencabut layanan (lihat §6). Status SUSPENDED karena tunggakan tagihan tidak pernah lolos.
3. **Satu jalur di library.** Aplikasi tidak menulis endpoint atau `DROP` sendiri. Aplikasi hanya menyebut tabel
   (hook yang sudah ada) dan membersihkan hal di luar database (hook baru, opsional).
4. **Aman diulang.** Tenant key tidak dikenal registry dijawab `200` dengan `{"status":"ALREADY_PURGED"}`. Database
   yang sudah tidak ada atau baris yang tinggal 0 bukan error.
5. **Registry dilepas oleh oniv sesudah purge sukses**, bukan sebelumnya, karena aplikasi butuh registry untuk menemukan
   database tenant. Bagian ini sudah jalan: oniv dc48610 + registry V7 `DELETE`.

## 3. Endpoint library

| Method | Path | Body | Untuk |
|---|---|---|---|
| `POST` | `/api/internal/provisioning/tenants/{tenantKey}/purge` | `{"oniv_tenant_id", "reason"?}` | seluruh tenant aplikasi (company produk) |
| `POST` | `/api/internal/provisioning/tenants/{tenantKey}/sites/{siteId}/purge` | `{"oniv_tenant_id", "reason"?}` | satu site tambahan (ADD_SITE) di tenant yang masih dipakai site lain |

Jawaban `200` `PurgeResult`: `{tenant_key, status: PURGED | ALREADY_PURGED, mode: DROP_DATABASE | DELETE_ROWS, tables: {nama: jumlah_baris}, rows, duration_ms}`.

Kode error: `400` (bentuk key salah), `409 TENANT_NOT_REMOVED`, `409 TENANT_MISMATCH` (ULID tidak cocok), `409` bila tenant
sedang pindah DB, `501` bila aplikasi belum menyebut tabel purge (hook §5 belum dibuat), dan `503` bila node tidak bisa
dihubungi.

## 4. Cara hapus per jenis database (`Tier`)

| Tier | Purge seluruh tenant | Purge site |
|---|---|---|
| `SHARED` | `DELETE` baris tenant per tabel lewat `TenantRows.remove` (anak dulu, satu transaksi per tabel, per batch) | `DELETE` baris site saja |
| `DEDICATED` | `DELETE` baris dulu, lalu `DROP DATABASE` bila tabel tenant sudah kosong dan tidak ada tenant registry lain di database itu, memakai user `db-provisioner[-node]` | `DELETE` baris site saja, database tetap |
| `ISOLATED` | sama dengan DEDICATED. Node dan role Vault node dimatikan ops secara manual, bukan oleh library | sama |

Catatan:
- `DatabaseDialect.dropDatabase` sudah ada. PostgreSQL perlu memutus koneksi lain lebih dulu
  (`pg_terminate_backend`) dan memakai `DROP DATABASE IF EXISTS`.
- Role Vault berlaku per aplikasi per node, bukan per tenant, jadi tidak ada role yang perlu dihapus untuk DEDICATED.
- Setelah selesai: `routing.evict(tenantKey)` dan `TenantPools.closeUnused()`.
- **Bagaimana library tahu tabelnya: dari hook yang sudah ada.** Kelima aplikasi sudah mengimplementasikan
  `TenantDataMover.tables(connection, tenant, purpose)` untuk pindah DB, dengan urutan induk dulu dan syarat baris per
  tenant. Usul saya: tambah `MovePurpose.PURGE`. Aplikasi mengembalikan daftar REMOVE ditambah tabel yang hanya dihapus
  saat purge (data company, user, sesi, notifikasi), dan memakai `removeOnly()` untuk yang tidak pernah disalin.
  - Alternatif "scan kolom `company_id` / `tenant_id`" **tidak disarankan**. Nama kolom berbeda antar aplikasi, ada
    tabel katalog bersama, dan salah tebak berarti menghapus data tenant lain.
  - Aplikasi yang belum menangani `PURGE` menjawab `501`. Tidak ada fallback diam-diam ke daftar REMOVE, karena REMOVE
    sengaja tidak memuat data company.

## 5. Hook aplikasi

```java
// TenantDataMover (sudah ada): tambah case PURGE
List<TenantTable> tables(Connection c, RoutedTenant tenant, MovePurpose purpose); // PURGE = semua baris tenant / site

// TenantSeeder (baru, default no-op): bersihkan hal di luar database setelah baris terhapus
default void purged(RoutedTenant tenant, String siteId) {}   // file lampiran (MinIO/S3), cache, push device, job terjadwal
```

## 6. Perubahan di oniv-account

1. Purge dipanggil dengan `external_id` yang tersimpan di `acc_tenant_product`, bukan ULID. Body berisi
   `oniv_tenant_id`. Untuk scope SITE yang tidak siteKeyed, oniv memakai `.../tenants/{externalId}/sites/{externalSiteId}/purge`.
2. Saat layanan dicabut, oniv menulis atribut registry `removal: {removed_at, purge_after}`. Atribut dihapus saat
   pencabutan dibatalkan. "Hapus permanen sekarang" menulis ulang `purge_after` ke hari ini **sebelum** job PURGE dibuat.
3. `external_id` lama disimpan di kolom `purged_external_id` sebelum baris produk dipakai lagi (`reopen()`). Ini menjaga
   jejak audit dan memungkinkan purge diulang sesudahnya.
4. Hasil `PurgeResult` disimpan di output job dan audit `PRODUCT_PURGED` (jumlah tabel dan baris).
5. Job PURGE yang FAILED karena 404 (mis. SANITAS) cukup diulang dari konsol staff setelah aplikasi memakai versi baru.

## 7. Daftar kerja per aplikasi

Semua aplikasi wajib naik ke versi library yang sama (aturan tenant-database §4) dan menambah:

| Aplikasi | Pemilik | Pekerjaan |
|---|---|---|
| ERP `sds-desktop-api` (`ErpTenantDataMover`, `ErpTenantSeeder`) | **thread ERP** | Case `PURGE`: semua tabel transaksi, master, akun, dan COA tenant, ditambah tabel company dan site. Untuk purge site: baris dengan site_id itu saja. Jawab: apakah ada tabel yang dipakai bersama antar company di database bersama (katalog)? Hook `purged`: file lampiran, bila ada. Test IT: purge S001 tidak menyentuh baris E002 di database bersama yang sama. |
| HR `sds-absence-api` (`HrTenantDataMover`) | dari sini | Case `PURGE` (karyawan, absensi, payroll, lampiran foto), hook `purged` untuk file foto/dokumen, test IT |
| Salesman `sds-mobile-api` (`SalesmanTenantDataMover`) | dari sini | Case `PURGE` dan test IT |
| CSA `csa-express-api` (`CsaTenantDataMover`) | dari sini | Case `PURGE` dan test IT |
| DRC `digital-record-card-api` (`DrcTenantDataMover`) | dari sini | Case `PURGE` dan test IT |

Test wajib di setiap aplikasi, di database bersama dengan dua tenant: purge tenant A menghapus semua baris A, baris B
utuh, purge diulang tetap `200`, dan tenant aktif ditolak `409`.

## 8. Rilis

1. Library **2.4.0**: endpoint, `MovePurpose.PURGE`, `PurgeResult`, hook `purged`, dan test library (H2 / Testcontainers
   PostgreSQL + MariaDB). Merge ke main spring-commons dan tag (perlu izin Zul).
2. oniv-account: pemanggilan purge memakai external_id, atribut `removal`, dan `purged_external_id`. Bisa dikerjakan
   bersamaan dengan langkah 1. Sampai aplikasi naik versi, jawaban 404 tetap membuat job FAILED (perilaku sekarang).
3. Kelima aplikasi naik ke 2.4.0 bersamaan, lalu satu deploy dev.
4. Uji di dev: purge tenant uji, lalu SANITAS HO ERP S001 (ulangi job FAILED, lalu Tambah ERP ke HO).
5. Prod hanya setelah Zul setuju.

## 9. Pertanyaan untuk Zul (dengan usulan)

1. **Arsip sebelum hapus?** Usul: ya untuk prod. Dump terenkripsi per tenant disimpan 30 hari sebelum DROP/DELETE. Dev
   tanpa arsip.
2. **Purge per site** (site tambahan yang dicabut sementara company tetap jalan): diizinkan? Usul: ya, endpoint
   `sites/{siteId}/purge`. Saat ini oniv belum mencabut layanan per site, jadi bisa menyusul.
3. **Database DEDICATED di-DROP atau cukup dikosongkan?** Usul: DROP, setelah tabel tenant terbukti kosong, supaya
   ruang disk kembali.
4. **Siapa yang boleh "Hapus permanen sekarang" di prod?** Usul: tetap PLATFORM_ADMIN dengan mengetik nama site, dan
   tambah persetujuan orang kedua untuk prod.
