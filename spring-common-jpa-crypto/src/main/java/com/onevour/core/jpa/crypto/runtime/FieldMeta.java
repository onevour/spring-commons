package com.onevour.core.jpa.crypto.runtime;

import com.onevour.core.jpa.crypto.FieldContext;

import java.lang.reflect.Field;

/** satu field {@code @FieldEncrypt} dari satu entity */
public final class FieldMeta {

    private final String name;
    private final Field field;
    private final FieldContext context;
    private final boolean bindRow;
    private final boolean enhanced;
    private final String blindIndexName;
    private final Field blindIndexField;

    public FieldMeta(String name, Field field, FieldContext context, boolean bindRow, boolean enhanced,
                     String blindIndexName, Field blindIndexField) {
        this.name = name;
        this.field = field;
        this.context = context;
        this.bindRow = bindRow;
        this.enhanced = enhanced;
        this.blindIndexName = blindIndexName;
        this.blindIndexField = blindIndexField;
        field.setAccessible(true);
        if (blindIndexField != null) blindIndexField.setAccessible(true);
    }

    public String name() {
        return name;
    }

    public FieldContext context() {
        return context;
    }

    public boolean bindRow() {
        return bindRow;
    }

    /** class yang mendeklarasikan field sudah diproses FieldEncryptEnhancer */
    public boolean enhanced() {
        return enhanced;
    }

    /** nama property companion blind index, null bila tidak ada */
    public String blindIndexName() {
        return blindIndexName;
    }

    /** nilai mentah field (tanpa lewat accessor hasil enhancement) */
    public String raw(Object entity) {
        try {
            return (String) field.get(entity);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    public void setRaw(Object entity, String value) {
        try {
            field.set(entity, value);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    public void setBlindIndex(Object entity, String value) {
        try {
            blindIndexField.set(entity, value);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String toString() {
        return context.toString();
    }
}
