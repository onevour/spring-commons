package com.onevour.core.jpa.crypto.runtime;

import com.onevour.core.jpa.crypto.FieldEncryptor;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** mesin per session factory: {@link FieldEncryptor} + metadata entity */
public final class FieldEncryptEngine {

    private static final EntityMeta NONE = new EntityMeta(Object.class, null, java.util.Collections.emptyList());

    private final FieldEncryptor encryptor;
    private final Map<Class<?>, EntityMeta> entities;
    private final Map<Class<?>, EntityMeta> resolved = new ConcurrentHashMap<>();

    public FieldEncryptEngine(FieldEncryptor encryptor, Map<Class<?>, EntityMeta> entities) {
        this.encryptor = encryptor;
        this.entities = new ConcurrentHashMap<>(entities);
    }

    public FieldEncryptor encryptor() {
        return encryptor;
    }

    /** metadata untuk class runtime entity (atau superclass terdekat yang terdaftar); null bila tidak ada */
    public EntityMeta entity(Class<?> type) {
        EntityMeta m = resolved.computeIfAbsent(type, t -> {
            for (Class<?> c = t; c != null && c != Object.class; c = c.getSuperclass()) {
                EntityMeta e = entities.get(c);
                if (e != null) return e;
            }
            return NONE;
        });
        return m == NONE ? null : m;
    }

    public boolean isEmpty() {
        return entities.isEmpty();
    }
}
