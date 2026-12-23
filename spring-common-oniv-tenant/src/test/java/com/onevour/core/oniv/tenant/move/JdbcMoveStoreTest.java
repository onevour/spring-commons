package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.Engine;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** tabel pindah DB di H2: tabel 2.5.0 ditambah kolom online, progres per tabel, ganti tahap bersyarat */
class JdbcMoveStoreTest {

    private final DatabasePlacement source = new DatabasePlacement("n1", "csa_shared", Engine.MARIADB, "h1", 3306, null);
    private final DatabasePlacement target = new DatabasePlacement("n2", "csa_4_a", Engine.MARIADB, "h2", 3306, null);

    private static JdbcDataSource database() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return db;
    }

    @Test
    void shouldUpgradeTableFrom250AndKeepOnlineProgress() {
        // Arrange: tabel versi 2.5.0 dengan satu catatan lama
        JdbcDataSource db = database();
        JdbcTemplate jdbc = new JdbcTemplate(db);
        jdbc.execute(JdbcMoveStore.DDL);
        jdbc.update("INSERT INTO oniv_tenant_move VALUES ('4-B', 'DONE', 'MARIADB', 'n1', 'csa_shared', 'h1', 3306, 'SHARED', "
                + "'n2', 'csa_4_b', 'h2', 3306, 'DEDICATED', NULL, 5)");

        // Act
        JdbcMoveStore store = new JdbcMoveStore(db);
        new JdbcMoveStore(db);
        MoveRecord record = MoveRecord.startOnline("4-A", source, target, 10);
        store.save(record);
        record.setRowsCopied(99);
        record.setSynced(true);
        record.setRounds(3);
        store.progress(record);
        boolean moved = store.transition("4-A", MoveStage.SYNCING, MoveStage.CUTOVER, 20);
        boolean again = store.transition("4-A", MoveStage.SYNCING, MoveStage.CUTOVER, 30);
        MoveTableProgress orders = MoveTableProgress.of("orders", 0, MoveTableProgress.Mode.KEYSET);
        orders.setLastPk("[\"7\",\"2\"]");
        store.saveTable("4-A", orders);
        orders.setRowsCopied(5);
        store.saveTable("4-A", orders);
        store.saveTable("4-A", MoveTableProgress.of("catalog", 1, MoveTableProgress.Mode.SKIPPED));

        // Assert
        assertThat(store.find("4-B").get().isOnline()).isFalse();
        MoveRecord stored = store.find("4-A").get();
        assertThat(stored.isOnline()).isTrue();
        assertThat(stored.isSynced()).isTrue();
        assertThat(stored.getRowsCopied()).isEqualTo(99);
        assertThat(stored.getRounds()).isEqualTo(3);
        assertThat(stored.getStartedAt()).isEqualTo(10);
        assertThat(stored.getStage()).isEqualTo(MoveStage.CUTOVER);
        assertThat(stored.getCutoverAt()).isEqualTo(20);
        assertThat(moved).isTrue();
        assertThat(again).isFalse();
        assertThat(store.tables("4-A")).extracting(MoveTableProgress::getTableName).containsExactly("orders", "catalog");
        assertThat(store.tables("4-A").get(0).getLastPk()).isEqualTo("[\"7\",\"2\"]");
        assertThat(store.tables("4-A").get(0).getRowsCopied()).isEqualTo(5);
        assertThat(store.tables("4-A").get(1).isDone()).isTrue();
        store.clearTables("4-A");
        assertThat(store.tables("4-A")).isEmpty();
        assertThat(TenantTables.LIBRARY_TABLES).contains(JdbcMoveStore.TABLES, TriggerChangeCapture.LOG,
                com.onevour.core.oniv.tenant.export.ExportStore.TABLE);
    }

    @Test
    void shouldGiveMoveToOneOwnerUntilHeartbeatIsStale() {
        JdbcMoveStore store = new JdbcMoveStore(database());
        store.save(MoveRecord.startOnline("4-A", source, target, 10));

        boolean first = store.claim("4-A", "a", 100, 100 - 120_000);
        boolean second = store.claim("4-A", "b", 150, 150 - 120_000);
        boolean beat = store.heartbeat("4-A", "a", 200);
        boolean stolen = store.claim("4-A", "b", 200 + 120_001, 200 + 1);
        boolean lost = store.heartbeat("4-A", "a", 200 + 120_002);
        store.unclaim("4-A", "a");
        boolean kept = !store.claim("4-A", "a", 200 + 120_003, 200);
        store.unclaim("4-A", "b");
        boolean free = store.claim("4-A", "a", 200 + 120_004, 0);

        assertThat(store.claims()).isTrue();
        assertThat(first).isTrue();
        assertThat(second).isFalse();
        assertThat(beat).isTrue();
        assertThat(stolen).isTrue();
        assertThat(lost).isFalse();
        assertThat(kept).isTrue();
        assertThat(free).isTrue();
    }

    @Test
    void shouldKeepTlsRequiredSoResumedMoveStaysOnTls() {
        // Arrange
        JdbcDataSource db = database();
        JdbcMoveStore store = new JdbcMoveStore(db);
        MoveRecord tls = MoveRecord.start("4-A", source, target, 10);
        tls.setTlsRequired(true);
        MoveRecord plain = MoveRecord.start("4-B", source, target, 10);

        // Act
        store.save(tls);
        store.save(plain);
        tls.setStage(MoveStage.SWITCHING);
        store.save(tls);

        // Assert
        JdbcMoveStore restarted = new JdbcMoveStore(db);
        assertThat(restarted.find("4-A").get().isTlsRequired()).isTrue();
        assertThat(restarted.find("4-B").get().isTlsRequired()).isFalse();
    }
}
