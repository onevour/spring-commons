package com.onevour.core.jpa.crypto.runtime;

/**
 * Ditambahkan {@code FieldEncryptEnhancer} ke entity yang punya field {@code @FieldEncrypt}. Jangan diimplementasikan
 * manual.
 */
public interface FieldEncryptEnhanced {

    FieldEncryptState $$_fe_getState();

    void $$_fe_setState(FieldEncryptState state);
}
