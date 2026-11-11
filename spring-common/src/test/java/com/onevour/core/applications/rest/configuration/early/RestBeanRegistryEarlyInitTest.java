package com.onevour.core.applications.rest.configuration.early;

import com.onevour.core.applications.rest.annotations.Get;
import com.onevour.core.applications.rest.configuration.RestBeanRegistry;
import com.onevour.core.applications.rest.configuration.RestRepositoryFactoryBean;
import com.onevour.core.applications.rest.repository.RestRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RestBeanRegistry adalah BeanDefinitionRegistryPostProcessor yang dibuat sebelum class @Configuration di-enhance.
 * Context minimal (auto-configuration library aktif) tidak boleh mencatat "Cannot enhance @Configuration bean
 * definition" untuk RestBeanRegistry, dan RestRepository tetap terdaftar.
 */
@ExtendWith(OutputCaptureExtension.class)
class RestBeanRegistryEarlyInitTest {

    @SpringBootApplication
    static class App {
    }

    public interface PingRestRepository extends RestRepository {
        @Get(url = "http://localhost/ping")
        String ping();
    }

    @Test
    void shouldNotLogCannotEnhanceAndStillRegisterRepositories(CapturedOutput output) {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(App.class)
                .web(WebApplicationType.NONE)
                .properties("spring-common.rest.validate-on-startup=false", "logging.level.org.springframework.context.annotation=DEBUG")
                .run()) {

            assertThat(context.getBeansOfType(RestBeanRegistry.class)).hasSize(1);
            assertThat(context.containsBean("pingRestRepository")).isTrue();
            assertThat(context.getBean("pingRestRepository")).isInstanceOf(PingRestRepository.class);
            assertThat(context.getBean("&pingRestRepository")).isInstanceOf(RestRepositoryFactoryBean.class);
        }
        assertThat(output.getAll()).contains("RestRepository found 1");
        assertThat(output.getAll()).doesNotContain("Cannot enhance @Configuration bean definition");
    }
}
