package com.onevour.core.vault.database;

/**
 * Kredensial yang dibaca sekali untuk satu pekerjaan (misalnya provisioner membuat database tenant). close() mencabut
 * lease user dinamis; untuk static role tidak ada yang dicabut.
 */
public final class OneTimeCredential implements AutoCloseable {

    private final DbCredential credential;

    private final Runnable release;

    public OneTimeCredential(DbCredential credential, Runnable release) {
        this.credential = credential;
        this.release = release;
    }

    public DbCredential getCredential() {
        return credential;
    }

    @Override
    public void close() {
        release.run();
    }
}
