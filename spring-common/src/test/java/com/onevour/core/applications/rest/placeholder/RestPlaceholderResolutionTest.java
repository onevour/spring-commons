package com.onevour.core.applications.rest.placeholder;

import com.onevour.core.applications.rest.annotations.Get;
import com.onevour.core.applications.rest.annotations.Post;
import com.onevour.core.applications.rest.configuration.RestConfigValueResolver;
import com.onevour.core.applications.rest.exceptions.RestConfigValidationException;
import com.onevour.core.applications.rest.placeholder.missing.PlaceholderMissingApp;
import com.onevour.core.applications.rest.placeholder.ok.PlaceholderOkApp;
import com.onevour.core.applications.rest.placeholder.ok.PlaceholderOkRestRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Aturan placeholder atribut RestRepository: tanpa ${} dipakai apa adanya; dengan ${...} wajib ada di Environment
 * (startup gagal, pesan menyebut interface, atribut dan kunci), ${kunci:default} tetap boleh. Berlaku juga saat
 * spring-common.rest.validate-on-startup=false.
 */
class RestPlaceholderResolutionTest {

    private SpringApplicationBuilder app(Class<?> source, String... properties) {
        return new SpringApplicationBuilder(source).web(WebApplicationType.NONE).logStartupInfo(false).properties(properties);
    }

    private static String baseUrl(ConfigurableApplicationContext ctx, String method, Class<?>... params) throws Exception {
        java.lang.reflect.Method m = PlaceholderOkRestRepository.class.getMethod(method, params);
        RestConfigValueResolver resolver = new RestConfigValueResolver(ctx.getBeanFactory());
        Get get = m.getAnnotation(Get.class);
        if (get != null) return resolver.baseUrl(get.key(), get.url());
        Post post = m.getAnnotation(Post.class);
        return resolver.baseUrl(post.key(), post.url());
    }

    @Test
    void shouldResolvePresentKeyUseDefaultAndKeepLiteral() throws Exception {
        try (ConfigurableApplicationContext ctx = app(PlaceholderOkApp.class, "test.ph.base=http://localhost:1").run()) {
            assertTrue(ctx.getBean(PlaceholderOkRestRepository.class) instanceof PlaceholderOkRestRepository);

            assertEquals("http://localhost:1/present", baseUrl(ctx, "present"));
            assertEquals("http://localhost:2/fallback", baseUrl(ctx, "withDefault", String.class));
            assertEquals("http://localhost:3/raw/{id}", baseUrl(ctx, "literal"));
        }
    }

    @Test
    void shouldFailStartupNamingInterfaceAttributeAndMissingKey() {
        Throwable thrown = assertThrows(Exception.class, () -> app(PlaceholderMissingApp.class, "test.ph.base=http://localhost:1").run());

        RestConfigValidationException ex = root(thrown);
        assertEquals(1, ex.getProblems().size(), ex.getMessage());
        String problem = ex.getProblems().get(0);
        assertTrue(problem.contains("PlaceholderMissingRestRepository#missingPath() @Delete attribute 'url'"), problem);
        assertTrue(problem.contains("property 'test.ph.absent.path' not found"), problem);
        assertTrue(problem.contains("${test.ph.absent.path:default}"), problem);
        assertFalse(ex.getMessage().contains("#present()"), ex.getMessage());
    }

    @Test
    void shouldFailOnMissingKeyEvenWhenValidationIsDisabled() {
        Throwable thrown = assertThrows(Exception.class, () -> app(PlaceholderMissingApp.class,
                "test.ph.base=http://localhost:1", "spring-common.rest.validate-on-startup=false").run());

        assertTrue(root(thrown).getMessage().contains("'test.ph.absent.path'"));
    }

    @Test
    void shouldReportBothAttributesWhenKeyAndUrlAreMissing() {
        Throwable thrown = assertThrows(Exception.class, () -> app(PlaceholderMissingApp.class).run());

        RestConfigValidationException ex = root(thrown);
        assertEquals(3, ex.getProblems().size(), ex.getMessage());
        assertTrue(ex.getMessage().contains("#present() @Get attribute 'key': property 'test.ph.base' not found"), ex.getMessage());
        assertTrue(ex.getMessage().contains("#missingPath() @Delete attribute 'key'"), ex.getMessage());
    }

    private static RestConfigValidationException root(Throwable thrown) {
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (t instanceof RestConfigValidationException) return (RestConfigValidationException) t;
        }
        throw new AssertionError("no RestConfigValidationException in " + thrown, thrown);
    }
}
