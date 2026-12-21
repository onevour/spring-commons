package com.onevour.core.oniv.tenant.archive;

/**
 * Kunci data arsip: satu kunci AES-256 per arsip, disimpan hanya dalam bentuk terbungkus (wrapped) di manifest dan
 * tabel arsip. Produksi: {@link VaultTransitArchiveKeys} (kunci induk tidak pernah keluar dari Vault).
 */
public interface ArchiveKeys {

    DataKey generate();

    /** buka kunci terbungkus; gagal = arsip tidak bisa dibuka */
    byte[] unwrap(String wrapped);

    final class DataKey {
        private final byte[] plaintext;
        private final String wrapped;

        public DataKey(byte[] plaintext, String wrapped) {
            this.plaintext = plaintext;
            this.wrapped = wrapped;
        }

        public byte[] getPlaintext() {
            return plaintext;
        }

        public String getWrapped() {
            return wrapped;
        }
    }
}
