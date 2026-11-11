package com.onevour.core.jpa.crypto.hibernate;

import com.onevour.core.jpa.crypto.FieldEncryptor;
import com.onevour.core.jpa.crypto.runtime.EntityMeta;
import com.onevour.core.jpa.crypto.runtime.FieldEncryptEngine;
import com.onevour.core.jpa.crypto.runtime.FieldEncryptRuntime;
import com.onevour.core.jpa.crypto.runtime.FieldMeta;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.event.spi.PostInsertEvent;
import org.hibernate.event.spi.PostInsertEventListener;
import org.hibernate.event.spi.PostLoadEvent;
import org.hibernate.event.spi.PostLoadEventListener;
import org.hibernate.event.spi.PostUpdateEvent;
import org.hibernate.event.spi.PostUpdateEventListener;
import org.hibernate.event.spi.PreInsertEvent;
import org.hibernate.event.spi.PreInsertEventListener;
import org.hibernate.event.spi.PreUpdateEvent;
import org.hibernate.event.spi.PreUpdateEventListener;
import org.hibernate.persister.entity.EntityPersister;
import org.hibernate.tuple.entity.EntityMetamodel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Serializable;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Enkripsi saat INSERT / UPDATE (array state yang ditulis ke database), dan pada load:
 * <ul>
 *   <li>entity hasil enhancement: field tetap berisi ciphertext, didekripsi saat pertama dibaca;</li>
 *   <li>entity tanpa enhancement (fallback): langsung didekripsi saat load, WARN sekali per class.</li>
 * </ul>
 * Setelah flush, loaded state disamakan dengan nilai field agar tidak ada enkripsi ulang tanpa perubahan.
 */
public class FieldEncryptListener implements PreInsertEventListener, PreUpdateEventListener, PostInsertEventListener,
        PostUpdateEventListener, PostLoadEventListener {

    private static final Logger log = LoggerFactory.getLogger(FieldEncryptListener.class);

    private final FieldEncryptEngine engine;
    private final Set<Class<?>> warned = ConcurrentHashMap.newKeySet();

    public FieldEncryptListener(FieldEncryptEngine engine) {
        this.engine = engine;
    }

    // ------------------------------------------------------------------------------------------------ write

    @Override
    public boolean onPreInsert(PreInsertEvent event) {
        EntityMeta meta = engine.entity(event.getEntity().getClass());
        if (meta != null) encrypt(event.getEntity(), meta, event.getId(), event.getState(), event.getPersister());
        return false;
    }

    @Override
    public boolean onPreUpdate(PreUpdateEvent event) {
        EntityMeta meta = engine.entity(event.getEntity().getClass());
        if (meta != null) encrypt(event.getEntity(), meta, event.getId(), event.getState(), event.getPersister());
        return false;
    }

    private void encrypt(Object entity, EntityMeta meta, Serializable id, Object[] state, EntityPersister persister) {
        FieldEncryptor enc = engine.encryptor();
        EntityMetamodel model = persister.getEntityMetamodel();
        String rowId = meta.bindsRow() && id != null ? String.valueOf(id) : null;
        for (FieldMeta fm : meta.fields()) {
            int i = model.getPropertyIndex(fm.name());
            String raw = (String) state[i];
            if (raw == null) {
                setBlind(fm, entity, state, model, null);
                continue;
            }
            // fallback tanpa enhancement: field selalu berisi plaintext (didekripsi saat load), jadi selalu dienkripsi
            boolean plain = !fm.enhanced() || FieldEncryptRuntime.needsEncrypt(engine, entity, fm, raw);
            if (!plain) continue;   // ciphertext yang tidak berubah (enc:v2 / format lama) dibiarkan
            String cipher = enc.encrypt(fm.context(), fm.bindRow() ? rowId : null, raw);
            state[i] = cipher;
            if (fm.enhanced()) {
                fm.setRaw(entity, cipher);
                FieldEncryptRuntime.flushed(entity, fm, cipher, raw);
            }
            setBlind(fm, entity, state, model, raw);
        }
    }

    private void setBlind(FieldMeta fm, Object entity, Object[] state, EntityMetamodel model, String plain) {
        if (fm.blindIndexName() == null) return;
        String bi = plain == null ? null : engine.encryptor().blindIndex(fm.context(), plain);
        state[model.getPropertyIndex(fm.blindIndexName())] = bi;
        fm.setBlindIndex(entity, bi);
    }

    @Override
    public void onPostInsert(PostInsertEvent event) {
        sync(event.getEntity(), event.getSession(), event.getPersister());
    }

    @Override
    public void onPostUpdate(PostUpdateEvent event) {
        sync(event.getEntity(), event.getSession(), event.getPersister());
    }

    /** loaded state = nilai field (ciphertext bila di-enhance, plaintext bila fallback) */
    private void sync(Object entity, SharedSessionContractImplementor session, EntityPersister persister) {
        EntityMeta meta = engine.entity(entity.getClass());
        if (meta == null) return;
        EntityEntry entry = session.getPersistenceContext().getEntry(entity);
        Object[] loaded = entry == null ? null : entry.getLoadedState();
        if (loaded == null) return;
        EntityMetamodel model = persister.getEntityMetamodel();
        for (FieldMeta fm : meta.fields()) loaded[model.getPropertyIndex(fm.name())] = fm.raw(entity);
    }

    @Override
    public boolean requiresPostCommitHanding(EntityPersister persister) {
        return false;
    }

    // ------------------------------------------------------------------------------------------------- load

    @Override
    public void onPostLoad(PostLoadEvent event) {
        Object entity = event.getEntity();
        EntityMeta meta = engine.entity(entity.getClass());
        if (meta == null) return;
        FieldEncryptor enc = engine.encryptor();
        EntityEntry entry = null;
        String rowId = meta.bindsRow() && event.getId() != null ? String.valueOf(event.getId()) : null;
        boolean anyEnhanced = false;
        for (FieldMeta fm : meta.fields()) {
            if (fm.enhanced()) {
                anyEnhanced = true;
                continue;
            }
            if (warned.add(entity.getClass())) {
                log.warn("{} tidak diproses FieldEncryptEnhancer: field @FieldEncrypt didekripsi langsung saat load "
                        + "(tanpa lazy). Pasang plugin Byte Buddy pada modul entity.", entity.getClass().getName());
            }
            String raw = fm.raw(entity);
            if (raw == null) continue;
            String plain = enc.decrypt(fm.context(), fm.bindRow() ? rowId : null, raw);
            fm.setRaw(entity, plain);
            if (entry == null) entry = event.getSession().getPersistenceContext().getEntry(entity);
            Object[] loaded = entry == null ? null : entry.getLoadedState();
            if (loaded != null) loaded[event.getPersister().getEntityMetamodel().getPropertyIndex(fm.name())] = plain;
        }
        if (anyEnhanced) FieldEncryptRuntime.loaded(engine, entity, meta);
    }
}
