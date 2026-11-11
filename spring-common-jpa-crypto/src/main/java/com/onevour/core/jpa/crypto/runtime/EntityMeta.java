package com.onevour.core.jpa.crypto.runtime;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** field {@code @FieldEncrypt} satu entity (hasil scan metadata Hibernate saat startup) */
public final class EntityMeta {

    private final Class<?> entityClass;
    private final Field idField;
    private final Map<String, FieldMeta> fields = new LinkedHashMap<>();
    private final boolean enhanced;

    /**
     * @param idField field identifier (tipe dasar) untuk mengikat ciphertext ke id baris; null = tidak diikat
     */
    public EntityMeta(Class<?> entityClass, Field idField, List<FieldMeta> fields) {
        this.entityClass = entityClass;
        this.idField = idField;
        if (idField != null) idField.setAccessible(true);
        boolean all = true;
        for (FieldMeta f : fields) {
            this.fields.put(f.name(), f);
            all &= f.enhanced();
        }
        this.enhanced = all;
    }

    public Class<?> entityClass() {
        return entityClass;
    }

    public Iterable<FieldMeta> fields() {
        return Collections.unmodifiableCollection(fields.values());
    }

    public FieldMeta field(String name) {
        return fields.get(name);
    }

    /** semua field terenkripsi entity ini di-enhance */
    public boolean enhanced() {
        return enhanced;
    }

    /** id baris sebagai String, null bila belum ada / tidak diikat */
    public String rowId(Object entity) {
        if (idField == null) return null;
        try {
            Object id = idField.get(entity);
            return id == null ? null : String.valueOf(id);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    public boolean bindsRow() {
        return idField != null;
    }
}
