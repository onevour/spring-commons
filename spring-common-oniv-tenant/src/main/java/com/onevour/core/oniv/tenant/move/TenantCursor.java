package com.onevour.core.oniv.tenant.move;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;

/**
 * Baca banyak baris dengan cursor database, bukan dimuat sekaligus ke memori. Satu-satunya cara library (dan aplikasi,
 * mis. {@code TenantSeeder.purgeFiles}) membaca data tenant dalam jumlah besar:
 * <ul>
 * <li>PostgreSQL: driver hanya memakai cursor bila autocommit mati dan fetchSize &gt; 0; tanpa itu semua baris dimuat
 * ke heap;</li>
 * <li>MariaDB (mariadb-java-client): fetchSize &gt; 0 = result set streaming.</li>
 * </ul>
 * Helper ini menyalakan keduanya, menjalankan {@code handler} per baris, lalu mengembalikan autocommit seperti semula
 * (transaksi baca di-commit). Handler menulis langsung ke tujuan (gzip, antrean, tabel lain), tidak mengumpulkan baris.
 */
public final class TenantCursor {

    /** baris per fetch dari server */
    public static final int FETCH = 1_000;

    /** dipanggil sekali per baris; ResultSet sudah di baris itu, jangan panggil next() */
    public interface RowHandler {
        void row(ResultSet row) throws Exception;
    }

    /** mengikat parameter statement sendiri (mis. nilai primary key teks lewat dialect) */
    public interface Binder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    private TenantCursor() {
    }

    /** @return jumlah baris yang dibaca */
    public static long forEach(Connection connection, String sql, List<Object> params, RowHandler handler) throws SQLException {
        List<Object> values = params == null ? Collections.emptyList() : params;
        return forEach(connection, sql, statement -> TenantRows.bindAll(connection, statement, values, 0), handler);
    }

    /** seperti {@link #forEach(Connection, String, List, RowHandler)}, parameter diikat {@code binder} */
    public static long forEach(Connection connection, String sql, Binder binder, RowHandler handler) throws SQLException {
        boolean auto = connection.getAutoCommit();
        if (auto) connection.setAutoCommit(false);
        long rows = 0;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            statement.setFetchSize(FETCH);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    handler.row(result);
                    rows++;
                }
            }
            if (auto) connection.commit();
        } catch (SQLException e) {
            rollback(connection, auto);
            throw e;
        } catch (RuntimeException e) {
            rollback(connection, auto);
            throw e;
        } catch (Exception e) {
            rollback(connection, auto);
            throw new IllegalStateException(e.getMessage(), e);
        } finally {
            if (auto) connection.setAutoCommit(true);
        }
        return rows;
    }

    private static void rollback(Connection connection, boolean auto) {
        if (!auto) return;
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // ** error asli lebih penting
        }
    }
}
