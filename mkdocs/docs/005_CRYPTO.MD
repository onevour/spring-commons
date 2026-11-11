# 05. Crypto

Modul `spring-common-crypto` membungkus `javax.crypto` untuk AES dan RSA. Tidak bergantung
Spring, jadi bisa dipakai di aplikasi apa pun.

```groovy
implementation 'com.github.onevour.spring-commons:spring-common-crypto:<tag>'
```

Dua konsep:

- **Engine**: `AESCrypto` atau `RSACrypto`, dibuat dengan nama transformasi JCA.
- **Key loader**: dari mana kunci diambil. Kunci dimuat saat engine dibuat.

Semua engine mengimplementasikan `Crypto`:

```java
byte[] encrypt(String plainText);
String encryptToBase64(String plainText);
String decrypt(String base64);
String decrypt(byte[] data);
```

## AES

| Loader | Konstruktor | Catatan |
|---|---|---|
| `AESKeyBase64Loader` | `(base64Key)` atau `(base64Key, base64Iv)` | kunci 16/24/32 byte dalam Base64 |
| `AESKeyStringLoader` | `(key)` atau `(key, base64Iv)` | kunci dipakai byte UTF-8 apa adanya, panjangnya harus 16/24/32 |
| `AESKeyMinioLoader` | `(minioClient, bucket, path, keyId)` | membaca objek `path + keyId + "/secret.key"` dan `"/vector.key"` (IV, opsional) |

Transformasi yang didukung: mengandung `CBC` atau `GCM`.

### AES/CBC (butuh IV)

```java
AESCrypto aes = new AESCrypto("AES/CBC/PKCS5Padding", new AESKeyBase64Loader(base64Key, base64Iv));

String cipherText = aes.encryptToBase64("Test123#$#@4");
String plainText  = aes.decrypt(cipherText);
```

Selalu beri IV untuk CBC. Tanpa IV, enkripsi tetap "berhasil" dengan IV acak dari JCE yang tidak
tersimpan di mana pun, sehingga hasilnya tidak pernah bisa didekripsi.

### AES/GCM (tanpa IV di loader)

```java
AESCrypto aes = new AESCrypto("AES/GCM/NoPadding", new AESKeyBase64Loader(base64Key));
String cipherText = aes.encryptToBase64("Test123#$#@4");
String plainText  = aes.decrypt(cipherText);
```

### Kunci dari MinIO

```java
MinioClient minio = MinioClient.builder()
        .endpoint(minioUrl)
        .credentials(accessKey, secretKey)
        .build();

AESCryptoKeyLoader loader = new AESKeyMinioLoader(minio, "my-bucket", "key/aes/", "prod");
AESCrypto aes = new AESCrypto("AES/GCM/NoPadding", loader);
```

Struktur objek di bucket: `key/aes/prod/secret.key` (wajib) dan `key/aes/prod/vector.key` (IV, untuk CBC).

## RSA

| Loader | Konstruktor | Catatan |
|---|---|---|
| `RSAKeyBase64Loader` | `(base64PublicKey, base64PrivateKey)` | public X.509, private PKCS#8, keduanya Base64 dari byte DER. Salah satu boleh `null`. |
| `RSAKeyMinioLoader` | `(minioClient, bucket, path, keyId)` | membaca `public.key` dan `private.key` di `path + keyId + "/"` |
| `RSAKeyPemLoader` | `(publicPem, privatePem)` atau `fromFiles(pubPath, privPath)` | PEM SPKI/PKCS#1/sertifikat dan PKCS#8/PKCS#1, juga DER. PEM terenkripsi ditolak. |
| `RSAKeyPkcs12Loader` | `(path, password, alias)` atau `(bytes, password, alias)` | keystore `.p12`; `clearPasswords()` mengosongkan password setelah dimuat |
| `RSAKeyVaultLoader` | `(vault, publicKeyPem, wrappedPrivateKey)` | private key disimpan terbungkus Vault Transit; lihat bagian Vault |

Urutan argumen `RSAKeyBase64Loader` adalah **public dulu, lalu private**.

```java
RSACryptoKeyLoader loader = new RSAKeyBase64Loader(base64PublicKey, base64PrivateKey);
RSACrypto rsa = new RSACrypto("RSA/ECB/PKCS1Padding", loader);

String cipherText = rsa.encryptToBase64("Test123#$#@4");   // pakai public key
String plainText  = rsa.decrypt(cipherText);               // pakai private key
```

Hanya memegang public key (misalnya di sisi klien) cukup dengan `new RSAKeyBase64Loader(publicKey, null)`.
Memanggil `decrypt` tanpa private key akan gagal.

### OAEP dan tanda tangan PSS (disarankan)

`RSACrypto.of(loader)` membuat engine OAEP dengan SHA-256 dan MGF1-SHA-256 (parameter selalu eksplisit, tidak
memakai default JDK yang MGF1-SHA-1). Tanda tangan memakai RSASSA-PSS SHA-256, salt 32 byte.

```java
RSACrypto rsa = RSACrypto.of(RSAKeyPemLoader.fromFiles(Paths.get("public.pem"), Paths.get("private.pem")));

String c = rsa.encryptOaepToBase64("rahasia");     // maks rsa.maxOaepPlaintext() byte, mis. 190 untuk 2048 bit
String p = rsa.decryptOaepFromBase64(c);

byte[] sig = rsa.sign(data);                        // private key
boolean ok = rsa.verify(data, sig);                 // public key
```

`RSAKeys.newKeyPair()` (2048 bit) atau `RSAKeys.newKeyPair(bits)` membuat pasangan kunci baru.

### Pesan panjang (block cipher)

RSA hanya bisa mengenkripsi data sepanjang ukuran kunci. Untuk pesan yang lebih panjang
pakai varian block cipher yang memotong pesan per blok. Ukuran blok dekripsi mengikuti ukuran
kunci (1024, 2048, 4096 bit), dan data yang dienkripsi versi lama dengan kunci 1024 bit tetap bisa dibaca:

```java
String hex    = rsa.encryptBlockCipherToString(jsonPanjang);   // keluaran hex
String base64 = rsa.encryptBlockCipherToBase64(jsonPanjang);   // keluaran Base64

String plain  = rsa.decryptBlockCipherFromString(hex);
String plain2 = rsa.decryptBlockCipherFromBase64(base64);
```

## Kunci dari Vault Transit

`VaultTransitClient` memanggil HashiCorp Vault Transit lewat `java.net.http` (tanpa dependensi tambahan). Kunci
aplikasi disimpan **terbungkus** (`vault:vN:...`) di konfigurasi; plaintext kunci hanya ada di memori.

```java
VaultTransitClient vault = VaultTransitClient.builder()
        .address("https://vault.internal:8200")
        .mount("transit").key("oniv-hr")
        .appRole(roleId, secretId)            // atau .token(...), .appRoleSecretIdFile(roleId, path)
        .caCert(Paths.get("/etc/vault/ca.pem"))
        .build();
```

AES, sekali saja untuk membuat kunci terbungkus, lalu simpan hasilnya di konfigurasi:

```java
String wrapped = AESKeyVaultLoader.newWrappedKey(vault, 256);
AESCrypto aes = new AESCrypto("AES/GCM/NoPadding", new AESKeyVaultLoader(vault, wrapped));
```

RSA:

```java
RSAKeyVaultLoader.WrappedKeyPair pair = RSAKeyVaultLoader.newWrappedKeyPair(vault, 2048);
// simpan pair.publicKeyPem() dan pair.wrappedPrivateKey()
RSACrypto rsa = RSACrypto.of(new RSAKeyVaultLoader(vault, publicKeyPem, wrappedPrivateKey));
```

Rotasi kunci Vault: `vault.needsRewrap(wrapped)` lalu `vault.rewrap(wrapped)` dan simpan nilai barunya. Kunci data
di dalamnya tidak berubah, jadi data lama tetap terbaca.

## Enkripsi kolom JPA: `@FieldEncrypt`

Modul `spring-common-jpa-crypto` (Hibernate 5.6, Spring Boot 2.7) mengenkripsi field `String` entity secara
otomatis dengan AES-GCM, format `enc:v2:`. Ciphertext diikat ke `tabel.kolom` dan (bawaan) ke id baris.

```groovy
plugins { id 'net.bytebuddy.byte-buddy-gradle-plugin' version '1.14.12' }

dependencies {
    implementation 'com.github.onevour.spring-commons:spring-common-jpa-crypto:<tag>'
}
```

```java
@FieldEncrypt(blindIndex = "nikHash")
private String nik;
private String nikHash;      // HMAC-SHA256 hex dari nik (trim, huruf kecil), diisi otomatis untuk pencarian persis
```

```yaml
spring-common.jpa.crypto:
  key: ${FIELD_KEY:}           # base64 AES 128/192/256, wajib bila ada @FieldEncrypt
  key-id: k1
  require-enhancement: false   # true = startup gagal bila entity belum di-enhance
```

Tanpa kunci, aplikasi gagal start. Kunci bisa juga datang dari bean `FieldKeyResolver` sendiri (mis. dari Vault,
atau untuk rotasi: kunci aktif di `encryptionKey`, kunci lama tetap dilayani di `decryptionKey`).

### Enhancement Byte Buddy (lazy decrypt)

Dengan `FieldEncryptEnhancer` nilai baru didekripsi saat field pertama kali dibaca. Tanpa enhancement tetap
berfungsi, tetapi semua field didekripsi saat entity dimuat dan muncul WARN sekali per kelas.

```groovy
byteBuddy {
    discoverySet = configurations.compileClasspath
    adjustment = net.bytebuddy.build.gradle.Adjustment.NONE
    transformation { pluginName = 'com.onevour.core.jpa.crypto.enhance.FieldEncryptEnhancer' }
}
// dengan Adjustment.NONE task byteBuddy tidak terkait otomatis; kaitkan manual
tasks.named('classes') { dependsOn 'byteBuddy' }
sourceSets.main.output.classesDirs.builtBy('byteBuddy')
```

`adjustment = NONE` dipakai bila build punya task kustom yang gagal dibuat di module non-boot (mis. task `deploy`
yang mengacu `bootJar`): adjustment bawaan menelusuri task semua project dan ikut membuat task itu. Dua baris
terakhir wajib, kalau tidak class hasil enhance tidak dipakai oleh test maupun module lain.

### Format lama

Daftarkan bean `LegacyFieldFormat` untuk membaca ciphertext format lama. Nilai lama tetap terbaca, dan saat field
diubah nilainya ditulis ulang sebagai `enc:v2:`. Jalur tanpa entity (JDBC) bisa memakai
`FieldEncryptor.decryptUnchecked(raw)` yang membaca v2 dan format lama.

## Mengelola kunci

- Jangan menyimpan kunci di source code atau properti yang ikut ter-commit. Ambil dari environment variable, secret manager, atau MinIO.
- Untuk membaca kunci dari resource/file sendiri, konversi dulu ke Base64 lalu pakai `AESKeyBase64Loader` / `RSAKeyBase64Loader`:

```java
String base64 = Base64.getEncoder().encodeToString(Files.readAllBytes(Paths.get("/etc/app/public.key")));
```
