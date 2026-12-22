package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.dialect.MariaDbDialect;
import com.onevour.core.oniv.tenant.dialect.PostgresDialect;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** SQL trigger penangkap; perilaku di database sungguhan dites OnlineMoveIT */
class TriggerChangeCaptureTest {

    @Test
    void shouldCaptureOnlyDirectTenantColumnFilters() {
        assertThat(TriggerChangeCapture.filter(TenantTable.rows("a", "company_id = ?", 7L)).column).isEqualTo("company_id");
        assertThat(TriggerChangeCapture.filter(TenantTable.rows("a", "\"company_id\" = ANY(?)", Arrays.asList("4", "4-A"))).values)
                .containsExactly("4", "4-A");
        assertThat(TriggerChangeCapture.filter(TenantTable.rows("a", "`site_id` IN (?) AND kind = ?", "S1", "x")).column).isEqualTo("site_id");
        assertThat(TriggerChangeCapture.filter(TenantTable.all("region")).column).isNull();
        // subquery, OR, nilai bukan parameter: tidak bisa dicek trigger
        assertThat(TriggerChangeCapture.filter(TenantTable.rows("a", "batch_id IN (SELECT id FROM batch WHERE company_id = ?)", 7L)))
                .isNull();
        assertThat(TriggerChangeCapture.filter(TenantTable.rows("a", "company_id = ? OR shared = 1", 7L))).isNull();
        assertThat(TriggerChangeCapture.filter(TenantTable.rows("a", "company_id = 7"))).isNull();
    }

    @Test
    void shouldWriteMariaDbTriggersThatCheckNewAndOldRows() {
        TriggerChangeCapture capture = new TriggerChangeCapture(new MariaDbDialect());
        List<String> sql = capture.createTriggers(null, "orders", "oniv_mv_x", "it's", TriggerChangeCapture.filter(
                TenantTable.rows("orders", "company_id = ?", "S0'1\\")), Arrays.asList("doc", "no"));

        assertThat(sql).hasSize(3);
        // ** IF sebelum INSERT .. VALUES: baris tenant lain tidak menyentuh tabel log (tanpa kunci AUTO-INC)
        assertThat(sql.get(0)).contains("AFTER INSERT ON `orders`", "BEGIN IF COALESCE(NEW.`company_id` IN ('S0''1\\\\'), 0) THEN",
                "VALUES ('it''s', 'orders', JSON_ARRAY(NEW.`doc`, NEW.`no`), 'I')").doesNotContain("SELECT");
        assertThat(sql.get(1)).contains("AFTER UPDATE", "COALESCE(OLD.`company_id`",
                "JSON_ARRAY(OLD.`doc`, OLD.`no`) <> JSON_ARRAY(NEW.`doc`, NEW.`no`)");
        assertThat(sql.get(2)).contains("AFTER DELETE", "IF COALESCE(OLD.`company_id`", "'D')");
        assertThat(sql.get(0)).contains("`" + "oniv_mv_x_" + TriggerChangeCapture.hash("orders") + "_i`");
    }

    @Test
    void shouldWritePostgresTriggersWithWhenSoOtherTenantsSkipTheFunction() {
        TriggerChangeCapture capture = new TriggerChangeCapture(new PostgresDialect());
        List<String> sql = capture.createTriggers("public", "orders", "oniv_mv_x", "S001", TriggerChangeCapture.filter(
                TenantTable.rows("orders", "company_id = ?", 7L)), Collections.singletonList("id"));
        String base = "oniv_mv_x_" + TriggerChangeCapture.hash("orders");
        String call = " EXECUTE PROCEDURE \"public\".oniv_tenant_move_log('S001', 'company_id', '[\"7\"]', '[\"id\"]')";

        assertThat(sql).containsExactly(
                "CREATE TRIGGER " + base + "_i AFTER INSERT ON \"orders\" FOR EACH ROW WHEN (NEW.\"company_id\" IN ('7'))" + call,
                "CREATE TRIGGER " + base + "_u AFTER UPDATE ON \"orders\" FOR EACH ROW WHEN (NEW.\"company_id\" IN ('7') OR "
                        + "OLD.\"company_id\" IN ('7'))" + call,
                "CREATE TRIGGER " + base + "_d AFTER DELETE ON \"orders\" FOR EACH ROW WHEN (OLD.\"company_id\" IN ('7'))" + call);
        assertThat(TriggerChangeCapture.postgresFunction("public")).contains("to_jsonb(NEW)", "to_jsonb(OLD)",
                "IS DISTINCT FROM", "\"public\".oniv_tenant_move_change");
        assertThat(TriggerChangeCapture.triggerName("S001")).matches("oniv_mv_[0-9a-f]{8}");
        assertThat(TriggerChangeCapture.parse("[7, \"a\", 1.50]")).containsExactly(7L, "a", new java.math.BigDecimal("1.50"));
    }
}
