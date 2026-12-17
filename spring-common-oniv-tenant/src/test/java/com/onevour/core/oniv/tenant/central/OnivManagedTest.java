package com.onevour.core.oniv.tenant.central;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Company dan site hanya dibuat, dihapus dan diganti namanya di admin Oniv Account. */
class OnivManagedTest {

    @Test
    void shouldTreatMissingCaseOrEdgeSpaceDifferenceAsUnchanged() {
        assertThat(OnivManaged.changed(null, "SANITAS HO")).isFalse();
        assertThat(OnivManaged.changed(" sanitas ho ", "SANITAS HO")).isFalse();
        assertThat(OnivManaged.changed("SANITAS PUSAT", "SANITAS HO")).isTrue();
        assertThat(OnivManaged.changed("SANITAS", null)).isTrue();
    }

    @Test
    void shouldCompareOtherValuesExactly() {
        assertThat(OnivManaged.changed((Object) null, Boolean.TRUE)).isFalse();
        assertThat(OnivManaged.changed(Boolean.TRUE, Boolean.TRUE)).isFalse();
        assertThat(OnivManaged.changed(Boolean.FALSE, Boolean.TRUE)).isTrue();
        assertThat(OnivManaged.changed((Object) " sanitas ", "SANITAS")).isFalse();
    }

    @Test
    void shouldBuildTheSameMessagesForEveryApp() {
        assertThat(OnivManaged.changedMessage("Nama site")).isEqualTo("Nama site diubah di admin Oniv Account");
        assertThat(OnivManaged.createMessage("Site")).isEqualTo("Site baru dibuat di admin Oniv Account");
        assertThat(OnivManaged.deleteMessage("Perusahaan")).isEqualTo("Perusahaan dihapus atau dinonaktifkan di admin Oniv Account");
        assertThat(OnivManaged.CODE).isEqualTo("ONIV_MANAGED");
    }

    @Test
    void shouldCleanNameFromOniv() {
        assertThat(OnivManaged.name(null, 10)).isNull();
        assertThat(OnivManaged.name("   ", 10)).isNull();
        assertThat(OnivManaged.name("  SANITAS HO ", 70)).isEqualTo("SANITAS HO");
        assertThat(OnivManaged.name("ABCDEFGHIJKL", 10)).isEqualTo("ABCDEFGHIJ");
    }
}
