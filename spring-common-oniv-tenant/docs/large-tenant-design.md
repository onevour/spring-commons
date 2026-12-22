# Rancangan: tenant besar (purge, arsip, pindah DB)

Status: **rancangan**, belum dikerjakan. Pemilik: library `spring-common-oniv-tenant`; dipakai ERP, HR, Salesman, CSA,
DRC dan oniv-account. Terkait: [purge-design.md](purge-design.md), README "Purge (2.4.0)" dan "Hapus file tenant
(2.4.1)", standar `engineering-standard/standards/oniv-tenant-database.md` (satu kode di library, versi sama),
`performance.md` §1.7 (proses berat lewat job, bukan request yang menunggu).

Pemicu: pertanyaan Zul "bagaimana purge untuk tenant 60 GB di prod". Ukuran acuan dokumen ini: satu tenant 60 GB,
puluhan juta baris di tabel terbesar, di database bersama dengan tenant lain yang tetap aktif.

## 1. Keadaan sekarang (dicek di kode 2.4.1)

| Temuan | Benar? | Bukti |
| --- | --- | --- |
| Purge SHARED: satu `DELETE` per tabel, satu commit per tabel, tanpa batch, tanpa `statement_timeout` / `lock_timeout` | **benar** | `TenantRows.delete(Connection, TenantTable)`: `DELETE FROM t WHERE ...` lalu `commit()` |
| Purge berjalan sinkron di dalam panggilan HTTP oniv | **benar** | `ProvisioningController` → `TenantPurgeService.purge` langsung |
| Timeout baca oniv untuk purge | **120 detik**, bukan 30 | semua `*ProvisioningRestRepository.purge` memakai `CREATE_READ_TIMEOUT_MS = 120_000` |
| Timeout → oniv mengulang padahal aplikasi masih menghapus | **benar** | job PURGE gagal → backoff 1, 2, 4, 8 menit, maks. 5 percobaan; library tidak punya kunci "purge sedang jalan", jadi dua `DELETE` besar bisa berjalan bersamaan di tabel yang sama |
| Purge DEDICATED = DROP, aman | **sebagian**: library **menghapus baris dulu** baru DROP | `TenantPurgeService.purge`: `rows.purge(...)` lalu `creator.drop(...)`; untuk 60 GB baris dihapus percuma berjam-jam sebelum DROP |
| MOVE_DB sudah async dan dipoll oniv | **benar** | `TenantMoveService` + executor; oniv `ProvisioningRunner.moveDb` membaca status, `StepWaitingException` |
| MOVE_DB membaca dalam satu transaksi snapshot | **benar** | `TenantRows.copy`: `REPEATABLE_READ`, satu transaksi baca untuk semua tabel, fetch 500, tulis commit per 500 |
| Gagal di tengah = salinan dihapus, mulai dari nol | **benar** | `cleanup(to, started, key)`; restart saat `COPYING` = `abandon` |
| Tenant MAINTENANCE selama salin | **koreksi: READ_ONLY**, bukan MAINTENANCE | `MoveStage.READ_ONLY` / registry `MOVING`: baca boleh, tulis ditolak selama seluruh salin. Untuk 60 GB tetap berjam-jam tanpa bisa transaksi |
| Bersihkan asal setelah pindah | **masalah sama dengan purge** | tahap `CLEANING` memakai `TenantRows.remove` = `DELETE` per tabel tanpa batch (async, tetapi tetap satu transaksi besar per tabel) |
| Arsip sebelum hapus (disetujui Zul: arsip 30 hari, prod saja) | **belum ada** | tidak ada ekspor; `purge_after = hari ini + retention-days (90)`, `ProductPurgeScheduler` 02.30 WIB |

Dampak di prod untuk tenant 60 GB di database bersama: panggilan oniv putus di 120 detik, `DELETE` tetap jalan; oniv
mengulang dan menambah `DELETE` kedua; satu transaksi menghapus puluhan juta baris = lonjakan WAL / binlog, replika
tertinggal, disk WAL bisa penuh, kunci baris lama, tenant lain di database itu melambat. Snapshot salin MOVE_DB yang
berjam-jam menahan vacuum PostgreSQL (xmin) / undo MariaDB untuk seluruh node.

## 2. Purge SHARED sebagai job di aplikasi

### 2.1 Kontrak HTTP (dipoll seperti MOVE_DB)

| Panggilan | Jawaban |
| --- | --- |
| `POST /tenants/{key}/purge` pertama | `202 ACCEPTED` `{status: PURGING, stage: ...}`; job dibuat dan dijalankan di thread library |
| `POST` lagi selama berjalan | `202` dengan progres yang sama; **tidak** membuat job kedua (no-op) |
| `GET /tenants/{key}/purge` | `200` `{status: PURGING / PURGED / FAILED, stage, tables: {nama: {deleted, done}}, rows, files_queued, files_pending, error, started_at, updated_at}` |
| `POST` setelah `FAILED` | lanjut dari tabel yang belum selesai (resume), `202` |
| `POST` / `GET` setelah selesai | `200 PURGED` (atau `ALREADY_PURGED` bila tenant sudah tidak terdaftar) |

Pengaman 2.4.0 tetap: key aplikasi bukan ULID, `oniv_tenant_id` cocok, tenant `SUSPENDED` dengan
`removal.purge_after` lewat. Dicek saat `POST` pertama dan lagi saat job mulai.

Polling dipilih daripada callback: sama dengan MOVE_DB, oniv tidak perlu endpoint masuk baru dan kunci baru, dan aman
bila oniv restart.

### 2.2 Job di library

Tabel `oniv_tenant_purge` di database utama aplikasi (dibuat library, DDL sama PG / MariaDB, seperti
`oniv_tenant_move`): `tenant_key` PK, `oniv_tenant_id`, `stage` (`QUEUED` → `ARCHIVING` → `DELETING` → `DROPPING` →
`DONE` / `FAILED`), `table_name` sekarang, `rows_deleted`, `error`, `started_at`, `updated_at`; plus
`oniv_tenant_purge_table` (`tenant_key`, `table_name`, `rows_deleted`, `done`) untuk progres per tabel.

Langkah:

1. Kumpulkan file (2.4.1, `purgeFiles` → antrean `WAITING`), lalu arsip (§5, prod).
2. DEDICATED / ISOLATED milik sendiri: **langsung tutup pool lalu DROP**, tanpa hapus baris (perbaikan temuan §1).
3. SHARED: per tabel, anak dulu, hapus **per batch** dengan transaksi pendek:
   - PostgreSQL: `DELETE FROM t WHERE ctid = ANY (ARRAY(SELECT ctid FROM t WHERE <filter tenant> LIMIT :n))`
     (tidak butuh PK, tidak ada `DELETE .. LIMIT` di PG);
   - MariaDB: `DELETE FROM t WHERE <filter tenant> LIMIT :n`.
   - Tiap batch: `SET LOCAL statement_timeout` / `lock_timeout` (PG) atau `SET STATEMENT max_statement_time=..`
     (MariaDB), lalu commit dan catat progres.
4. Jeda antar batch (throttle):
   - dasar: batch 5.000 baris, jeda 100 ms;
   - adaptif: batch lebih dari 2 detik = ukuran batch dibagi dua (min. 500), cepat = naik lagi (maks. 5.000);
   - opsional (bila role punya hak baca): PG `pg_stat_replication.replay_lag`, MariaDB `Seconds_Behind_Master` di atas
     ambang (mis. 30 detik) = tunggu sampai turun. Nilai baku di library, override per lingkungan di Consul
     `config/application,<profile>` (aturan 3.5 standar).
5. Restart aplikasi: job `QUEUED` / `DELETING` dilanjutkan dari tabel yang belum `done` (baris yang sudah terhapus
   tidak terhitung lagi; aman karena `DELETE` idempoten dan tenant `SUSPENDED` tidak menulis).
6. Selesai: lepas antrean file (`release`), `seeder.purged`, `DONE`.
7. Satu pelari per tenant di banyak instance: klaim baris `oniv_tenant_purge` dengan `SELECT .. FOR UPDATE SKIP LOCKED`
   (pola sama dengan antrean file) dan `updated_at` sebagai heartbeat; macet lebih dari 10 menit = diambil instance
   lain.

Syarat indeks: tiap tabel di daftar PURGE wajib punya indeks yang diawali kolom filter tenant (mis. `company_id`),
supaya `LIMIT n` tidak memindai seluruh tabel per batch. Library menyediakan cek (`TenantTables.missingTenantIndex`)
yang dipakai test tiap aplikasi.

Setelah purge besar di database bersama: ruang dipakai lagi oleh tenant lain lewat autovacuum (PG) / purge InnoDB;
tidak memakai `VACUUM FULL` / `OPTIMIZE TABLE` (mengunci tabel). Ini alasan utama tenant besar sebaiknya DEDICATED
(§3): DROP langsung mengembalikan disk.

`TenantMoveService` tahap `CLEANING` memakai penghapus batch yang sama.

### 2.3 Perubahan di oniv-account

- Langkah `PURGE` di `ProvisioningRunner` dibuat seperti `moveDb`: baca status dulu (`GET`), `PURGING` =
  `StepWaitingException` (job tetap `RUNNING`, bukan gagal), `PURGED` / `ALREADY_PURGED` = selesai dan hasilnya
  (tabel, baris, file) disimpan di output job dan audit `PRODUCT_PURGED`, `FAILED` setelah dimulai percobaan ini =
  gagal dengan pesan produk.
- Aplikasi lama (2.4.x) menjawab `200` sinkron: tetap diterima sebagai selesai (kompatibel selama rollout).
- Timeout baca purge kembali ke 30 detik (jawaban `202` cepat).
- Konsol staff: progres purge (tabel sekarang, baris terhapus, file tertunda) di tab Penangguhan.

## 3. Tenant besar ke DEDICATED

Ukuran per tenant, diukur library lewat endpoint baru `GET /tenants/{key}/size` (dipanggil oniv mingguan di luar jam
kerja, hasil disimpan di placement oniv dan tampil di konsol staff):

| Tier / engine | Cara ukur |
| --- | --- |
| DEDICATED / ISOLATED, PG | `pg_database_size(db)` |
| DEDICATED / ISOLATED, MariaDB | `SUM(data_length + index_length)` dari `information_schema.TABLES` per schema |
| SHARED, PG | per tabel daftar COPY: `COUNT(*)` baris tenant (index-only scan pada indeks tenant) x (`pg_total_relation_size(t)` / `reltuples`) |
| SHARED, MariaDB | `COUNT(*)` baris tenant x (`data_length + index_length`) / `TABLE_ROWS` |

Ambang (usulan): **peringatan 10 GB**, **wajib DEDICATED 20 GB** atau tabel terbesar lebih dari 20 juta baris. oniv
**memperingatkan dan meminta staff menjadwalkan pindah**, tidak memindah otomatis (pindah = jendela hanya-baca, lihat
§4). Paket baru yang diperkirakan besar (Enterprise) dibuat langsung DEDICATED.

Alasan: di DEDICATED purge = DROP (detik, disk kembali), pindah node = salin database utuh (§4.3), dan beban tenant
besar tidak mengganggu tenant lain.

## 4. MOVE_DB untuk tenant besar (pindah online, 2.6.0)

Keputusan owner (2026-12-22): **trigger log perubahan untuk PostgreSQL dan MariaDB**, satu cara untuk ERP, HR,
Salesman, CSA, DRC. Tanpa logical replication (tanpa `wal_level = logical`, restart node, slot, publication,
`REPLICA IDENTITY`), tanpa Debezium. Pindah biasa (registry `MOVING` dulu, salin satu snapshot) tetap ada dan tidak
berubah bila body tanpa `online`.

### 4.1 Protokol (oniv-account <-> library)

| Langkah | oniv-account | Library |
| --- | --- | --- |
| 1 | `POST /tenants/{id}/move` body `{"database": {...}, "online": true}`; registry **belum** `MOVING` | 202; tahap `SYNCING`, tenant tetap ACTIVE (baca + tulis). Tanpa penangkap perubahan = 404 `NOT_IMPLEMENTED` (oniv memakai pindah biasa) |
| 2 | poll `GET /tenants/{id}` | `move_status` `SYNCING`, lalu `READY` bila salin selesai dan sisa perubahan < `ready-pending`; `move_progress`: `stage`, `rows_copied`, `tables_done` / `tables_total`, `synced`, `pending_changes`, `round`, `started_at` |
| 3 | setelah `READY`: registry `MOVING` (maintenance), lalu `POST /tenants/{id}/move/cutover` (auth sama) | 202; tahap `CUTOVER`; `move_status` `MOVING`. 409 bila belum READY, registry belum MOVING, bukan pindah online, atau sudah FAILED. Diulang setelah cutover berjalan = 202 tanpa perubahan |
| 4 | poll sampai `DONE` / `FAILED` | `DONE` dengan database tujuan (tahap `SWITCHING`) = oniv mengganti placement di registry; lalu `CLEANING` (hapus baris asal per batch §2.2) dan `DONE` |
| gagal | `FAILED` = oniv menutup move registry sebagai FAILED; tenant tetap di asal | penangkap dilepas, salinan tujuan dihapus |

### 4.2 Salin keyset yang bisa dilanjutkan (`TenantRows.copyOnline`)

- Per tabel, urut induk dulu: `WHERE <syarat tenant> AND pk > :last ORDER BY pk LIMIT 10000`; satu transaksi pendek
  per chunk di asal dan tujuan; tulis upsert (`ON CONFLICT (pk) DO UPDATE` / `ON DUPLICATE KEY UPDATE`, di dialect),
  jadi chunk yang ditulis ulang tidak ganda. Setelah commit tujuan, `last_pk` (JSON array teks) disimpan di
  `oniv_tenant_move_table` (database utama: `tenant_key, table_name, ordinal_no, copy_mode, last_pk, rows_copied, done`).
- PK gabungan: PostgreSQL row value `(a, b) > (?, ?)`; MariaDB `a > ? OR (a = ? AND b > ?)` (range scan PK dijamin,
  row value tidak).
- Restart = lanjut dari `last_pk`; tabel `done` dilewati. Mati di antara commit tujuan dan simpan `last_pk` = satu chunk
  ditulis ulang (upsert).
- Cursor sungguhan (`TenantCursor`), tidak ada tabel yang dimuat ke memori (§6).
- Tabel tanpa PK, tabel `newIds`, dan tabel yang syarat tenantnya bukan kolom langsung: mode `FULL`, disalin utuh saat
  cutover; WARN dengan jumlah baris. Lebih dari `full-copy-max-rows` saat cutover = dibatalkan.
- `onlyIfTargetEmpty` tetap: tujuan sudah berisi = `SKIPPED`. Tujuan berisi baris tenant untuk tabel lain = gagal
  sebelum menulis. Hook `prepare` / `beforeCopy` dan `beforeMove` / `afterMove` / trigger PG dimatikan per chunk tetap
  berlaku.

### 4.3 Penangkap perubahan: trigger (`TriggerChangeCapture`)

- Tabel log `oniv_tenant_move_change` di **database asal** (`id` bigserial / auto_increment, `tenant_key`,
  `table_name`, `pk` JSON, `op`, `created`).
- Trigger AFTER INSERT / UPDATE / DELETE per baris di setiap tabel tenant yang dikejar, dipasang **sebelum** salin
  keyset. Baris tenant lain tidak menulis apa pun: PostgreSQL lewat `WHEN (NEW.kolom IN (..) OR OLD.kolom IN (..))`
  (fungsi tidak dipanggil), MariaDB lewat `IF .. THEN INSERT .. VALUES` (bukan `INSERT .. SELECT`, yang memegang kunci
  AUTO-INC tabel log untuk setiap baris semua tenant). UPDATE dicek NEW dan OLD (baris pindah tenant / ganti PK).
- Dipasang dan dilepas per tabel dalam transaksi pendek dengan batas tunggu kunci 2 detik (PG `SET LOCAL
  lock_timeout`, MariaDB `lock_wait_timeout`), 5 percobaan dengan jeda 1, 2, 4, 8 detik, lalu gagal bersih (2.6.2,
  `LockRetry`). DDL yang antre di belakang transaksi panjang menahan semua penulis tabel itu (PG: `CREATE TRIGGER`
  butuh SHARE ROW EXCLUSIVE; MariaDB: metadata lock eksklusif), jadi penulis tertahan paling lama 2 detik per
  percobaan. Sama untuk tabel log (`CREATE` / hapus) dan untuk `ALTER TABLE .. DISABLE TRIGGER` saat salin ke tujuan
  yang punya trigger aplikasi; baris dibaca dari asal dulu, lalu ditulis per 500 baris dalam transaksi tujuan pendek,
  sehingga kunci ALTER tidak ditahan selama membaca asal. Diuji `MoveLockWaitIT` (sebelum: penulis tertahan 5 detik
  saat pasang, 7,8 detik saat salin; sesudah: 2 detik).
- Kejar: log dibaca per 5.000 urut id, dedup (tabel, pk), baris dibaca ulang dari asal per 500 PK lalu upsert ke
  tujuan, atau dihapus dari tujuan bila tidak ada lagi di asal (`TenantRows.recopy`: upsert induk dulu, hapus anak
  dulu); id yang diproses dihapus satu per satu (READ COMMITTED, tanpa gap lock).
- `stop`: trigger tenant dan lognya dibuang; tabel log dan fungsi ikut dibuang bila tidak ada pindah lain di database
  itu. Aman diulang.
- MariaDB dengan binlog aktif: `CREATE TRIGGER` butuh `SUPER` atau `log_bin_trust_function_creators = 1` untuk user
  runtime (cek per node sebelum prod).

### 4.4 Pengaman

| # | Pengaman | Nilai baku (`onevour.tenant.move.*`) |
| --- | --- | --- |
| 1 | lanjut dari `last_pk` setelah restart / gagal | - |
| 2 | batas kejar sampai READY sejak salin selesai (waktu atau putaran); lewat dan sisa >= ambang = FAILED "perubahan tidak terkejar", trigger dilepas, salinan dihapus | `catch-up-limit` 2 jam, `max-rounds` 0 (tanpa batas), `ready-pending` 1.000 |
| 3 | batas maintenance cutover dihitung dari POST cutover; lewat = FAILED, tenant tetap di asal | `cutover-limit` 10 menit |
| 4 | startup: SYNCING dilanjutkan (trigger yang hilang dipasang lagi, tabelnya disalin ulang dari awal), CUTOVER diulang; pindah online FAILED 7 hari terakhir: sisa trigger / log dibersihkan lagi | - |
| 5 | tabel baru di daftar `TenantDataMover` di tengah pindah: dicek tiap `recheck`, dipasang trigger lalu disalin keyset; saat cutover tabel tanpa penangkap disalin utuh (terlalu besar = batal) | `recheck` 1 menit |
| 6 | `TenantMoveService.isSyncing(tenantKey)`: aplikasi **tidak boleh deploy migrasi skema** selama tenant pindah online; tabel yang dibuat ulang tertangkap cek trigger (#4/#5) | - |
| 7 | WARN bila log perubahan > batas (tiap 10 menit); `pending_changes` di status | `pending-warn` 100.000 |
| 8 | status: tahap, tabel selesai / total, baris disalin, sisa perubahan, putaran, waktu mulai | - |
| - | tunggu POST cutover setelah READY | `cutover-wait` 24 jam |
| - | satu pemilik per pindah di banyak instance: klaim atomik `owner` / `heartbeat` di `oniv_tenant_move` (UPDATE bersyarat seperti `PurgeStore`), heartbeat selama salin / SYNCING / CUTOVER / SWITCHING; pemilik basi = diambil alih instance lain (saat start atau cek berkala); yang kehilangan klaim berhenti tanpa mengubah tahap. GET status dan POST cutover di instance mana saja | `owner-stale` 2 menit, `owner-heartbeat` 30 detik |

### 4.4a Cek awal salin utuh (`ONLINE_MOVE_NOT_SUITABLE`)

Tabel yang tidak bisa disalin bertahap (tanpa primary key, `newIds`, syarat tenant bukan kolom langsung; ERP punya 63
tabel tanpa PK) disalin utuh saat cutover, saat tenant sudah maintenance. Supaya tidak ketahuan terlambat:

- **Saat POST move online, sebelum trigger / salinan apa pun:** daftar tabel salin utuh disusun, baris tenant dihitung
  (`COUNT` dengan syarat tenant, hanya baca), perkiraan cutover = total baris / `full-copy-rows-per-second`. Ada tabel
  di atas `full-copy-max-rows`, atau perkiraan di atas `cutover-target` = **409 `ONLINE_MOVE_NOT_SUITABLE`**, tanpa
  catatan pindah, trigger, maupun salinan tujuan. Body:
  `{code, error, message, full_copy_tables: [{table, reason, rows, over_limit}], full_copy_rows, cutover_estimate_seconds,
  full_copy_max_rows, cutover_target_seconds}`; `reason` = `NO_PRIMARY_KEY` | `NEW_IDS` | `NOT_CAPTURED`. oniv-account
  menawarkan pindah biasa (maintenance) atau aplikasi menambah primary key.
- **Lagi saat READY** (dan tiap `recheck` selama READY, tabel bisa tumbuh): tabel FULL di rencana dihitung ulang;
  lewat batas = FAILED dengan pesan yang sama sebelum oniv memanggil cutover; trigger dilepas, salinan dihapus.
- `move_progress`: `full_copy_tables`, `full_copy_rows`, `cutover_estimate_seconds`.

| Properti `onevour.tenant.move.*` | Baku | Asal |
| --- | --- | --- |
| `full-copy-max-rows` | 100.000 baris per tabel | sudah ada (2.6.0) |
| `full-copy-rows-per-second` | 10.000 | sepertiga dari yang terukur LargeTenantIT (100.000 baris tanpa PK saat cutover: PG ~3 dtk = ~33.000/dtk, MariaDB ~2 dtk = ~50.000/dtk, docker lokal) |
| `cutover-target` | 5 menit | target lama salin utuh; batas keras `cutover-limit` 10 menit tetap. Tunggu `SETTLE` 90 detik di awal cutover di luar perkiraan ini |

### 4.5 Cutover (`CUTOVER`)

1. tunggu `SETTLE` (semua instance melihat maintenance);
2. tabel baru sejak putaran terakhir disalin (FULL);
3. kuras log sampai 0 (dalam sisa batas cutover);
4. tabel FULL: baris tenant di tujuan dihapus lalu disalin utuh (aman diulang);
5. jumlah baris setiap tabel keyset asal vs tujuan dicocokkan; sequence tujuan dinaikkan;
6. trigger dan log dilepas; `SWITCHING`, lalu alur finish / `CLEANING` yang sudah ada.

### 4.6 Hasil uji (2.6.0, docker lokal, heap 256 MB)

`LargeTenantIT`: tenant A 5 juta baris (4,9 juta keyset + 100.000 tanpa primary key), tenant B dan C terus membaca dan
menulis selama pindah online.

| Engine | Salin keyset | Total sampai cutover | p95 B sebelum / selama | p95 C sebelum / selama |
| --- | --- | --- | --- | --- |
| PostgreSQL 16 | 129 dtk | 132 dtk | 1 / 2 ms | 1 / 2 ms |
| MariaDB | 89 dtk | 91 dtk | 4 / 4 ms | 3 / 4 ms |

`OnlineMoveIT` (PostgreSQL + MariaDB, 12 skenario): penulis A dan B bersamaan lalu tujuan = asal; mati di tengah
salin lalu lanjut tanpa salin ganda; penulis yang tidak pernah berhenti = FAILED dan trigger lepas; batas cutover;
tabel baru di tengah pindah; koneksi tujuan putus (pool ditutup, bukan toxiproxy).

### 4.6 Batasan yang diketahui

- Satu executor pindah per instance: pindah online yang menunggu cutover (sampai 24 jam) menahan pindah lain di instance
  itu.
- Sisa trigger tanpa catatan pindah sama sekali (database utama dipulihkan, catatan hilang) tidak ditemukan otomatis;
  nama trigger berawalan `oniv_mv_`.
- MariaDB: `CREATE` / `DROP TRIGGER` butuh metadata lock eksklusif sesaat per tabel. Transaksi aplikasi yang sedang
  memegang beberapa tabel tenant bisa menjadi korban deadlock metadata lock (`SQLTransactionRollbackException`, MariaDB
  selalu mengorbankan DML, bukan DDL). Hanya terjadi di dua saat: pasang (awal pindah) dan lepas (cutover / gagal);
  di IT penulis banjir 200 baris per transaksi: 3 dari 25 transaksi. Transaksi aplikasi harus bisa diulang (retry
  deadlock), seperti untuk deadlock InnoDB biasa. PostgreSQL tidak terkena (antrean kunci, `lock_timeout` 2 detik).
- Tabel induk yang ditulis setelah tabelnya lewat salin keyset: baris anak yang induknya belum ada di tujuan dilewati
  (WARN, savepoint per baris di chunk itu) lalu disusulkan lewat log perubahan.
- Syarat tenant yang dipakai trigger: kolom pertama syarat (`kolom = ?`, `kolom IN (?)`, `kolom = ANY(?)`), tanpa `OR`.
  Sisa syarat `AND ..` diabaikan trigger (mencatat lebih banyak), recopy memakai syarat lengkap.

## 5. Arsip sebelum hapus (prod, prasyarat keras)

Keputusan Zul: arsip 30 hari sebelum data dihapus, hanya prod. **Belum ada.** Purge prod **tidak boleh** berjalan sebelum
arsip selesai:

- library: properti `onevour.tenant.purge.archive.required` (baku `true` di profil prod lewat Consul
  `config/application,prod`); tanpa arsip yang dikonfigurasi, `POST purge` = `409 ARCHIVE_REQUIRED`;
- oniv: profil prod menolak start bila `app.provisioning.purge.enabled=true` tetapi `archive.enabled=false`.

Rancangan:

| Bagian | Isi |
| --- | --- |
| Kapan | tahap `ARCHIVING` job purge (§2.2), sebelum baris pertama dihapus; gagal = purge berhenti, tidak ada yang terhapus |
| Isi | per tabel daftar PURGE: JSON Lines terkompresi gzip (`<tabel>.jsonl.gz`), dibaca keyset per chunk (tidak satu snapshot besar; tenant `SUSPENDED` tidak menulis) + `manifest.json`: aplikasi, tenant key, `oniv_tenant_id`, versi Flyway, jumlah baris dan SHA-256 per file, daftar file storage. DEDICATED boleh memakai format yang sama (satu jalur, bisa dipulihkan ke tier mana pun) |
| File storage | antrean file 2.4.1 ditambah tahap salin: objek disalin (server-side copy) ke bucket arsip, baru objek asal dihapus |
| Penyimpanan | bucket arsip terpisah (Contabo S3), prefix `<app>/<tenant_key>/<tanggal>/`; akses hanya role arsip library; tidak bisa dibaca aplikasi biasa |
| Enkripsi | client-side AES-256-GCM per arsip; data key dibungkus Vault transit `oniv-archive` (key disimpan terbungkus di manifest); tanpa Vault tidak bisa dibuka |
| Verifikasi | setelah unggah: jumlah baris dan hash dicocokkan dengan sumber; baru lanjut ke `DELETING` |
| Kedaluwarsa | 30 hari: oniv mencatat arsip (`acc_tenant_archive`: produk, tenant, lokasi, `expires_at`) dan job harian menghapus arsip lewat tanggal; lifecycle bucket 35 hari sebagai pengaman kedua |
| Pulihkan | prosedur staff (PLATFORM_ADMIN + approver kedua, sama dengan purge prod): buat tenant baru di database (DEDICATED disarankan), migrasi ke versi Flyway manifest, loader library mengimpor JSON Lines per tabel (urutan induk dulu), salin balik file storage, oniv membuat ulang produk dan registry. Diuji di dev tiap rilis library |

Retensi oniv tetap 90 hari tunggu + 30 hari arsip setelah purge.

## 6. Aman dari OOM (aturan wajib, dites 2.5.0)

Tenant besar tidak boleh dimuat ke memori aplikasi. Aturan ini berlaku untuk library dan semua aplikasi:

1. **File purge di-stream.** Aplikasi meng-override `purgeFiles(DataSource, RoutedTenant, Consumer<TenantFile>)` dan
   mengirim satu file per baris ke sink; library menyimpan ke antrean per 1.000 (`FileSink`). Versi yang
   mengembalikan `List` deprecated dan hanya tersisa untuk aplikasi lama. Tidak ada `List` / `Set` berisi semua file;
   aturan "nama dipakai tenant lain" ditulis di SQL (`NOT EXISTS`), bukan di memori.
2. **Setiap baca besar memakai cursor sungguhan** (`TenantCursor.forEach`): PostgreSQL autocommit off + fetchSize
   1.000, MariaDB fetchSize streaming. Hasil langsung ditulis ke tujuan (gzip terenkripsi untuk arsip, `INSERT` batch
   untuk salin), tidak dikumpulkan dulu. Arsip membaca per 10.000 baris berurutan PK (keyset), atau satu cursor bila
   tabel tanpa PK.
3. **Hapus per batch** (500–5.000 baris, commit per batch), jadi undo log / WAL per transaksi kecil.
4. **Dites di heap kecil.** `largeTenantTest` menjalankan 5 juta baris tenant A + tenant B aktif dengan `-Xmx256m`
   (arsip, salin, purge). Hasil 2026-12-21:

| | PostgreSQL 16 | MariaDB 10.6 |
|---|---|---|
| arsip 5 juta baris | 21 dtk | 52 dtk |
| salin 5 juta baris | 68 dtk | 52 dtk |
| purge (1.003 batch) | 113 dtk, batch terlama 1,5 dtk | 166 dtk, batch terlama 0,5 dtk |
| p95 query tenant B sebelum / selama purge | 1 / 1 ms | 5 / 8 ms |

## 7. Rollout

| Versi library | Isi |
| --- | --- |
| **2.5.0** | purge async (`202` + `GET` status, job resume, satu pelari), hapus batch + throttle (dipakai juga `CLEANING`), DEDICATED langsung DROP, `GET /size`, cek indeks tenant, arsip + pengaman prod |
| **2.6.0** | MOVE_DB bertahap bisa dilanjutkan (keyset + progres), PG logical replication untuk asal SHARED / DEDICATED, MariaDB delta + log hapus |

Pekerjaan per aplikasi (semua naik versi bersamaan, aturan 4.2 standar):

| Aplikasi | 2.5.0 | 2.6.0 |
| --- | --- | --- |
| ERP (thread ERP) | indeks tenant di 338 tabel PURGE dicek; `onb_import_row` (filter subquery) diberi kolom tenant atau ditandai "salin penuh saat cutover"; loader arsip diuji | daftar tabel tanpa PK / `modified_date`; replica identity untuk tabel yang PK-nya tanpa `company_id` |
| HR | indeks `company_id` di semua tabel PURGE; RLS: job library memakai `app.bypass_rls` seperti mover | sama, PG |
| Salesman, CSA, DRC | indeks `company_id(, site_id)`; tabel tanpa PK diberi PK | `modified_date` di semua tabel tenant (MariaDB delta) |
| oniv-account | `PURGE` dipoll, timeout 30 detik, progres di konsol, ukuran tenant + peringatan ambang, arsip (`acc_tenant_archive`, job kedaluwarsa), pengaman prod | pindah tenant besar dari konsol, pantau slot replikasi |

Test:

- library unit: job purge (resume setelah restart, satu pelari, no-op saat berjalan, throttle mengecil saat batch
  lambat), DEDICATED tanpa hapus baris, arsip (manifest, hash, gagal = tidak ada yang terhapus);
- IT PG16 dan MariaDB 10.6 dengan tenant besar buatan (`generate_series` / `INSERT .. SELECT`, mis. 5 juta baris,
  ~2 GB) di database bersama dengan tenant kedua yang terus menulis: ukur lama batch, kunci terlama, p95 query tenant
  kedua (target: naik kurang dari 20%), tidak ada transaksi lebih dari beberapa detik;
- uji beban sekali di staging dengan ukuran mendekati prod (60 GB) sebelum purge prod pertama, dengan replika aktif:
  ukur lag replika dan pertumbuhan WAL / binlog;
- pulihkan arsip end-to-end di dev (purge → pulihkan → jumlah baris dan file sama).

### Rollout 2.6.0: hak database untuk pindah online (audit dev 2026-12-22, hanya baca)

Pindah (salin, trigger, tabel log `oniv_tenant_move_change`, fungsi `oniv_tenant_move_log` di PostgreSQL) berjalan
dengan **user runtime node asal** (`TenantPools`, role Vault `<service>[-<node>]`), bukan provisioner. Provisioner
hanya membuat / menghapus database (`TenantDatabaseCreator`). Yang dibutuhkan user runtime di database asal:

| Engine | Butuh | Grant `vault-node-setup.sh` sekarang |
| --- | --- | --- |
| PostgreSQL | `CREATE TRIGGER`: pemilik tabel atau hak `TRIGGER`; `CREATE` di schema `public` (tabel log + `CREATE FUNCTION oniv_tenant_move_log` di schema itu) | runtime anggota role pemilik (`sds_absence` HR, `sds_desktop` ERP), database tenant `OWNER` runtime, schema `public` milik `pg_database_owner` = cukup |
| MariaDB | hak `TRIGGER` + `CREATE` (tabel log) di database tenant; bila binlog aktif juga `SUPER` atau `log_bin_trust_function_creators = 1` | runtime `ALL PRIVILEGES` pada pola database service (termasuk `TRIGGER`, `CREATE`) = cukup selama binlog mati |

Hasil di dev (154.26.138.235):

| Node | Database / user runtime | Hasil |
| --- | --- | --- |
| postgres-16-n1-shared | `oniv_hr_shared` (pemilik `sds_absence`, 271 tabel milik `sds_absence`): `sds_absence_api_n1_shared`, `sds_absence_api` | TRIGGER 271/271, pemilik (lewat keanggotaan) 271/271, `CREATE` di `public`: ya |
| postgres-16-n1-shared | `oniv_erp_shared` (pemilik `sds_desktop`, 352 tabel milik `sds_desktop_api_n1_shared`): `sds_desktop_api_n1_shared` | TRIGGER 352/352, pemilik 352/352, `CREATE` di `public`: ya |
| postgres-16-n2-shared | `oniv_hr_shared`: `sds_absence_api_n2_shared` | TRIGGER 271/271, `CREATE` di `public`: ya |
| mariadb-sds-n1-shared | `sds_mobile_api_n1_shared`: `ALL` pada `sds\_mobile\_shared`, `sds\_mobile\_%`, `oniv\_salesman\_%` | cukup; `log_bin = 0`, `log_bin_trust_function_creators = 0` |
| mariadb-csa-n1-shared | `csa_express_api_n1_shared`: `ALL` pada `csa\_%` | cukup; `log_bin = 0` |
| mariadb-drc-n1-shared | `drc_mobile_api_n1_shared`: `ALL` pada `drc\_%` | cukup; `log_bin = 0` |

**Dev: tidak ada grant yang perlu diubah.** Belum dicek: node utama (role tanpa akhiran node) ERP / Salesman / CSA /
DRC di luar container di atas, dan node `-dedicated` / `-isolate` yang belum berisi tenant.

Bila cek di node lain / prod gagal, pernyataan yang dipakai (dev sudah disetujui, **belum dijalankan**; prod perlu OK
owner). `<runtime>` = user runtime node, `<owner>` = pemilik tabel:

```sql
-- PostgreSQL, per database tenant asal, sebagai superuser / pemilik
GRANT TRIGGER ON ALL TABLES IN SCHEMA public TO <runtime>;
ALTER DEFAULT PRIVILEGES FOR ROLE <owner> IN SCHEMA public GRANT TRIGGER ON TABLES TO <runtime>;
GRANT CREATE ON SCHEMA public TO <runtime>;

-- MariaDB, per node, bila runtime bukan ALL PRIVILEGES pada pola database service
GRANT TRIGGER, CREATE ON `<pola>`.* TO '<runtime>'@'%';
-- MariaDB, hanya bila @@log_bin = 1 di node itu (CREATE TRIGGER tanpa SUPER ditolak)
SET GLOBAL log_bin_trust_function_creators = 1;   -- plus log_bin_trust_function_creators = 1 di my.cnf node
```

Cek hanya baca sebelum rollout prod, per node:

```sql
-- PostgreSQL, di database tenant asal
SELECT count(*) FILTER (WHERE has_table_privilege('<runtime>', c.oid, 'TRIGGER')) AS trigger_ok, count(*) AS tables,
       has_schema_privilege('<runtime>', 'public', 'CREATE') AS schema_create
FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p');
-- MariaDB
SELECT @@log_bin, @@log_bin_trust_function_creators; SHOW GRANTS FOR '<runtime>'@'%';
```

## 8. Pertanyaan untuk Zul (dengan rekomendasi)

1. **Ambang tenant besar?** Rekomendasi: peringatan 10 GB, wajib DEDICATED 20 GB atau 20 juta baris di satu tabel.
2. **oniv memindah otomatis atau hanya memperingatkan?** Rekomendasi: memperingatkan; staff menjadwalkan pindah
   (ada jendela hanya-baca singkat yang perlu dikabarkan ke pelanggan).
3. **Purge besar boleh jalan kapan saja?** Rekomendasi: ya, dengan throttle; jam kerja tetap aman. Jendela malam
   hanya opsi config bila nanti terbukti mengganggu.
4. **Jendela hanya-baca saat cutover pindah DB berapa lama yang diterima?** Rekomendasi: maks. 5 menit, di luar jam
   kerja site.
5. **Nyalakan `wal_level=logical` di node PG prod (sekali restart)?** Rekomendasi: ya, dijadwalkan bersama
   pemeliharaan berikutnya; tanpa itu pindah tenant besar PG memakai cadangan delta `modified_date`.
6. **MariaDB: tenant besar wajib DEDICATED, tanpa Debezium?** Rekomendasi: ya.
7. **Arsip: format JSON Lines + manifest di bucket arsip terenkripsi Vault, 30 hari, lalu hapus otomatis?**
   Rekomendasi: ya; pulihkan hanya lewat prosedur staff dengan approver kedua.
8. **Paket Enterprise dibuat langsung DEDICATED?** Rekomendasi: ya.
