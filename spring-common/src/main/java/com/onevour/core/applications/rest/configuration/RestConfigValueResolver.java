package com.onevour.core.applications.rest.configuration;

import com.onevour.core.applications.rest.exceptions.RestConfigNotFoundException;
import com.onevour.core.applications.rest.model.RestConfigBaseKey;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.core.env.Environment;

import java.util.Objects;

/**
 * Me-resolve nilai {@code key} dan {@code url} anotasi RestRepository. Dipakai oleh
 * {@code RestExecutorMethodHandler} saat method dipanggil dan oleh
 * {@link RestRepositoryConfigValidator} saat startup, supaya aturannya satu:
 * <ul>
 *   <li>{@code ${nama.properti}}: dari {@link Environment} (mendukung default {@code ${x:default}}); kunci yang
 *       tidak ada selalu error, juga dicek {@link RestRepositoryFactoryBean} saat bean dibuat;</li>
 *   <li>{@code D{KUNCI}} / {@code d{KUNCI}}: dari bean {@link RestConfigBaseKey};</li>
 *   <li>diawali {@code http}: dipakai apa adanya;</li>
 *   <li>teks lain pada {@code key}: dianggap kunci database; pada {@code url}: dipakai apa adanya.</li>
 * </ul>
 * Nilai yang tidak ditemukan dilempar sebagai {@link RestConfigNotFoundException}.
 */
public class RestConfigValueResolver {

    private final BeanFactory beanFactory;

    public RestConfigValueResolver(BeanFactory beanFactory) {
        this.beanFactory = beanFactory;
    }

    /** {@code key} + {@code url}, sudah di-trim. */
    public String baseUrl(String key, String url) {
        return (nullToEmpty(resolveKey(key)) + nullToEmpty(resolveUrl(url))).trim();
    }

    public String resolveKey(String key) {
        return resolve(key, true);
    }

    public String resolveUrl(String url) {
        return resolve(url, false);
    }

    public String resolve(String value, boolean tryAsKeyDb) {
        if (Objects.isNull(value)) {
            return null;
        }
        String valueTrim = value.trim();
        if (valueTrim.isEmpty()) {
            return valueTrim;
        }
        if (hasPlaceholder(valueTrim)) {
            return resolveRequired(beanFactory.getBean(Environment.class), valueTrim);
        }
        if ((valueTrim.startsWith("D{") || valueTrim.startsWith("d{")) && valueTrim.endsWith("}")) {
            String key = valueTrim.substring(2, valueTrim.length() - 1).trim();
            return fromDatabase(key, valueTrim);
        }
        if (valueTrim.startsWith("http")) {
            return valueTrim;
        }
        if (tryAsKeyDb) {
            return fromDatabase(valueTrim, valueTrim);
        }
        return valueTrim;
    }

    /** nilai yang memakai placeholder (dollar + kurung kurawal): wajib di-resolve dari Environment; tanpa placeholder dipakai apa adanya */
    public static boolean hasPlaceholder(String value) {
        return Objects.nonNull(value) && value.contains("${");
    }

    /**
     * {@code ${...}} lewat {@link Environment#resolveRequiredPlaceholders(String)}: kunci yang tidak ada (dan tanpa
     * default {@code ${kunci:default}}) dilempar sebagai {@link RestConfigNotFoundException} yang menyebut kuncinya.
     */
    public static String resolveRequired(Environment environment, String value) {
        String valueTrim = value.trim();
        try {
            return environment.resolveRequiredPlaceholders(valueTrim).trim();
        } catch (IllegalArgumentException e) {
            String key = missingKey(e);
            String name = Objects.isNull(key) ? valueTrim : "'" + key + "'";
            String hint = Objects.isNull(key) ? "" : ", or use ${" + key + ":default} when it is optional";
            throw new RestConfigNotFoundException("property " + name + " not found in Environment (value '" + valueTrim
                    + "'): add it to application.properties/yml or an environment variable" + hint, e);
        }
    }

    /** Spring: {@code Could not resolve placeholder 'kunci' in value "..."} */
    static String missingKey(IllegalArgumentException e) {
        String message = e.getMessage();
        if (Objects.isNull(message)) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("placeholder '([^']*)'").matcher(message);
        return m.find() ? m.group(1) : null;
    }

    private String fromDatabase(String key, String placeholder) {
        RestConfigBaseKey config = beanFactory.getBeanProvider(RestConfigBaseKey.class).getIfAvailable();
        if (Objects.isNull(config)) {
            throw new RestConfigNotFoundException("database key " + placeholder + " cannot be resolved: no RestConfigBaseKey bean, implement it or use ${...}/http url");
        }
        String value;
        try {
            value = config.getValue(key);
        } catch (RuntimeException e) {
            throw new RestConfigNotFoundException("database key '" + key + "' not found: RestConfigBaseKey threw " + e, e);
        }
        if (Objects.isNull(value) || value.trim().isEmpty()) {
            throw new RestConfigNotFoundException("database key '" + key + "' not found: RestConfigBaseKey returned null/empty");
        }
        return value.trim();
    }

    private static String nullToEmpty(String value) {
        return Objects.isNull(value) ? "" : value;
    }

}
