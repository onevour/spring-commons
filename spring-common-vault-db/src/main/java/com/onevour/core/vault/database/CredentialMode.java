package com.onevour.core.vault.database;

/**
 * Cara Vault merotasi kredensial database satu role.
 */
public enum CredentialMode {

    /** static role (database/static-creds): user tetap, Vault hanya mengganti password sesuai jadwal */
    STATIC,

    /** role dinamis (database/creds): Vault membuat user baru setiap lease, user lama dihapus saat lease habis */
    DYNAMIC
}
