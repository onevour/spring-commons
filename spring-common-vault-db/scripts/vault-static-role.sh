#!/usr/bin/env bash
# Ganti satu role Vault database dinamis (database/roles/<role>) menjadi static role dengan NAMA YANG SAMA
# (database/static-roles/<role>): user database tetap, Vault hanya merotasi password tiap ROTATION.
# Dipakai bersama spring-common-vault-db (onevour.vault.database.mode=static).
#
# Tanpa --apply hanya menampilkan rencana (dry-run) dan tidak mengubah apa pun.
# Token Vault dari env VAULT_TOKEN atau prompt tersembunyi; token dan password tidak pernah dicetak.
#
# Pemakaian (di server, user yang boleh menjalankan docker):
#   vault-static-role.sh [--apply] plan|convert|verify|revoke-dynamic <role> [<user-db>]
#     plan            tampilkan role dinamis sekarang dan apa yang akan dibuat (selalu dry-run)
#     convert         backup role dinamis, buat user DB tetap (grant sama dengan creation_statements role dinamis),
#                     cabut lease dinamis role itu (user v-* dihapus selagi revocation_statements role masih ada),
#                     hapus role dinamis, buat static role nama sama, tambah policy static-creds.
#                     HENTIKAN service lama dulu: setelah lease dicabut, service lama kehilangan koneksi database.
#     verify          baca static-creds (username + ttl saja)
#     revoke-dynamic  cabut sisa lease dinamis database/creds/<role> (sinkron); untuk sisa yang tertinggal
#   <user-db> default: nama role dengan - diganti _ (mis. sds-absence-api -> sds_absence_api)
#
# Env: POLICY (wajib untuk convert: policy AppRole service), ROTATION (default 24h; prod 720h = 30 hari),
#      VAULT_CONTAINER (oniv-hr-vault), PG_CONTAINER (postgres), PG_SUPERUSER (postgres),
#      MARIADB_CONTAINER (wajib untuk koneksi mysql: nama container MariaDB node itu), BACKUP_DIR.
# Rollback: vault write database/roles/<role> @<backup>/role-<role>.json lalu hapus static role (lihat README).
set -euo pipefail
umask 077

APPLY=0
if [ "${1:-}" = "--apply" ]; then APPLY=1; shift; fi
STEP=${1:-}; ROLE=${2:-}; DB_USER=${3:-}
[ -n "$STEP" ] && [ -n "$ROLE" ] || { sed -n '2,24p' "$0"; exit 1; }
[[ "$ROLE" =~ ^[a-z0-9][a-z0-9_-]*$ ]] || { echo "role tidak valid: $ROLE" >&2; exit 1; }
DB_USER=${DB_USER:-${ROLE//-/_}}
[[ "$DB_USER" =~ ^[a-z0-9_]{1,32}$ ]] || { echo "user DB tidak valid (maks 32, huruf kecil/angka/_): $DB_USER" >&2; exit 1; }

ROTATION=${ROTATION:-24h}
VAULT_CONTAINER=${VAULT_CONTAINER:-oniv-hr-vault}
PG_CONTAINER=${PG_CONTAINER:-postgres}
PG_SUPERUSER=${PG_SUPERUSER:-postgres}
MARIADB_CONTAINER=${MARIADB_CONTAINER:-}
BACKUP_DIR=${BACKUP_DIR:-/apps/backup/vault-static-role-$(date +%Y%m%d)}

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }
die() { printf '[%s] GAGAL: %s\n' "$(date +%H:%M:%S)" "$*" >&2; exit 1; }
doit() { if [ "$APPLY" = 1 ]; then "$@"; else log "(dry-run) $*"; fi; }

if [ -z "${VAULT_TOKEN:-}" ]; then
    [ -t 0 ] || die "VAULT_TOKEN kosong"
    read -r -s -p "Token Vault: " VAULT_TOKEN; echo
fi
export VAULT_TOKEN

V() { docker exec -i -e VAULT_ADDR=http://127.0.0.1:8200 -e VAULT_TOKEN "$VAULT_CONTAINER" vault "$@"; }
J() { python3 -c "import json,sys; d=json.load(sys.stdin)['data']; print($1)"; }

role_json() { V read -format=json "database/roles/$ROLE" 2>/dev/null || true; }
static_json() { V read -format=json "database/static-roles/$ROLE" 2>/dev/null || true; }

db_sql() { # plugin; SQL dari stdin
    case "$1" in
        postgresql*) docker exec -i "$PG_CONTAINER" psql -X -q -v ON_ERROR_STOP=1 -U "$PG_SUPERUSER" -d "${PG_DB:-postgres}" ;;
        mysql*) [ -n "$MARIADB_CONTAINER" ] || die "MARIADB_CONTAINER wajib untuk koneksi mysql"
                docker exec -i "$MARIADB_CONTAINER" sh -c 'exec mariadb -uroot -p"$MARIADB_ROOT_PASSWORD" 2>/dev/null || exec mysql -uroot -p"$MYSQL_ROOT_PASSWORD"' ;;
        *) die "plugin $1 belum didukung" ;;
    esac
}

user_exists() { # plugin
    case "$1" in
        postgresql*) echo "SELECT 'ADA' AS hasil FROM pg_roles WHERE rolname = '$DB_USER';" ;;
        mysql*) echo "SELECT 'ADA' AS hasil FROM mysql.user WHERE user = '$DB_USER';" ;;
    esac | db_sql "$1" | grep -q ADA
}

# creation_statements role dinamis -> SQL user tetap: {{name}} = user, {{password}} = acak (segera diganti Vault),
# VALID UNTIL '{{expiration}}' dibuang (user tetap tidak kedaluwarsa)
static_user_sql() { # json role dinamis
    PW=$(openssl rand -hex 24) USERNAME="$DB_USER" python3 -c "
import json,os,re,sys
d=json.load(sys.stdin)['data']
out=[]
for s in d['creation_statements']:
    s=re.sub(r\"\\s*VALID UNTIL\\s+'\\{\\{expiration\\}\\}'\",'',s)
    s=s.replace('{{name}}',os.environ['USERNAME']).replace('{{username}}',os.environ['USERNAME']).replace('{{password}}',os.environ['PW'])
    out.append(s if s.rstrip().endswith(';') else s+';')
print('\n'.join(out))" <<<"$1"
}

# DB tempat Vault menjalankan statement (path connection_url), agar GRANT ... IN SCHEMA berlaku di DB yang sama
conn_db() { # koneksi
    PG_DB=$(V read -format=json "database/config/$1" | python3 -c "
import json,sys,urllib.parse
u=json.load(sys.stdin)['data'].get('connection_details',{}).get('connection_url','')
p=urllib.parse.urlparse(u.replace('{{username}}:{{password}}@','x:y@')).path.strip('/')
print(p or 'postgres')")
    export PG_DB
}

rotation_statement() { # plugin
    case "$1" in
        postgresql*) echo "ALTER ROLE \"{{name}}\" WITH PASSWORD '{{password}}';" ;;
        mysql*) echo "ALTER USER '{{name}}'@'%' IDENTIFIED BY '{{password}}';" ;;
    esac
}

plan_step() {
    local rj sj conn plugin
    rj=$(role_json); sj=$(static_json)
    if [ -n "$sj" ]; then
        log "static role $ROLE sudah ada: user $(echo "$sj" | J "d['username']"), rotasi $(echo "$sj" | J "d.get('rotation_period')")s, koneksi $(echo "$sj" | J "d['db_name']")"
        return 0
    fi
    [ -n "$rj" ] || die "role dinamis database/roles/$ROLE tidak ada"
    conn=$(echo "$rj" | J "d['db_name']")
    plugin=$(V read -format=json "database/config/$conn" | J "d['plugin_name']")
    conn_db "$conn"
    log "role dinamis $ROLE: koneksi $conn ($plugin), ttl $(echo "$rj" | J "d['default_ttl']")s / max $(echo "$rj" | J "d['max_ttl']")s"
    log "rencana: user DB tetap $DB_USER (grant sama dengan creation_statements), static role $ROLE rotasi $ROTATION"
    log "SQL user tetap (password disamarkan):"
    static_user_sql "$rj" | sed -E "s/(PASSWORD|BY) '[^']*'/\1 '***'/g" | sed 's/^/    /'
}

convert_step() {
    [ -n "${POLICY:-}" ] || die "POLICY wajib (policy AppRole service yang membaca role ini)"
    local rj conn plugin
    if [ -n "$(static_json)" ]; then log "static role $ROLE sudah ada, lewati"; verify_step; return 0; fi
    rj=$(role_json); [ -n "$rj" ] || die "role dinamis database/roles/$ROLE tidak ada"
    conn=$(echo "$rj" | J "d['db_name']")
    plugin=$(V read -format=json "database/config/$conn" | J "d['plugin_name']")
    conn_db "$conn"
    plan_step

    # 1. backup role dinamis (rollback) dan policy
    doit mkdir -p "$BACKUP_DIR"
    if [ "$APPLY" = 1 ]; then
        echo "$rj" | python3 -c "import json,sys; d=json.load(sys.stdin)['data']; json.dump({k:d[k] for k in ('db_name','creation_statements','revocation_statements','rollback_statements','renew_statements','default_ttl','max_ttl') if k in d}, sys.stdout)" > "$BACKUP_DIR/role-$ROLE.json"
        V policy read "$POLICY" > "$BACKUP_DIR/policy-$POLICY.hcl"
        log "backup: $BACKUP_DIR/role-$ROLE.json, policy-$POLICY.hcl"
    fi

    # 2. user DB tetap
    if user_exists "$plugin"; then
        log "user DB $DB_USER sudah ada, tidak dibuat ulang"
    elif [ "$APPLY" = 1 ]; then
        static_user_sql "$rj" | db_sql "$plugin"
        log "user DB $DB_USER dibuat"
    else
        log "(dry-run) buat user DB $DB_USER"
    fi

    # 3. cabut lease dinamis SELAGI role dinamis masih ada: tanpa role, Vault memakai pencabutan bawaan dan user v-* di
    #    PostgreSQL bisa tertinggal (ditemukan di uji 2026-12-06)
    revoke_dynamic_step
    # 4. role dinamis -> static role nama sama (nama role dan static role di Vault harus unik)
    doit V delete "database/roles/$ROLE"
    doit V write "database/static-roles/$ROLE" db_name="$conn" username="$DB_USER" rotation_period="$ROTATION" \
        rotation_statements="$(rotation_statement "$plugin")"

    # 5. policy: baca static-creds role ini
    local line="path \"database/static-creds/$ROLE\" { capabilities = [\"read\"] }"
    if V policy read "$POLICY" | grep -qF "database/static-creds/$ROLE\""; then
        log "policy $POLICY sudah membaca static-creds/$ROLE"
    elif [ "$APPLY" = 1 ]; then
        { V policy read "$POLICY"; echo "$line"; } | V policy write "$POLICY" - >/dev/null
        log "policy $POLICY + static-creds/$ROLE"
    else
        log "(dry-run) policy $POLICY + $line"
    fi
    [ "$APPLY" = 1 ] && verify_step || true
}

verify_step() {
    local sj
    sj=$(V read -format=json "database/static-creds/$ROLE") || die "static-creds/$ROLE tidak bisa dibaca"
    log "static-creds/$ROLE: user $(echo "$sj" | J "d['username']"), rotasi berikutnya dalam $(echo "$sj" | J "d['ttl']") detik, terakhir $(echo "$sj" | J "d['last_vault_rotation']")"
}

revoke_dynamic_step() {
    log "cabut semua lease dinamis database/creds/$ROLE (user v-* lama dihapus)"
    doit V lease revoke -sync -prefix "database/creds/$ROLE"
}

case "$STEP" in
    plan) APPLY=0; plan_step ;;
    convert) convert_step ;;
    verify) verify_step ;;
    revoke-dynamic) revoke_dynamic_step ;;
    *) die "langkah tidak dikenal: $STEP" ;;
esac
