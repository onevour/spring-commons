package com.onevour.core.jpa.crypto;

/**
 * SPI kunci HMAC blind index. Default ({@link SingleKeyFieldKeyResolver}): HMAC-SHA256(kunci data, "blind-index"),
 * sama dengan blind index sds-absence FieldCrypto (enc:v1), jadi hash lama tetap cocok.
 */
public interface BlindIndexKeyProvider {

    byte[] blindIndexKey(FieldContext context);
}
