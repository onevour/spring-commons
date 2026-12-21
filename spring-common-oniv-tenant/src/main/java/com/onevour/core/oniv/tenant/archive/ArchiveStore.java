package com.onevour.core.oniv.tenant.archive;

import lombok.Data;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import javax.sql.DataSource;
import java.util.List;
import java.util.Optional;

/**
 * Daftar arsip tenant di database utama aplikasi ({@value #TABLE}): lokasi, kunci terbungkus, dan tanggal kedaluwarsa.
 * Job harian {@link ArchiveExpiry} menghapus isi arsip lewat tanggal dan mengisi deleted_at.
 */
public class ArchiveStore {

    public static final String TABLE = "oniv_tenant_archive";

    static final String DDL = "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
            + "archive_id VARCHAR(160) NOT NULL PRIMARY KEY, tenant_key VARCHAR(128) NOT NULL, oniv_tenant_id VARCHAR(64) NOT NULL, "
            + "prefix VARCHAR(400) NOT NULL, wrapped_key VARCHAR(1000) NOT NULL, rows_total BIGINT NOT NULL DEFAULT 0, "
            + "files_total BIGINT NOT NULL DEFAULT 0, status VARCHAR(16) NOT NULL, created_at BIGINT NOT NULL, "
            + "expires_at BIGINT NOT NULL, deleted_at BIGINT)";

    public static final String WRITING = "WRITING";
    public static final String READY = "READY";
    public static final String EXPIRED = "EXPIRED";

    @Data
    public static class Archive {
        private String archiveId;
        private String tenantKey;
        private String onivTenantId;
        private String prefix;
        private String wrappedKey;
        private long rowsTotal;
        private long filesTotal;
        private String status;
        private long createdAt;
        private long expiresAt;
        private Long deletedAt;
    }

    private static final String COLUMNS = "archive_id, tenant_key, oniv_tenant_id, prefix, wrapped_key, rows_total, files_total, "
            + "status, created_at, expires_at, deleted_at";

    private static final RowMapper<Archive> ROW = (rs, i) -> {
        Archive a = new Archive();
        a.setArchiveId(rs.getString(1));
        a.setTenantKey(rs.getString(2));
        a.setOnivTenantId(rs.getString(3));
        a.setPrefix(rs.getString(4));
        a.setWrappedKey(rs.getString(5));
        a.setRowsTotal(rs.getLong(6));
        a.setFilesTotal(rs.getLong(7));
        a.setStatus(rs.getString(8));
        a.setCreatedAt(rs.getLong(9));
        a.setExpiresAt(rs.getLong(10));
        long deleted = rs.getLong(11);
        a.setDeletedAt(rs.wasNull() ? null : deleted);
        return a;
    };

    private final JdbcTemplate jdbc;

    public ArchiveStore(DataSource mainDataSource) {
        this.jdbc = new JdbcTemplate(mainDataSource);
        jdbc.execute(DDL);
    }

    public void create(Archive a) {
        jdbc.update("INSERT INTO " + TABLE + " (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", a.getArchiveId(),
                a.getTenantKey(), a.getOnivTenantId(), a.getPrefix(), a.getWrappedKey(), a.getRowsTotal(), a.getFilesTotal(),
                a.getStatus(), a.getCreatedAt(), a.getExpiresAt(), a.getDeletedAt());
    }

    public void ready(String archiveId, long rows) {
        jdbc.update("UPDATE " + TABLE + " SET status = ?, rows_total = ? WHERE archive_id = ?", READY, rows, archiveId);
    }

    public void fileArchived(String archiveId) {
        jdbc.update("UPDATE " + TABLE + " SET files_total = files_total + 1 WHERE archive_id = ?", archiveId);
    }

    public Optional<Archive> find(String archiveId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE archive_id = ?", ROW, archiveId).stream().findFirst();
    }

    /** arsip lewat tanggal yang belum dihapus (juga yang gagal ditulis: WRITING lewat kedaluwarsa) */
    public List<Archive> expired(long now) {
        return jdbc.query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE expires_at <= ? AND deleted_at IS NULL", ROW, now);
    }

    public void deleted(String archiveId, long now) {
        jdbc.update("UPDATE " + TABLE + " SET status = ?, deleted_at = ? WHERE archive_id = ?", EXPIRED, now, archiveId);
    }
}
