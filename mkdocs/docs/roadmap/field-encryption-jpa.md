# Catatan Pengembangan: Enkripsi per Field JPA dengan Anotasi

> Status: **diimplementasikan di 2.0.5** sebagai modul `spring-common-jpa-crypto` dengan anotasi
> `@FieldEncrypt` (bukan `@Encrypted`/`@BlindIndex` seperti rancangan di bawah). Panduan pemakaian ada di
> [Crypto](../005_CRYPTO.MD#enkripsi-kolom-jpa-fieldencrypt). Dokumen ini disimpan sebagai catatan rancangan.

## 1. Tujuan

Menyediakan enkripsi per field pada entity JPA cukup dengan anotasi. Nilai dienkripsi otomatis saat disimpan
dan didekripsi otomatis saat dibaca, sehingga kode service tidak perlu memanggil fungsi kripto secara manual.

- Kriptografi memakai `spring-common-crypto`: `AESCrypto.gcm(byte[])` dengan AES-GCM, nonce 12 byte, tag 16 byte
  dan AAD.
- Kunci tidak pernah keluar dari aplikasi. Kunci tidak muncul di log, di respons, maupun di pesan exception.
- Data plaintext lama tetap terbaca selama masa migrasi.

## 2. Rancangan API

```java
@Entity
public class Employee {

    @Encrypted                                   // AES-GCM, AAD = tabel/kolom + id
    private String nik;

    @Encrypted(scope = "company", version = 1)   // opsional: lingkup kunci dan versi format
    @BlindIndex(column = "email_bidx")           // kolom terpisah untuk pencarian persis
    private String email;

    @Encrypted
    private LocalDate birthDate;                 // non-String lewat serializer
}
```

### `@Encrypted`

| Atribut   | Bawaan    | Keterangan                                                                     |
|-----------|-----------|--------------------------------------------------------------------------------|
| `scope`   | `""`      | Petunjuk lingkup kunci untuk `KeyResolver`, misalnya `company`, `site` atau `employee`. |
| `context` | `""`      | Tambahan AAD yang tetap (opsional), misalnya nama domain.                      |
| `version` | `1`       | Versi format ciphertext yang dipakai saat menulis.                             |
| `nullable`| `true`    | Nilai `null` tetap disimpan sebagai `null` dan tidak dienkripsi.               |

### `@BlindIndex` (opsional)

- Diberikan pada kolom yang perlu dicari secara persis, misalnya email, NIK atau nomor rekening.
- Nilainya HMAC-SHA256 dari nilai yang dinormalisasi (`trim` lalu `lowerCase`, dapat diatur) dan disimpan di
  **kolom terpisah**.
- Kunci HMAC diturunkan dari kunci lingkup (HKDF atau HMAC dengan label `"blind-index"`). Kunci ini tidak sama
  dengan kunci enkripsi.
- Hanya mendukung kesamaan persis (`=`/`IN`). Tidak mendukung prefix maupun rentang.
- Prasyarat: `spring-common-crypto` perlu menambah API HMAC (`Hmac.sha256(key, data)`) agar tidak ada
  `javax.crypto` di modul pemakai.

### Serializer tipe

| Tipe Java                                 | Bentuk byte sebelum dienkripsi |
|-------------------------------------------|--------------------------------|
| `String`                                  | UTF-8                          |
| `byte[]`                                  | apa adanya                     |
| `LocalDate`                               | ISO-8601 `yyyy-MM-dd`          |
| `LocalDateTime`                           | ISO-8601                       |
| `BigDecimal`                              | `toPlainString()`              |
| `Long`/`Integer`                          | desimal                        |
| Tipe lain (melalui SPI `FieldSerializer`) | ditentukan oleh implementasi SPI |

Di database, kolom bertipe `text`/`varchar` (base64) atau `bytea`, tergantung tipe kolom yang dipetakan.

## 3. Integrasi JPA

### Opsi A — `AttributeConverter` generik

`EncryptedStringConverter implements AttributeConverter<String, String>`, ditambah varian untuk `byte[]` dan
`LocalDate`.

Kelebihan:

- Standar JPA, sehingga tidak bergantung pada Hibernate.
- Sederhana, dan sudah terbukti di `sds-absence-database`.

Keterbatasan:

- Converter **tidak mengetahui** entity, id baris maupun tenant. Akibatnya:
  - AAD tidak dapat memuat id baris, sehingga nilai terenkripsi bisa ditukar antar baris tanpa terdeteksi;
  - kunci per tenant memerlukan `ThreadLocal` (misalnya `CryptoContext.set(companyId)`) atau `KeyResolver`
    global yang membaca konteks request. Cara ini rawan bocor antar thread pada job, async dan batch.
- Satu kelas converter dibutuhkan per tipe Java, dan atribut anotasi tidak dapat dibaca dari converter.

### Opsi B — Hibernate event listener (direkomendasikan)

Listener didaftarkan melalui `Integrator` atau `HibernatePropertiesCustomizer`:

- `PreInsertEventListener` / `PreUpdateEventListener`: mengenkripsi nilai pada `event.getState()` untuk properti
  ber-`@Encrypted`, lalu mengisi kolom `@BlindIndex`;
- `PostLoadEventListener`: mendekripsi nilai ke field entity.

Kelebihan:

- Listener mengetahui **entity, nama tabel/kolom dan id**, sehingga AAD dapat mengikat ciphertext ke baris.
- Lingkup kunci dapat diambil dari entity itu sendiri, misalnya field `companyId` atau `siteId`, melalui
  `KeyResolver`, tanpa `ThreadLocal`.
- Satu mekanisme untuk semua tipe melalui serializer.
- Atribut anotasi (`scope`, `version`) dapat dibaca.

Konsekuensi:

- Bergantung pada Hibernate 5.6 (Spring Boot 2.7). Dukungan Hibernate 6 (Boot 3) perlu adapter terpisah karena
  API event-nya berubah.
- Entity yang sudah dibaca menyimpan plaintext di memori. Hal ini dapat diterima dan sama dengan opsi A.
- Hasil dekripsi di `PostLoad` tidak boleh memicu dirty checking. Snapshot `loadedState` harus diperbarui agar
  tidak terjadi `UPDATE` sia-sia.

**Rekomendasi: opsi B.** Alasannya:

1. AAD dengan id baris adalah tujuan keamanan utama, dan hanya listener yang dapat menyediakannya.
2. Kunci per tenant tidak perlu `ThreadLocal`.
3. Satu titik integrasi menangani semua tipe.

Opsi A tetap disediakan sebagai *fallback* (AAD tanpa id) untuk kasus non-Hibernate.

### Modul baru: `spring-common-jpa-crypto`

Dependensinya `spring-common-crypto` dan `spring-common-jpa`, ditambah `hibernate-core` sebagai `compileOnly`.
Fitur ini tidak dimasukkan ke `spring-common-crypto` agar modul kripto tetap ringan, tanpa JPA maupun Hibernate,
dan tetap dapat dipakai untuk file atau pesan. Auto-configuration didaftarkan melalui
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` dan aktif jika ada bean
`KeyResolver`.

## 4. SPI `KeyResolver`, envelope encryption, Vault

```java
public interface KeyResolver {
    /** kunci data aktif untuk menulis: id + versi + AESCrypto */
    DataKey current(KeyScope scope);
    /** kunci untuk membaca ciphertext lama berdasarkan id/versi di header */
    DataKey byId(long keyId);
}
```

- **Lingkup**:
  - `KeyScope` (tenant/company, site, employee, global) diturunkan dari entity melalui `scope` pada anotasi dan
    `ScopeExtractor`, misalnya membaca field `companyId`.
  - Satu kunci per lingkup membuat kebocoran satu kunci tidak membuka data tenant lain.
- **Envelope encryption**:
  - Kunci data (DEK, 256 bit, `AESKeys.newKey()`) disimpan **terbungkus** oleh master key (KEK) di tabel kunci,
    misalnya `sec_data_key(id, scope, scope_id, version, wrapped, kek_id, status)`.
  - DEK hanya ada di memori dalam cache dengan TTL.
  - Baris kunci **tidak pernah dihapus**, cukup ditandai `retired`, agar data lama tetap terbaca.
- **Rotasi**:
  - DEK versi baru dibuat untuk penulisan baru, sedangkan versi lama tetap dapat dibaca.
  - Re-encrypt data lama dijalankan sebagai job batch (lihat bagian 8).
  - Rotasi KEK cukup membungkus ulang DEK, tanpa menyentuh data.
- **Vault Transit (opsional)**:
  - `KekProvider` disediakan dalam dua implementasi: `EnvKekProvider` (kunci dari env atau Docker secret) dan
    `VaultTransitKekProvider` (wrap/unwrap DEK melalui `transit/encrypt` dan `transit/decrypt`).
  - Data field tidak pernah dikirim ke Vault. Hanya DEK yang dibungkus atau dibuka.
  - Pola ini sudah diterapkan untuk file storage di `sds-absence-api` (`EnvKeyProvider`, `StorageKeyStore`).

## 5. Format ciphertext

Untuk kolom teks, nilai disimpan sebagai `prefix + base64(biner)`:

```
enc:v2:<base64( ver(1) | keyId(8, big-endian) | nonce(12) | ciphertext | tag(16) )>
```

- `ver` adalah versi format. Dengan versi ini, algoritma atau tata letak dapat diganti tanpa ambigu.
- `keyId` adalah id baris kunci data, yang juga mengidentifikasi versi kunci. Dekripsi memilih kunci melalui
  `KeyResolver.byId`.
- Header (`ver` dan `keyId`) **ikut masuk ke AAD**, sehingga perubahan header membuat dekripsi gagal.
- Kolom `bytea` memakai biner yang sama tanpa prefix dan tanpa base64.
- **Panjang kolom** (teks): `7 + ceil((1 + 8 + 12 + n + 16) / 3) * 4` karakter, dengan `n` = panjang plaintext
  dalam byte UTF-8. Contoh: NIK 16 karakter menghasilkan sekitar 79 karakter, dan email 64 byte menghasilkan
  sekitar 139 karakter. Gunakan `text` atau `varchar` minimal 2 × panjang plaintext + 64.
- Format lama `enc:v1:` (FieldCrypto, bagian 10) **tetap harus terbaca**, dan penulisan baru memakai `v2`.

## 6. AAD (Additional Authenticated Data)

```
AAD = "<tabel>.<kolom>|<id entity>|v<ver>|k<keyId>"
```

- Nama tabel dan kolom mencegah nilai dipindahkan ke kolom lain, misalnya NIK ke kolom nama.
- Id entity mencegah nilai **ditukar antar baris**, misalnya rekening karyawan A disalin ke karyawan B.
- **Insert sebelum id tersedia**:
  - Untuk id dari sequence (`GenerationType.SEQUENCE`, disarankan), id sudah diisi Hibernate sebelum
    `PreInsert`, sehingga AAD lengkap.
  - Untuk `IDENTITY` (id dibuat database), id belum diketahui saat insert. Pilihannya:
    1. memakai sequence untuk entity yang memiliki field terenkripsi (direkomendasikan);
    2. AAD tanpa id (`<tabel>.<kolom>||v..`) yang ditandai di header (flag `noId`), dengan risiko pertukaran antar
       baris yang didokumentasikan;
    3. memakai UUID yang dibuat aplikasi sebagai AAD.
  - Pilihan ini harus konsisten per entity karena AAD dicatat di header.

## 7. Keterbatasan

- Kolom terenkripsi **tidak dapat** dipakai untuk `LIKE`, `ORDER BY`, perbandingan rentang (`<`, `>`,
  `BETWEEN`), agregasi, maupun `GROUP BY` di database.
- Indeks biasa pada kolom terenkripsi tidak berguna karena nonce acak membuat ciphertext selalu berbeda. Indeks
  diletakkan pada kolom `@BlindIndex`.
- **Native query, `JdbcTemplate` dan JPQL bulk update/delete tidak melewati listener maupun converter.** Nilai
  yang dibaca dari jalur tersebut masih berupa ciphertext dan harus didekripsi manual melalui helper, misalnya
  `FieldCipher.decrypt(table, column, id, value)`. Penulisan melalui jalur tersebut harus mengenkripsi secara
  manual.
- **Spring Data derived query** (`findByEmail(String)`) pada kolom terenkripsi tidak akan menemukan data. Sebagai
  gantinya, gunakan `findByEmailBidx(blindIndex(email))` atau metode bantu repository.
- Criteria API / Specification dengan predicate pada kolom terenkripsi memiliki keterbatasan yang sama.
- Ukuran data membesar (lihat bagian 5) dan ada biaya CPU per baris. Untuk daftar besar, sebaiknya hanya kolom
  yang ditampilkan yang dibaca.
- Log SQL (`show-sql`, binding parameter TRACE) akan berisi ciphertext, bukan plaintext. Hal ini benar, tetapi
  plaintext tidak boleh di-log di lapisan lain.

## 8. Migrasi data plaintext lama dan rotasi

- **Pembacaan campuran**: nilai tanpa prefix `enc:` dianggap plaintext lama dan dikembalikan apa adanya. Perilaku
  ini dapat dimatikan per entity setelah migrasi selesai (`strict = true`).
- **Job batch migrasi**:
  - Job membaca per halaman baris yang belum terenkripsi (kolom penanda, misalnya `enc_version` atau `NOT LIKE
    'enc:%'`), lalu mengenkripsi dan menulis kembali dalam transaksi kecil.
  - Job bersifat idempoten (nilai yang sudah ber-prefix dilewati) dan dapat dilanjutkan.
  - Hasilnya dicatat sebagai ringkasan jumlah, tanpa nilai.
  - Contoh yang sudah ada: `EncryptionMigrationRunner` di `sds-absence-api`.
- **Rotasi kunci (re-encrypt)**:
  - Job yang sama menangani baris dengan `keyId` atau versi format lama, yaitu dekripsi dengan kunci lama lalu
    enkripsi ulang dengan kunci aktif.
  - Kunci lama ditandai `retired` setelah tidak ada lagi baris yang memakainya. Kunci tetap tidak dihapus.
- **Blind index**: kolom index diisi dalam batch yang sama. Rotasi kunci HMAC memerlukan pengisian ulang seluruh
  kolom index.

## 9. Pengujian yang dibutuhkan

- Round-trip setiap tipe yang didukung (`String`, `byte[]`, `LocalDate`, `BigDecimal`, `null`, string kosong,
  Unicode).
- Ciphertext tersimpan di database (dibaca melalui JDBC mentah) tidak memuat plaintext dan sesuai format `v2`.
- AAD:
  - nilai yang disalin ke baris lain atau kolom lain gagal didekripsi;
  - header yang diubah gagal didekripsi;
  - tag yang dirusak gagal didekripsi.
- Kunci per tenant: data tenant A tidak dapat dibaca dengan kunci tenant B.
- Rotasi: data `keyId` lama tetap terbaca, job re-encrypt memindahkannya ke kunci aktif, dan kunci lama tidak
  dihapus.
- Kompatibilitas: vektor tetap `enc:v1:` dari FieldCrypto lama terbaca, dan nilai plaintext lama terbaca.
- `PostLoad` tidak memicu `UPDATE` (dirty checking), yang diverifikasi dengan statement statistics Hibernate.
- Blind index: pencarian persis menemukan data dan normalisasi konsisten.
- `IDENTITY` vs `SEQUENCE`: perilaku AAD sesuai pilihan di bagian 6.
- Tidak ada kunci maupun plaintext di log (log ditangkap dengan `OutputCaptureExtension`).
- Uji integrasi dengan PostgreSQL dan MariaDB (modul `spring-jpa-postgres-test` / `spring-jpa-mariadb-test`).

## 10. Referensi implementasi yang sudah ada

- **`sds-absence-database` — `com.onevour.sds.absence.database.crypto.FieldCrypto`**:
  - Format `enc:v1:` + base64(nonce 12 ‖ ciphertext ‖ tag 16), AES-GCM **tanpa AAD**, dengan satu kunci global
    `app.crypto.key` (16/24/32 byte).
  - Sejak spring-common-crypto 2.0.5, enkripsi dan dekripsinya memakai `AESCrypto`.
  - Blind index berupa HMAC-SHA256 hex dengan kunci turunan `HMAC(key, "blind-index")`.
  - Format ini **harus tetap terbaca** oleh modul baru. `FieldCryptoTest` memuat vektor uji tetapnya.
  - Integrasi saat ini memakai `EncryptedStringConverter` (opsi A) dan `EncryptionMigrationRunner` (migrasi).
- **`sds-absence-integration-storage` — `FileStorageService`, `EnvKeyProvider`, `StorageKeyStore`**: rujukan untuk:
  - envelope encryption per lingkup (company/site/employee);
  - header berversi + key id masuk AAD (`OHE2`);
  - rotasi master key dengan rewrap;
  - Vault Transit sebagai KEK.
