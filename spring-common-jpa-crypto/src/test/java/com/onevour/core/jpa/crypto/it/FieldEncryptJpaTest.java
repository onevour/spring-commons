package com.onevour.core.jpa.crypto.it;

import com.onevour.core.jpa.crypto.FieldContext;
import com.onevour.core.jpa.crypto.FieldEncryptException;
import com.onevour.core.jpa.crypto.FieldEncryptor;
import com.onevour.core.jpa.crypto.runtime.FieldEncryptEnhanced;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import javax.persistence.EntityManager;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "test.spy=true",
        "spring.datasource.url=jdbc:h2:mem:fe_main;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class FieldEncryptJpaTest {

    static final String NIK = "3201010101010001";
    static final String NPWP = "12.345.678.9-012.000";

    @Autowired
    EntityManager em;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    TestApp.SpyResolver spy;
    @Autowired
    FieldEncryptor encryptor;

    <T> T inTx(Supplier<T> work) {
        return tx.execute(s -> work.get());
    }

    void inTx(Runnable work) {
        tx.executeWithoutResult(s -> work.run());
    }

    Long newPerson(String nik, String npwp) {
        return inTx(() -> {
            Person p = new Person("Budi", nik, npwp);
            em.persist(p);
            return p.getId();
        });
    }

    Map<String, Object> row(Long id) {
        return jdbc.queryForMap("select name, nik_ktp, nik_hash, npwp from fe_person where id = ?", id);
    }

    static String rawField(Object entity, String name) throws Exception {
        Field f = entity.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (String) f.get(entity);
    }

    @BeforeEach
    void reset() {
        spy.decrypts.set(0);
    }

    @Test
    void entitiesAreEnhancedExceptPlain() {
        assertThat(FieldEncryptEnhanced.class).isAssignableFrom(Person.class);
        assertThat(FieldEncryptEnhanced.class).isAssignableFrom(SeqDoc.class);
        assertThat(FieldEncryptEnhanced.class.isAssignableFrom(PlainPerson.class)).isFalse();
    }

    @Test
    void columnHoldsCiphertextAndRoundTrips() {
        Long id = newPerson(NIK, NPWP);
        Map<String, Object> r = row(id);
        assertThat((String) r.get("nik_ktp")).startsWith("enc:v2:").doesNotContain(NIK);
        assertThat((String) r.get("npwp")).startsWith("enc:v2:").doesNotContain(NPWP);
        assertThat(r.values().toString()).doesNotContain(NIK).doesNotContain(NPWP);
        // nama kolom fisik (snake_case) masuk ke konteks
        assertThat(encryptor.decryptUnchecked((String) r.get("nik_ktp"))).isEqualTo(NIK);

        inTx(() -> {
            Person p = em.find(Person.class, id);
            assertThat(p.getNik()).isEqualTo(NIK);
            assertThat(p.getNpwp()).isEqualTo(NPWP);
        });
    }

    @Test
    void entityKeepsPlaintextAfterFlush() throws Exception {
        Person p = new Person("Ani", NIK, NPWP);
        inTx(() -> em.persist(p));
        assertThat(p.getNik()).isEqualTo(NIK);
        assertThat(p.getNpwp()).isEqualTo(NPWP);
        assertThat(rawField(p, "nik")).startsWith("enc:v2:");
        assertThat(spy.decrypts.get()).isZero();   // dari cache hasil flush
    }

    @Test
    void decryptIsLazyAndCached() throws Exception {
        Long id = newPerson(NIK, NPWP);
        inTx(() -> {
            Person p = em.find(Person.class, id);
            assertThat(spy.decrypts.get()).as("tidak ada dekripsi saat load").isZero();
            try {
                assertThat(rawField(p, "nik")).startsWith("enc:v2:");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            assertThat(p.getName()).isEqualTo("Budi");
            assertThat(spy.decrypts.get()).isZero();
            assertThat(p.getNik()).isEqualTo(NIK);     // getter Lombok
            assertThat(spy.decrypts.get()).isEqualTo(1);
            assertThat(p.getNik()).isEqualTo(NIK);
            assertThat(spy.decrypts.get()).as("cache").isEqualTo(1);
            assertThat(p.getNpwp()).isEqualTo(NPWP);
            assertThat(spy.decrypts.get()).isEqualTo(2);
        });
    }

    @Test
    void toStringDecrypts() {
        Long id = newPerson(NIK, NPWP);
        inTx(() -> {
            Person p = em.find(Person.class, id);
            assertThat(p.toString()).contains(NIK);    // didokumentasikan: hindari @ToString pada field rahasia
            assertThat(spy.decrypts.get()).isEqualTo(2);
        });
    }

    @Test
    void unchangedValuesAreNotReEncrypted() {
        Long id = newPerson(NIK, NPWP);
        Map<String, Object> before = row(id);
        inTx(() -> {
            Person p = em.find(Person.class, id);
            p.getNik();
            p.setName("Budi Baru");
            p.setNpwp(NPWP);   // nilai sama: ciphertext dipertahankan
        });
        Map<String, Object> after = row(id);
        assertThat(after.get("name")).isEqualTo("Budi Baru");
        assertThat(after.get("nik_ktp")).isEqualTo(before.get("nik_ktp"));
        assertThat(after.get("npwp")).isEqualTo(before.get("npwp"));
        assertThat(after.get("nik_hash")).isEqualTo(before.get("nik_hash"));
    }

    @Test
    void settingSameValueDoesNotMakeEntityDirty() {
        Long id = newPerson(NIK, NPWP);
        Map<String, Object> before = row(id);
        inTx(() -> {
            Person p = em.find(Person.class, id);
            p.setNik(p.getNik());
            p.setNpwp(NPWP);
        });
        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    void dirtyCheckingEncryptsNewValueAndBindsRow() {
        Long id = newPerson(NIK, NPWP);
        Map<String, Object> before = row(id);
        inTx(() -> {
            Person p = em.find(Person.class, id);
            p.setNik("3201999999990009");
            assertThat(p.getNik()).isEqualTo("3201999999990009");
            em.flush();
            assertThat(p.getNik()).isEqualTo("3201999999990009");
        });
        Map<String, Object> after = row(id);
        assertThat(after.get("nik_ktp")).isNotEqualTo(before.get("nik_ktp"));
        assertThat((String) after.get("nik_ktp")).startsWith("enc:v2:");
        assertThat(after.get("npwp")).isEqualTo(before.get("npwp"));
        assertThat(after.get("nik_hash")).isNotEqualTo(before.get("nik_hash"));
        inTx(() -> assertThat(em.find(Person.class, id).getNik()).isEqualTo("3201999999990009"));

        // nilai hasil UPDATE terikat id baris: dipindah ke baris lain = gagal
        Long other = newPerson("x", null);
        jdbc.update("update fe_person set nik_ktp = ? where id = ?", after.get("nik_ktp"), other);
        inTx(() -> assertThatThrownBy(() -> em.find(Person.class, other).getNik())
                .isInstanceOf(FieldEncryptException.class).hasMessageContaining("baris lain"));
    }

    @Test
    void blindIndexLookup() {
        String nik = "3201BLIND" + System.nanoTime();   // unik: database dipakai bersama test lain
        Long id = newPerson(nik, NPWP);
        String hash = (String) row(id).get("nik_hash");
        FieldContext ctx = new FieldContext(Person.class, "nik", "fe_person", "nik_ktp", "");
        assertThat(hash).hasSize(64).isEqualTo(encryptor.blindIndex(ctx, "  " + nik.toLowerCase() + " "));
        Long found = inTx(() -> em.createQuery("select p.id from Person p where p.nikHash = :h", Long.class)
                .setParameter("h", encryptor.blindIndex(ctx, nik)).getSingleResult());
        assertThat(found).isEqualTo(id);
    }

    @Test
    void nullStaysNull() {
        Long id = newPerson(NIK, null);
        assertThat(row(id).get("npwp")).isNull();
        inTx(() -> assertThat(em.find(Person.class, id).getNpwp()).isNull());
        inTx(() -> em.find(Person.class, id).setNik(null));
        Map<String, Object> r = row(id);
        assertThat(r.get("nik_ktp")).isNull();
        assertThat(r.get("nik_hash")).isNull();
    }

    @Test
    void ciphertextOfOtherColumnFails() {
        Long id = newPerson(NIK, NPWP);
        jdbc.update("update fe_person set npwp = nik_ktp where id = ?", id);
        inTx(() -> assertThatThrownBy(() -> em.find(Person.class, id).getNpwp())
                .isInstanceOf(FieldEncryptException.class).hasMessageContaining("bukan milik kolom"));
    }

    @Test
    void sequenceIdBindsAtInsert() {
        Long a = inTx(() -> {
            SeqDoc d = new SeqDoc();
            d.setSecretNote("rahasia A");
            em.persist(d);
            return d.getId();
        });
        Long b = inTx(() -> {
            SeqDoc d = new SeqDoc();
            d.setSecretNote("rahasia B");
            em.persist(d);
            return d.getId();
        });
        inTx(() -> assertThat(em.find(SeqDoc.class, a).getSecretNote()).isEqualTo("rahasia A"));
        jdbc.update("update fe_seq_doc set secret_note = (select secret_note from fe_seq_doc where id = ?) where id = ?", a, b);
        inTx(() -> assertThatThrownBy(() -> em.find(SeqDoc.class, b).getSecretNote())
                .isInstanceOf(FieldEncryptException.class));
    }

    @Test
    void tamperedCiphertextFails() {
        Long id = newPerson(NIK, NPWP);
        String c = (String) row(id).get("nik_ktp");
        // karakter di tengah tag (bukan di grup base64 terakhir: bit padding tidak diperiksa decoder)
        int at = c.length() - 10;
        String tampered = c.substring(0, at) + (c.charAt(at) == 'A' ? 'B' : 'A') + c.substring(at + 1);
        jdbc.update("update fe_person set nik_ktp = ? where id = ?", tampered, id);
        inTx(() -> assertThatThrownBy(() -> em.find(Person.class, id).getNik()).isInstanceOf(FieldEncryptException.class));
    }

    @Test
    void legacyFormatIsReadAndKeptUntilChanged() {
        Long id = newPerson(NIK, NPWP);
        String v0 = TestApp.v0("lama-123");
        jdbc.update("update fe_person set nik_ktp = ?, npwp = ? where id = ?", v0, "teks-biasa-lama", id);
        inTx(() -> {
            Person p = em.find(Person.class, id);
            assertThat(p.getNik()).isEqualTo("lama-123");
            assertThat(p.getNpwp()).isEqualTo("teks-biasa-lama");
            p.setName("ganti nama saja");
        });
        Map<String, Object> r = row(id);
        assertThat(r.get("nik_ktp")).as("format lama tidak ditulis ulang").isEqualTo(v0);
        assertThat((String) r.get("npwp")).as("teks biasa lama dienkripsi saat baris di-update").startsWith("enc:v2:");
        inTx(() -> em.find(Person.class, id).setNik("baru-456"));
        assertThat((String) row(id).get("nik_ktp")).startsWith("enc:v2:");
        inTx(() -> assertThat(em.find(Person.class, id).getNik()).isEqualTo("baru-456"));
    }

    @Test
    void unknownPrefixFails() {
        Long id = newPerson(NIK, NPWP);
        jdbc.update("update fe_person set nik_ktp = 'enc:v9:abc' where id = ?", id);
        inTx(() -> assertThatThrownBy(() -> em.find(Person.class, id).getNik())
                .isInstanceOf(FieldEncryptException.class).hasMessageContaining("tidak dikenal"));
    }

    @Test
    void nonEnhancedEntityIsDecryptedEagerly() throws Exception {
        Long id = inTx(() -> {
            PlainPerson p = new PlainPerson();
            p.setName("Citra");
            p.setNik(NIK);
            em.persist(p);
            return p.getId();
        });
        String cipher = jdbc.queryForObject("select nik from fe_plain_person where id = ?", String.class, id);
        assertThat(cipher).startsWith("enc:v2:");
        PlainPerson loaded = inTx(() -> {
            PlainPerson p = em.find(PlainPerson.class, id);
            assertThat(spy.decrypts.get()).as("eager: didekripsi saat load").isEqualTo(1);
            return p;
        });
        assertThat(rawField(loaded, "nik")).isEqualTo(NIK);
        // tanpa perubahan: tidak ada UPDATE (loaded state = plaintext)
        inTx(() -> em.find(PlainPerson.class, id).getNik());
        assertThat(jdbc.queryForObject("select nik from fe_plain_person where id = ?", String.class, id)).isEqualTo(cipher);
        inTx(() -> em.find(PlainPerson.class, id).setNik("baru"));
        inTx(() -> assertThat(em.find(PlainPerson.class, id).getNik()).isEqualTo("baru"));
    }

    @Test
    void newEntityWithoutSessionReturnsWrittenValue() {
        Person p = new Person("Tanpa JPA", NIK, NPWP);
        assertThat(p.getNik()).isEqualTo(NIK);
        p.setNik("lain");
        assertThat(p.getNik()).isEqualTo("lain");
        assertThat(spy.decrypts.get()).isZero();
    }

    @Test
    void settingSameValueWithoutReadingKeepsCiphertext() {
        Long id = newPerson(NIK, NPWP);
        Map<String, Object> before = row(id);
        inTx(() -> {
            Person p = em.find(Person.class, id);
            p.setNik(NIK);   // belum pernah dibaca
        });
        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    void valueSetByReflectionIsStillEncrypted() throws Exception {
        Long id = newPerson(NIK, NPWP);
        inTx(() -> {
            Person p = em.find(Person.class, id);
            try {
                Field f = Person.class.getDeclaredField("npwp");
                f.setAccessible(true);
                f.set(p, "enc:bukan-ciphertext");   // melewati accessor hasil enhancement
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        });
        String raw = (String) row(id).get("npwp");
        assertThat(raw).startsWith("enc:v2:").doesNotContain("bukan-ciphertext");
        inTx(() -> assertThat(em.find(Person.class, id).getNpwp()).isEqualTo("enc:bukan-ciphertext"));
    }

    @Test
    void nonEnhancedEntityEncryptsValueThatLooksLikeCiphertext() {
        Long id = inTx(() -> {
            PlainPerson p = new PlainPerson();
            p.setName("Dedi");
            p.setNik("enc:v2:palsu");
            em.persist(p);
            return p.getId();
        });
        String raw = jdbc.queryForObject("select nik from fe_plain_person where id = ?", String.class, id);
        assertThat(raw).startsWith("enc:v2:").isNotEqualTo("enc:v2:palsu");
        inTx(() -> assertThat(em.find(PlainPerson.class, id).getNik()).isEqualTo("enc:v2:palsu"));
    }
}
