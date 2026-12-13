# spring-common-vault-db

User / password database dari HashiCorp Vault yang diganti **tanpa restart** service. Untuk Spring Boot 2.7.x (Java 11)
dengan `spring-cloud-starter-vault-config` (login AppRole, KV) dan HikariCP.

## Mode per role

| Mode | Path Vault | Saat Vault merotasi |
| --- | --- | --- |
| `static` (bawaan) | `database/static-creds/<role>` | user tetap, password baru dipasang ke pool; koneksi terbuka tetap jalan |
| `dynamic` | `database/creds/<role>` (lease rotating) | user `v-*` baru dipasang ke pool, koneksi lama ditutup setelah selesai dipakai |

Static: dibaca saat start, dibaca lagi `grace` (2 detik) setelah `ttl` dari Vault habis, plus cek berkala `poll` (1 menit).
Uji lokal (Vault 1.18.5 + MariaDB): rotasi terjadwal terpasang ~2 detik setelah Vault; rotasi paksa sambil semua koneksi
diputus pulih dalam <= 1 menit.

## Pemakaian

```groovy
implementation "com.github.onevour.spring-commons:spring-common-vault-db:2.0.6"
```

```yaml
spring.cloud.vault.database.enabled: false      # jangan dobel dengan user dinamis Spring Cloud Vault
onevour:
  vault:
    database:
      enabled: true
      mode: static            # static | dynamic
      modes: {}               # pengecualian per role, mis. sds-absence-api-node2: dynamic
      main-role: my-service   # diikat otomatis ke bean DataSource "dataSource" (main-bean); kosong = ikat sendiri
      backend: database
      poll: 1m
      grace: 2s
      wait: 30s               # dynamic: batas tunggu lease pertama
```

Pool sendiri (multi-node / tenant):

```java
DbCredential c = vaultDbCredentials.credential("my-service-node2");   // gagal = exception (fail-fast)
vaultDbCredentials.bind("my-service-node2", hikariPool);               // atau addListener(role, consumer)
try (OneTimeCredential p = vaultDbCredentials.oneTime("my-service-provisioner")) { ... }  // dynamic: lease dicabut
```

Policy service: `read` pada `database/static-creds/<role>` (static) atau `database/creds/<role>` + `sys/leases/renew|revoke`
(dynamic). Token AppRole harus periodic (`token_period`, tanpa `token_max_ttl`).

## Vault: dari role dinamis ke static role

`scripts/vault-static-role.sh` (di server, butuh docker + token Vault admin):

```bash
POLICY=<policy-service> ROTATION=24h ./vault-static-role.sh plan <role>             # dry-run
# saat deploy versi yang memakai library: hentikan service lama, convert, jalankan service baru
POLICY=<policy-service> ROTATION=24h ./vault-static-role.sh --apply convert <role>
./vault-static-role.sh --apply revoke-dynamic <role>                                # hanya bila masih ada sisa v-*
```

`convert` menyalin grant dari `creation_statements` role dinamis untuk user tetap (`<role>` dengan `-` jadi `_`),
menyimpan backup role + policy, mencabut lease dinamis (sinkron, selagi revocation_statements role masih ada), menghapus role dinamis (nama harus unik di Vault), membuat static role bernama sama, dan
menambah `database/static-creds/<role>` ke policy. Production: `ROTATION=720h` (30 hari).

Rollback: `vault delete database/static-roles/<role>`, `vault write database/roles/<role> @<backup>/role-<role>.json`,
`vault policy write <policy> <backup>/policy-<policy>.hcl`, lalu deploy versi lama.

## Vault: node database baru untuk satu service

Setiap node baru (database.key dari oniv-account, mis. `n2-shared`) butuh 2 user database dan 2 static role per service:
`<service>-<node>` (runtime) dan `<service>-provisioner-<node>` (CREATE DATABASE). Tanpa itu provisioning / pindah DB ke
node itu ditolak ("unknown role"). Database baru di node yang sudah disiapkan tidak butuh langkah apa pun (grant memakai
pola nama / role pemilik). `scripts/vault-node-setup.sh` (di server, butuh docker + token Vault admin):

```bash
# MariaDB: pola database service
DB_PATTERNS='sds\_mobile\_%,oniv\_salesman\_%' POLICY=sds-mobile-api-db ./vault-node-setup.sh plan sds-mobile-api n2-shared mariadb-sds-n2-shared
DB_PATTERNS='sds\_mobile\_%,oniv\_salesman\_%' POLICY=sds-mobile-api-db ./vault-node-setup.sh --apply setup sds-mobile-api n2-shared mariadb-sds-n2-shared
# PostgreSQL: role grup pemilik database tenant
OWNER_ROLE=sds_absence POLICY=sds-absence-api ./vault-node-setup.sh --apply setup sds-absence-api n2-shared postgres-16-n2-shared
./vault-node-setup.sh verify sds-mobile-api n2-shared mariadb-sds-n2-shared   # login dengan password dari Vault
```

`setup` aman diulang: user yang ada tidak diganti, grant dilengkapi, `allowed_roles` koneksi digabung (role lain seperti
`cbro_*` tetap), static role ditulis dengan rotasi `ROTATION` (24h; prod 720h). Test fungsi script:
`bash scripts/vault-node-setup.test.sh`.
