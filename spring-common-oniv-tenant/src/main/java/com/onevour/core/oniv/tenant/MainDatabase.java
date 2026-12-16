package com.onevour.core.oniv.tenant;

import com.onevour.core.registry.RegistryClient;
import com.onevour.core.registry.model.RegistryDatabase;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Database utama aplikasi: hanya tabel global aplikasi, bukan data tenant. Alamatnya dibaca dari registry
 * (reg_database is_main) saat start, tidak dari env / properties / Consul. Profil local boleh memakai
 * app.database.local.url; profil lain menolak start bila nilai itu diisi.
 */
public final class MainDatabase {

    /** key node database utama di laptop */
    public static final String LOCAL_NODE = "local";

    private static final Pattern URL = Pattern.compile("^jdbc:([a-z]+)://([^:/?]+)(?::(\\d+))?/([^/?]+)(\\?.*)?$");

    private final DatabasePlacement placement;

    private final boolean local;

    private MainDatabase(DatabasePlacement placement, boolean local) {
        this.placement = placement;
        this.local = local;
    }

    /**
     * @param localProfile true hanya untuk profil local (laptop, tes)
     * @throws IllegalStateException registry belum menandai database utama, engine beda, atau app.database.local
     *                               diisi di luar profil local
     */
    public static MainDatabase resolve(TenantDatabaseProperties properties, RegistryClient client, boolean localProfile) {
        Engine engine = properties.getEngine();
        if (engine == null) throw new IllegalStateException("app.database.engine wajib diisi: postgresql atau mariadb");
        TenantDatabaseProperties.Local localConfig = properties.getLocal();
        if (localConfig.isSet()) {
            if (!localProfile) {
                throw new IllegalStateException("app.database.local hanya untuk profil local; dev / prod membaca database dari registry");
            }
            return new MainDatabase(parseLocal(localConfig.getUrl(), engine), true);
        }
        Optional<RegistryDatabase> main = client.mainDatabase();
        if (main.isEmpty()) {
            throw new IllegalStateException("registry belum menandai database utama aplikasi ini (reg_database is_main)");
        }
        DatabasePlacement placement = DatabasePlacement.fromRegistry(main.get(), engine);
        if (placement == null || placement.getName() == null) {
            throw new IllegalStateException("database utama di registry tanpa node / nama database");
        }
        return new MainDatabase(placement, false);
    }

    static DatabasePlacement parseLocal(String url, Engine engine) {
        Matcher matcher = URL.matcher(url.trim());
        if (!matcher.matches()) {
            throw new IllegalStateException("app.database.local.url harus jdbc:<engine>://host[:port]/database");
        }
        Engine urlEngine = Engine.parse(matcher.group(1));
        if (urlEngine != engine) {
            throw new IllegalStateException("app.database.local.url memakai " + matcher.group(1) + ", app.database.engine "
                    + engine.name().toLowerCase(Locale.ROOT));
        }
        Integer port = matcher.group(3) == null ? null : Integer.valueOf(matcher.group(3));
        return new DatabasePlacement(LOCAL_NODE, matcher.group(4), engine, matcher.group(2), port, Tier.SHARED);
    }

    public DatabasePlacement getPlacement() {
        return placement;
    }

    public Node node() {
        return new Node(placement.getNodeKey(), placement.getEngine(), placement.getHost(), placement.getPort(),
                placement.getTier(), null);
    }

    public String jdbcUrl() {
        return placement.jdbcUrl();
    }

    public boolean isLocal() {
        return local;
    }
}
