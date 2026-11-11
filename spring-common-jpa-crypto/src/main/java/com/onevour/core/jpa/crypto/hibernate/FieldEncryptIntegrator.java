package com.onevour.core.jpa.crypto.hibernate;

import com.onevour.core.jpa.crypto.FieldContext;
import com.onevour.core.jpa.crypto.FieldEncrypt;
import com.onevour.core.jpa.crypto.FieldEncryptException;
import com.onevour.core.jpa.crypto.FieldEncryptor;
import com.onevour.core.jpa.crypto.runtime.EntityMeta;
import com.onevour.core.jpa.crypto.runtime.FieldEncryptEngine;
import com.onevour.core.jpa.crypto.runtime.FieldMeta;
import org.hibernate.boot.Metadata;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.spi.EventType;
import org.hibernate.integrator.spi.Integrator;
import org.hibernate.mapping.Column;
import org.hibernate.mapping.PersistentClass;
import org.hibernate.mapping.Property;
import org.hibernate.mapping.Selectable;
import org.hibernate.mapping.SimpleValue;
import org.hibernate.mapping.Value;
import org.hibernate.property.access.spi.Getter;
import org.hibernate.property.access.spi.GetterFieldImpl;
import org.hibernate.service.spi.SessionFactoryServiceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Memindai entity ber-{@code @FieldEncrypt} saat session factory dibuat, memvalidasi mapping, lalu mendaftarkan
 * {@link FieldEncryptListener}. Startup gagal bila ada field {@code @FieldEncrypt} tetapi kunci tidak dikonfigurasi,
 * bila mapping tidak didukung, atau (dengan {@code requireEnhancement}) bila class entity belum di-enhance.
 */
public class FieldEncryptIntegrator implements Integrator {

    private static final Logger log = LoggerFactory.getLogger(FieldEncryptIntegrator.class);
    private static final String HIBERNATE_ENHANCED = "org.hibernate.engine.spi.PersistentAttributeInterceptable";

    private final Supplier<FieldEncryptor> encryptor;
    private final boolean requireEnhancement;

    public FieldEncryptIntegrator(Supplier<FieldEncryptor> encryptor, boolean requireEnhancement) {
        this.encryptor = encryptor;
        this.requireEnhancement = requireEnhancement;
    }

    @Override
    public void integrate(Metadata metadata, SessionFactoryImplementor sessionFactory,
                          SessionFactoryServiceRegistry serviceRegistry) {
        Map<Class<?>, EntityMeta> entities = scan(metadata);
        if (entities.isEmpty()) return;
        FieldEncryptor enc = encryptor.get();
        if (enc == null || !enc.configured()) {
            throw new FieldEncryptException("@FieldEncrypt dipakai di " + names(entities)
                    + " tetapi kunci enkripsi kolom tidak dikonfigurasi (spring-common.jpa.crypto.key atau bean FieldKeyResolver)");
        }
        List<String> plain = new ArrayList<>();
        for (EntityMeta m : entities.values()) if (!m.enhanced()) plain.add(m.entityClass().getName());
        if (!plain.isEmpty()) {
            if (requireEnhancement) {
                throw new FieldEncryptException("entity belum diproses FieldEncryptEnhancer: " + plain
                        + " (spring-common.jpa.crypto.require-enhancement=true)");
            }
            log.warn("entity belum diproses FieldEncryptEnhancer, field @FieldEncrypt didekripsi langsung saat load: {}", plain);
        }
        FieldEncryptListener listener = new FieldEncryptListener(new FieldEncryptEngine(enc, entities));
        EventListenerRegistry registry = serviceRegistry.getService(EventListenerRegistry.class);
        registry.appendListeners(EventType.PRE_INSERT, listener);
        registry.appendListeners(EventType.PRE_UPDATE, listener);
        registry.appendListeners(EventType.POST_INSERT, listener);
        registry.appendListeners(EventType.POST_UPDATE, listener);
        registry.appendListeners(EventType.POST_LOAD, listener);
        log.info("@FieldEncrypt aktif untuk {} entity", entities.size());
    }

    @Override
    public void disintegrate(SessionFactoryImplementor sessionFactory, SessionFactoryServiceRegistry serviceRegistry) {
    }

    private static String names(Map<Class<?>, EntityMeta> entities) {
        List<String> n = new ArrayList<>();
        for (Class<?> c : entities.keySet()) n.add(c.getSimpleName());
        return n.toString();
    }

    // ------------------------------------------------------------------------------------------------- scan

    static Map<Class<?>, EntityMeta> scan(Metadata metadata) {
        Map<Class<?>, EntityMeta> result = new LinkedHashMap<>();
        for (PersistentClass pc : metadata.getEntityBindings()) {
            Class<?> type = pc.getMappedClass();
            if (type == null) continue;
            List<FieldMeta> fields = new ArrayList<>();
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    FieldEncrypt a = f.getAnnotation(FieldEncrypt.class);
                    if (a != null) fields.add(field(pc, type, f, a));
                }
            }
            if (fields.isEmpty()) continue;
            if (isHibernateEnhanced(type)) {
                throw new FieldEncryptException(type.getName() + ": @FieldEncrypt tidak didukung bersama bytecode "
                        + "enhancement Hibernate (hibernate-enhance-maven/gradle-plugin)");
            }
            result.put(type, new EntityMeta(type, idField(pc, type), fields));
        }
        return result;
    }

    private static FieldMeta field(PersistentClass pc, Class<?> type, Field f, FieldEncrypt a) {
        String where = type.getSimpleName() + "." + f.getName();
        if (f.getType() != String.class) throw new FieldEncryptException(where + ": @FieldEncrypt hanya untuk String");
        Property p = property(pc, f.getName(), where);
        Column col = column(p.getValue(), where);
        String table = ((SimpleValue) p.getValue()).getTable().getName();
        FieldContext ctx = new FieldContext(type, f.getName(), lower(table), lower(col.getName()), a.scope());
        String blind = a.blindIndex().isEmpty() ? null : a.blindIndex();
        Field blindField = null;
        if (blind != null) {
            property(pc, blind, where + " blindIndex");
            blindField = javaField(type, blind);
            if (blindField == null || blindField.getType() != String.class) {
                throw new FieldEncryptException(where + ": blindIndex '" + blind + "' harus field String yang dipetakan");
            }
            if (blindField.isAnnotationPresent(FieldEncrypt.class)) {
                throw new FieldEncryptException(where + ": blindIndex '" + blind + "' tidak boleh @FieldEncrypt");
            }
        }
        return new FieldMeta(f.getName(), f, ctx, a.bindRow(), isEnhanced(f), blind, blindField);
    }

    private static Property property(PersistentClass pc, String name, String where) {
        Property p;
        try {
            p = pc.getProperty(name);
        } catch (RuntimeException e) {
            throw new FieldEncryptException(where + ": '" + name + "' bukan property yang dipetakan (@Transient?)", e);
        }
        Getter getter = p.getGetter(pc.getMappedClass());
        if (!(getter instanceof GetterFieldImpl)) {
            throw new FieldEncryptException(where + ": @FieldEncrypt butuh field access (anotasi @Id di field, atau @Access(FIELD))");
        }
        return p;
    }

    private static Column column(Value value, String where) {
        Iterator<Selectable> it = value.getColumnIterator();
        Selectable s = it.hasNext() ? it.next() : null;
        if (!(s instanceof Column) || it.hasNext()) throw new FieldEncryptException(where + ": harus tepat satu kolom");
        return (Column) s;
    }

    /** identifier tipe dasar (Long / String / UUID ...) untuk ikatan baris; komposit = tidak diikat */
    private static Field idField(PersistentClass pc, Class<?> type) {
        Property id = pc.getIdentifierProperty();
        if (id == null || id.getValue().getType().isComponentType()) return null;
        return javaField(type, id.getName());
    }

    private static Field javaField(Class<?> type, String name) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignore) {
                // superclass
            }
        }
        return null;
    }

    /** class pendeklarasi field punya accessor hasil FieldEncryptEnhancer */
    static boolean isEnhanced(Field f) {
        for (Method m : f.getDeclaringClass().getDeclaredMethods()) {
            if (m.getName().equals("$$_fe_read_" + f.getName())) return true;
        }
        return false;
    }

    private static boolean isHibernateEnhanced(Class<?> type) {
        for (Class<?> i : type.getInterfaces()) if (i.getName().equals(HIBERNATE_ENHANCED)) return true;
        Class<?> s = type.getSuperclass();
        return s != null && s != Object.class && isHibernateEnhanced(s);
    }

    private static String lower(String name) {
        String n = name.startsWith("`") || name.startsWith("\"") ? name.substring(1, name.length() - 1) : name;
        return n.toLowerCase(Locale.ROOT);
    }
}
