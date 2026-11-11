package com.onevour.core.jpa.crypto.runtime;

import com.onevour.core.jpa.crypto.FieldEncryptException;
import com.onevour.core.jpa.crypto.FieldEncryptor;

/**
 * Dipanggil accessor hasil enhancement ({@code $$_fe_read_<field>} / {@code $$_fe_write_<field>}) dan listener
 * Hibernate. Field entity menyimpan nilai mentah kolom (ciphertext) sejak load; plaintext baru didekripsi saat field
 * pertama kali dibaca, lalu di-cache per entity.
 */
public final class FieldEncryptRuntime {

    private FieldEncryptRuntime() {
    }

    /** status entity, dibuat bila belum ada */
    public static FieldEncryptState state(Object entity) {
        FieldEncryptEnhanced e = (FieldEncryptEnhanced) entity;
        FieldEncryptState s = e.$$_fe_getState();
        if (s == null) {
            s = new FieldEncryptState();
            e.$$_fe_setState(s);
        }
        return s;
    }

    /** baca field: {@code raw} = nilai field saat ini */
    public static String read(Object entity, String field, String raw) {
        if (raw == null) return null;
        FieldEncryptState s = state(entity);
        synchronized (s) {
            FieldEncryptState.Slot slot = s.slot(field);
            if (raw == slot.written) return raw;
            if (slot.decrypted && raw.equals(slot.stored)) return slot.plain;
            FieldEncryptEngine engine = s.engine;
            if (engine == null) {
                if (!raw.startsWith("enc:")) return raw;
                throw new FieldEncryptException("ciphertext " + entity.getClass().getSimpleName() + "." + field
                        + " tidak bisa dibaca: entity tidak dimuat lewat session factory dengan @FieldEncrypt aktif");
            }
            FieldEncryptor enc = engine.encryptor();
            if (!enc.isEncrypted(raw) && !raw.startsWith("enc:")) return raw;
            EntityMeta meta = engine.entity(entity.getClass());
            FieldMeta fm = meta == null ? null : meta.field(field);
            if (fm == null) throw new FieldEncryptException("field " + field + " tidak terdaftar sebagai @FieldEncrypt");
            String plain = enc.decrypt(fm.context(), fm.bindRow() ? meta.rowId(entity) : null, raw);
            if (raw.equals(slot.stored)) slot.cache(raw, plain);
            return plain;
        }
    }

    /**
     * tulis field: mengembalikan nilai yang disimpan ke field. Menulis plaintext yang sama dengan isi ciphertext
     * tersimpan mempertahankan ciphertext (entity tidak menjadi dirty), juga bila field belum pernah dibaca.
     */
    public static String write(Object entity, String field, String current, String value) {
        FieldEncryptState s = state(entity);
        synchronized (s) {
            FieldEncryptState.Slot slot = s.slot(field);
            if (value != null && current != null && current != slot.written && current.equals(slot.stored)) {
                String plain = null;
                if (slot.decrypted) {
                    plain = slot.plain;
                } else if (s.engine != null) {
                    try {
                        plain = read(entity, field, current);
                    } catch (FieldEncryptException e) {
                        plain = null;   // nilai lama tidak terbaca: ditimpa nilai baru
                    }
                }
                if (value.equals(plain)) return current;
            }
            slot.written = value;
            return value;
        }
    }

    // ---------------------------------------------------------------------------------------------------- listener

    /** setelah load / refresh: field berisi nilai kolom; cache lama dibuang */
    public static void loaded(FieldEncryptEngine engine, Object entity, EntityMeta meta) {
        FieldEncryptState s = state(entity);
        synchronized (s) {
            s.engine = engine;
            for (FieldMeta fm : meta.fields()) s.slot(fm.name()).reset(fm.raw(entity));
        }
    }

    /** true bila nilai mentah perlu dienkripsi saat flush (ditulis aplikasi, atau teks biasa lama) */
    public static boolean needsEncrypt(FieldEncryptEngine engine, Object entity, FieldMeta fm, String raw) {
        if (raw == null) return false;
        FieldEncryptState s = state(entity);
        synchronized (s) {
            s.engine = engine;
            FieldEncryptState.Slot slot = s.slot(fm.name());
            if (raw == slot.written) return true;
            // diisi di luar accessor (reflection, merge, deserializer field): bukan nilai dari database = dienkripsi
            if (!raw.equals(slot.stored)) return true;
        }
        // nilai dari database: teks biasa lama dienkripsi, ciphertext (termasuk format lama) dibiarkan
        return !engine.encryptor().isEncrypted(raw) && !raw.startsWith("enc:");
    }

    /** setelah dienkripsi saat flush: field berisi ciphertext, plaintext di-cache */
    public static void flushed(Object entity, FieldMeta fm, String cipher, String plain) {
        FieldEncryptState s = state(entity);
        synchronized (s) {
            s.slot(fm.name()).cache(cipher, plain);
        }
    }
}
