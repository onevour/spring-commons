package com.onevour.core.jpa.crypto;

import java.util.Objects;

/**
 * Konteks satu kolom terenkripsi: entity, field, tabel.kolom dan scope. {@link #context()} ("tabel.kolom") masuk ke
 * AAD dan header ciphertext.
 */
public final class FieldContext {

    private final Class<?> entityClass;
    private final String field;
    private final String table;
    private final String column;
    private final String scope;

    public FieldContext(Class<?> entityClass, String field, String table, String column, String scope) {
        this.entityClass = entityClass;
        this.field = field;
        this.table = Objects.requireNonNull(table, "table");
        this.column = Objects.requireNonNull(column, "column");
        this.scope = scope == null ? "" : scope;
    }

    /** konteks dari header ciphertext (jalur JDBC / tanpa entity): hanya tabel.kolom */
    public static FieldContext of(String context, String scope) {
        int dot = context.lastIndexOf('.');
        String table = dot < 0 ? "" : context.substring(0, dot);
        String column = dot < 0 ? context : context.substring(dot + 1);
        return new FieldContext(null, null, table, column, scope);
    }

    /** null pada jalur tanpa entity */
    public Class<?> entityClass() {
        return entityClass;
    }

    /** nama field java; null pada jalur tanpa entity */
    public String field() {
        return field;
    }

    public String table() {
        return table;
    }

    public String column() {
        return column;
    }

    public String scope() {
        return scope;
    }

    /** "tabel.kolom" (huruf kecil) */
    public String context() {
        return table.isEmpty() ? column : table + "." + column;
    }

    @Override
    public String toString() {
        return (entityClass == null ? "" : entityClass.getSimpleName() + "." + field + " ") + "[" + context() + "]";
    }
}
