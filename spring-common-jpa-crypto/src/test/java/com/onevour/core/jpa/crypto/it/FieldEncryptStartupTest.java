package com.onevour.core.jpa.crypto.it;

import com.onevour.core.jpa.crypto.FieldEncryptor;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FieldEncryptStartupTest {

    static SpringApplicationBuilder app(String db, String... props) {
        return new SpringApplicationBuilder(TestApp.class)
                .properties("spring.datasource.url=jdbc:h2:mem:" + db + ";DB_CLOSE_DELAY=-1",
                        "spring.jpa.hibernate.ddl-auto=create-drop", "spring.main.banner-mode=off")
                .properties(props);
    }

    @Test
    void missingKeyFailsStartup() {
        assertThatThrownBy(() -> app("fe_nokey").run().close())
                .hasStackTraceContaining("kunci enkripsi kolom tidak dikonfigurasi")
                .hasStackTraceContaining("Person");
    }

    @Test
    void invalidKeyFailsStartupWithoutValue() {
        assertThatThrownBy(() -> app("fe_badkey", "spring-common.jpa.crypto.key=bukan-base64!!").run().close())
                .hasStackTraceContaining("bukan base64")
                .satisfies(e -> assertThat(stack(e)).doesNotContain("bukan-base64!!"));
    }

    @Test
    void keyPropertyIsEnough() {
        try (ConfigurableApplicationContext ctx = app("fe_key", "spring-common.jpa.crypto.key=" + TestApp.KEY_B64).run()) {
            assertThat(ctx.getBean(FieldEncryptor.class).configured()).isTrue();
        }
    }

    @Test
    void requireEnhancementRejectsPlainEntity() {
        assertThatThrownBy(() -> app("fe_req", "spring-common.jpa.crypto.key=" + TestApp.KEY_B64,
                "spring-common.jpa.crypto.require-enhancement=true").run().close())
                .hasStackTraceContaining("FieldEncryptEnhancer")
                .hasStackTraceContaining("PlainPerson");
    }

    static String stack(Throwable e) {
        java.io.StringWriter w = new java.io.StringWriter();
        e.printStackTrace(new java.io.PrintWriter(w));
        return w.toString();
    }
}
