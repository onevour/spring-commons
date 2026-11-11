package com.onevour.core.jpa.crypto;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Enkripsi kolom entity JPA (AES-256-GCM, format {@code enc:v2:}). Hanya untuk field {@code String}; kolom database
 * tetap teks.
 *
 * <pre>
 * &#64;FieldEncrypt(blindIndex = "nikHash")
 * private String nik;
 * private String nikHash;   // HMAC-SHA256 hex dari nik (pencarian persis), diisi otomatis
 * </pre>
 *
 * Dengan entity yang di-enhance {@code FieldEncryptEnhancer} (build time, Byte Buddy) nilai didekripsi saat field
 * pertama kali dibaca (lazy) dan di-cache. Tanpa enhancement: didekripsi langsung saat entity dimuat (eager) dan
 * tercatat WARN sekali per kelas.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface FieldEncrypt {

    /**
     * Nama field pendamping (String) untuk blind index HMAC-SHA256 hex dari nilai yang dinormalisasi (trim, huruf
     * kecil). Kosong = tanpa blind index.
     */
    String blindIndex() default "";

    /** Lingkup kunci yang diteruskan ke {@link FieldKeyResolver} (mis. "pii", "payroll"). Kosong = kunci default. */
    String scope() default "";

    /**
     * Ikat ciphertext ke id baris (masuk AAD), jadi nilai yang disalin ke baris lain gagal didekripsi. Id harus sudah
     * ada saat INSERT; untuk {@code GenerationType.IDENTITY} id baru ada setelah INSERT, sehingga nilai hasil INSERT
     * tidak terikat ke id dan baru terikat saat field diubah lewat UPDATE.
     */
    boolean bindRow() default true;
}
