package com.onevour.core.applications.rest.configuration;

import com.onevour.core.applications.rest.annotations.*;
import com.onevour.core.applications.rest.exceptions.RestConfigNotFoundException;
import com.onevour.core.applications.rest.exceptions.RestConfigValidationException;
import com.onevour.core.applications.rest.handler.RestExecutorMethodHandler;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanClassLoaderAware;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.util.Assert;
import org.springframework.util.ClassUtils;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * FactoryBean untuk satu interface {@code RestRepository}.
 * <p>
 * Mengikuti pola Spring Data: yang didaftarkan ke registry hanya <b>nama</b> interface (String).
 * Class baru dimuat saat bean dibuat, lewat classloader milik {@link BeanFactory}
 * ({@link BeanClassLoaderAware}), bukan lewat classloader library. Dengan begitu
 * interface aplikasi tetap ditemukan saat Spring Boot Devtools aktif
 * (RestartClassLoader), dan tipe bean sama dengan tipe yang di-inject ke service.
 * <p>
 * Saat bean dibuat ({@link #afterPropertiesSet()}), atribut {@code key} / {@code url} setiap {@code @Get}, {@code @Post},
 * {@code @Put}, {@code @Patch}, {@code @Delete} yang memakai placeholder {@code ${...}} di-resolve lewat
 * {@link Environment#resolveRequiredPlaceholders(String)}. Kunci yang tidak ada membuat startup gagal dengan pesan
 * yang menyebut interface, method, atribut dan kuncinya; {@code ${kunci:default}} tetap boleh. Nilai tanpa placeholder
 * (url hardcode, {@code D{...}}, kunci database) dipakai apa adanya. Cek ini selalu jalan, tidak ikut
 * {@code spring-common.rest.validate-on-startup} (yang mengatur validasi lengkap termasuk kunci database).
 */
public class RestRepositoryFactoryBean implements FactoryBean<Object>, BeanClassLoaderAware, BeanFactoryAware, EnvironmentAware, InitializingBean {

    private final String repositoryInterfaceName;

    private ClassLoader classLoader = ClassUtils.getDefaultClassLoader();

    private ConfigurableListableBeanFactory beanFactory;

    private Environment environment;

    private Class<?> repositoryInterface;

    private Object proxy;

    public RestRepositoryFactoryBean(String repositoryInterfaceName) {
        Assert.hasText(repositoryInterfaceName, "repository interface name cannot be empty");
        this.repositoryInterfaceName = repositoryInterfaceName;
    }

    @Override
    public void setBeanClassLoader(ClassLoader classLoader) {
        this.classLoader = classLoader;
    }

    @Override
    public void setBeanFactory(BeanFactory beanFactory) throws BeansException {
        Assert.isInstanceOf(ConfigurableListableBeanFactory.class, beanFactory,
                "RestRepositoryFactoryBean requires a ConfigurableListableBeanFactory");
        this.beanFactory = (ConfigurableListableBeanFactory) beanFactory;
    }

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    /** placeholder {@code ${...}} yang kuncinya tidak ada: gagal sekarang (startup), bukan saat method dipanggil */
    @Override
    public void afterPropertiesSet() {
        Environment env = Objects.nonNull(environment) ? environment : beanFactory.getBeanProvider(Environment.class).getIfAvailable();
        if (Objects.isNull(env)) return;
        Class<?> type = repositoryInterface();
        List<String> problems = new ArrayList<>();
        for (Method method : type.getMethods()) {
            String[] attributes = attributes(method);
            if (Objects.isNull(attributes)) continue;
            String where = type.getName() + "#" + method.getName() + "() @" + attributes[0];
            check(env, where, "key", attributes[1], problems);
            check(env, where, "url", attributes[2], problems);
        }
        if (!problems.isEmpty()) {
            throw new RestConfigValidationException(problems);
        }
    }

    private static void check(Environment env, String where, String attribute, String value, List<String> problems) {
        if (!RestConfigValueResolver.hasPlaceholder(value)) return;
        try {
            RestConfigValueResolver.resolveRequired(env, value);
        } catch (RestConfigNotFoundException e) {
            problems.add(where + " attribute '" + attribute + "': " + e.getMessage());
        }
    }

    /** {nama anotasi, key, url}, atau null bila method bukan endpoint */
    private static String[] attributes(Method method) {
        Get get = method.getAnnotation(Get.class);
        if (Objects.nonNull(get)) return new String[]{"Get", get.key(), get.url()};
        Post post = method.getAnnotation(Post.class);
        if (Objects.nonNull(post)) return new String[]{"Post", post.key(), post.url()};
        Put put = method.getAnnotation(Put.class);
        if (Objects.nonNull(put)) return new String[]{"Put", put.key(), put.url()};
        Patch patch = method.getAnnotation(Patch.class);
        if (Objects.nonNull(patch)) return new String[]{"Patch", patch.key(), patch.url()};
        Delete delete = method.getAnnotation(Delete.class);
        if (Objects.nonNull(delete)) return new String[]{"Delete", delete.key(), delete.url()};
        return null;
    }

    @Override
    public synchronized Object getObject() {
        if (proxy == null) {
            Class<?> type = repositoryInterface();
            ProxyFactory proxyFactory = new ProxyFactory();
            proxyFactory.addInterface(type);
            proxyFactory.addAdvice(new RestExecutorMethodHandler(beanFactory));
            // proxy dibuat di classloader context, sama dengan tempat interface dimuat
            proxy = proxyFactory.getProxy(classLoader);
        }
        return proxy;
    }

    @Override
    public Class<?> getObjectType() {
        try {
            return repositoryInterface();
        } catch (IllegalStateException e) {
            // tipe belum bisa ditentukan (mis. dipanggil terlalu awal); Spring akan mencoba lagi nanti
            return null;
        }
    }

    @Override
    public boolean isSingleton() {
        return true;
    }

    public String getRepositoryInterfaceName() {
        return repositoryInterfaceName;
    }

    private synchronized Class<?> repositoryInterface() {
        if (repositoryInterface == null) {
            try {
                Class<?> type = ClassUtils.forName(repositoryInterfaceName, classLoader);
                Assert.isTrue(type.isInterface(), "RestRepository " + repositoryInterfaceName + " must be an interface");
                repositoryInterface = type;
            } catch (ClassNotFoundException | LinkageError e) {
                throw new IllegalStateException("cannot load RestRepository interface " + repositoryInterfaceName
                        + " with classloader " + classLoader, e);
            }
        }
        return repositoryInterface;
    }
}
