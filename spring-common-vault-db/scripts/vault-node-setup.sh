#!/usr/bin/env bash
# Siapkan satu node database untuk satu service: 2 user database tetap (runtime + provisioner) di node itu dan 2 static
# role Vault yang merotasi password-nya, supaya tenant bisa di-provision / dipindah ke node itu.
#
#   role Vault   <service>-<node>              user <service>_<node>              (query, Flyway, salin data tenant)
#                <service>-provisioner-<node>  user <service>_provisioner_<node>  (CREATE DATABASE)
#   (- jadi _ pada nama user; node = database.key dari oniv-account, mis. n2-shared)
#
# Nama role sama dengan yang dibaca service (spring-common-vault-db, VaultNodeCredentials sds-mobile-api / HR / ERP /
# CSA). Node utama service (role tanpa akhiran node) tidak diurus script ini.
#
# Pemakaian (di server, user yang boleh menjalankan docker):
#   vault-node-setup.sh [--apply] plan|setup|verify <service> <node> <koneksi-vault>
#     plan    tampilkan apa yang ada dan apa yang akan dibuat (selalu dry-run)
#     setup   buat / lengkapi user + grant di node, gabung allowed_roles koneksi (role lain tidak dibuang),
#             tulis kedua static role. Aman diulang: user yang sudah ada tidak diganti, hanya grant dilengkapi.
#     verify  baca static-creds kedua role lalu login ke node dengan password dari Vault (SELECT 1)
#   <koneksi-vault>  database/config/<koneksi> yang menunjuk ke node itu, mis. mariadb-sds-n2-shared,
#                    postgres-16-n2-dedicated. Container node = host di connection_url koneksi itu.
#
# Env:
#   DB_PATTERNS  MariaDB, wajib: pola database service dipisah koma, mis. 'sds\_mobile\_%,oniv\_salesman\_%' atau 'csa\_%'.
#                Runtime ALL PRIVILEGES, provisioner CREATE pada pola itu (database tenant baru langsung bisa dipakai).
#   OWNER_ROLE   PostgreSQL, wajib: role grup NOLOGIN pemilik database tenant (CREATE DATABASE ... OWNER), mis.
#                sds_absence (HR), sds_desktop (ERP). Dibuat bila belum ada; runtime dan provisioner jadi anggotanya,
#                provisioner diberi CREATEDB.
#   ROTATION (24h; prod 720h), VAULT_CONTAINER (oniv-hr-vault), POLICY (opsional: policy AppRole service, dicek
#   mengizinkan database/static-creds/<service>-*).
# Token Vault dari env VAULT_TOKEN atau prompt tersembunyi; token dan password tidak pernah dicetak.
# Tanpa --apply, setup hanya menampilkan rencana. Rollback: vault delete database/static-roles/<role>, kembalikan
# allowed_roles yang dicetak plan, DROP USER di node.
# Test: bash vault-node-setup.test.sh
set -euo pipefail

# ---------- fungsi murni (dites di vault-node-setup.test.sh) ----------

lower() { printf '%s' "$1" | tr '[:upper:]' '[:lower:]'; }
runtime_role() { printf '%s-%s' "$1" "$(lower "$2")"; }
provisioner_role() { printf '%s-provisioner-%s' "$1" "$(lower "$2")"; }
runtime_user() { local r; r=$(runtime_role "$1" "$2"); printf '%s' "${r//-/_}"; }
provisioner_user() { local r; r=$(provisioner_role "$1" "$2"); printf '%s' "${r//-/_}"; }

# allowed_roles lama (dipisah koma) + role baru, tanpa duplikat, urutan lama tetap
merge_roles() {
    local current=$1; shift
    local out="" r all
    IFS=, read -r -a all <<< "$current"
    for r in ${all[@]+"${all[@]}"} "$@"; do
        [ -n "$r" ] || continue
        case ",$out," in *",$r,"*) ;; *) out=${out:+$out,}$r ;; esac
    done
    printf '%s' "$out"
}

check_name() { [[ "$1" =~ ^[a-z0-9][a-z0-9-]{0,62}$ || "$1" =~ ^[A-Z0-9][A-Z0-9-]{0,62}$ ]] || { echo "nama tidak valid: $1" >&2; return 1; }; }
check_ident() { [[ "$1" =~ ^[a-z_][a-z0-9_]{0,62}$ ]] || { echo "identifier tidak valid: $1" >&2; return 1; }; }
check_patterns() { [[ "$1" =~ ^[a-z0-9_\\%]+(,[a-z0-9_\\%]+)*$ ]] || { echo "DB_PATTERNS tidak valid: $1" >&2; return 1; }; }
check_user_length() { # plugin; user
    local max=80
    case "$1" in postgresql*) max=63 ;; esac
    [ "${#2}" -le "$max" ] || { echo "user $2 lebih dari $max karakter" >&2; return 1; }
}

mariadb_sql() { # app; prov; pola; pw app; pw prov
    local app=$1 prov=$2 p pats
    printf "CREATE USER IF NOT EXISTS '%s'@'%%' IDENTIFIED BY '%s';\n" "$app" "$4"
    printf "CREATE USER IF NOT EXISTS '%s'@'%%' IDENTIFIED BY '%s';\n" "$prov" "$5"
    IFS=, read -r -a pats <<< "$3"
    for p in ${pats[@]+"${pats[@]}"}; do
        printf "GRANT ALL PRIVILEGES ON \`%s\`.* TO '%s'@'%%';\n" "$p" "$app"
        printf "GRANT CREATE ON \`%s\`.* TO '%s'@'%%';\n" "$p" "$prov"
    done
}

postgres_sql() { # app; prov; owner; pw app; pw prov
    local app=$1 prov=$2 owner=$3
    cat <<SQL
DO \$\$ BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$owner') THEN CREATE ROLE $owner NOLOGIN; END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$app') THEN CREATE ROLE $app LOGIN PASSWORD '$4'; END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$prov') THEN CREATE ROLE $prov LOGIN PASSWORD '$5'; END IF;
END \$\$;
ALTER ROLE $prov CREATEDB;
GRANT $owner TO $app;
GRANT $owner TO $prov;
-- spring-common-oniv-tenant membuat database tenant dengan OWNER user runtime; PostgreSQL 16 mensyaratkan
-- provisioner boleh SET ROLE ke user itu ("must be able to SET ROLE")
GRANT $app TO $prov;
SQL
}

rotation_statement() {
    case "$1" in
        postgresql*) printf '%s' "ALTER ROLE \"{{name}}\" WITH PASSWORD '{{password}}';" ;;
        *) printf '%s' "ALTER USER '{{name}}'@'%' IDENTIFIED BY '{{password}}';" ;;
    esac
}

# host dari connection_url koneksi Vault (mysql: ...@tcp(host:port)/, postgres: ...@host:port/db)
url_host() { printf '%s' "$1" | sed -E 's#^.*@(tcp\()?([^:/)]+).*$#\2#'; }

# ---------- langkah di server ----------

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }
die() { printf '[%s] GAGAL: %s\n' "$(date +%H:%M:%S)" "$*" >&2; exit 1; }

V() { docker exec -i -e VAULT_ADDR=http://127.0.0.1:8200 -e VAULT_TOKEN "$VAULT_CONTAINER" vault "$@"; }
field() { python3 -c "import json,sys; d=json.load(sys.stdin)['data']; v=d.get('$1') or ''; print(','.join(v) if isinstance(v,list) else v)"; }
secret() { head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32; }

MARIADB_ROOT='p="${MARIADB_ROOT_PASSWORD:-}"; [ -n "$p" ] || p=$(cat "${MARIADB_ROOT_PASSWORD_FILE:-/run/secrets/root_password}");'

node_sql() { # SQL dari stdin, sebagai superuser container node
    case "$PLUGIN" in
        postgresql*) docker exec -i "$NODE" sh -c 'psql -X -q -v ON_ERROR_STOP=1 -U "${POSTGRES_USER:-postgres}" -d postgres' ;;
        *) docker exec -i "$NODE" sh -c "$MARIADB_ROOT"' mariadb -uroot -p"$p"' ;;
    esac
}

node_tuples() { # SQL dari stdin, hasil tanpa header
    case "$PLUGIN" in
        postgresql*) docker exec -i "$NODE" sh -c 'psql -X -At -U "${POSTGRES_USER:-postgres}" -d postgres' ;;
        *) docker exec -i "$NODE" sh -c "$MARIADB_ROOT"' mariadb -N -uroot -p"$p"' ;;
    esac
}

user_exists() { # user
    case "$PLUGIN" in
        postgresql*) echo "SELECT 'ada' FROM pg_roles WHERE rolname = '$1';" | node_tuples ;;
        *) echo "SELECT 'ada' FROM mysql.user WHERE user = '$1';" | node_tuples ;;
    esac
}

login_check() { # user; password
    case "$PLUGIN" in
        postgresql*) docker exec -i -e PGPASSWORD="$2" "$NODE" psql -X -At -h 127.0.0.1 -U "$1" -d postgres -c 'SELECT 1' ;;
        *) docker exec -i -e MYSQL_PWD="$2" "$NODE" mariadb -N -h 127.0.0.1 -u"$1" -e 'SELECT 1' ;;
    esac
}

main() {
    APPLY=0
    if [ "${1:-}" = "--apply" ]; then APPLY=1; shift; fi
    STEP=${1:-}; SERVICE=${2:-}; NODE_KEY=${3:-}; CONNECTION=${4:-}
    [ -n "$STEP" ] && [ -n "$SERVICE" ] && [ -n "$NODE_KEY" ] && [ -n "$CONNECTION" ] || { sed -n '2,33p' "$0"; exit 1; }
    check_name "$SERVICE" && check_name "$NODE_KEY" && check_name "$CONNECTION" || exit 1
    ROTATION=${ROTATION:-24h}
    VAULT_CONTAINER=${VAULT_CONTAINER:-oniv-hr-vault}
    umask 077

    if [ -z "${VAULT_TOKEN:-}" ]; then
        [ -t 0 ] || die "VAULT_TOKEN kosong"
        read -r -s -p "Token Vault: " VAULT_TOKEN; echo
    fi
    export VAULT_TOKEN

    local conf url allowed
    conf=$(V read -format=json "database/config/$CONNECTION" 2>/dev/null) || die "koneksi Vault database/config/$CONNECTION tidak ada"
    PLUGIN=$(printf '%s' "$conf" | field plugin_name)
    url=$(printf '%s' "$conf" | python3 -c "import json,sys; print(json.load(sys.stdin)['data']['connection_details']['connection_url'])")
    NODE=$(url_host "$url")
    allowed=$(printf '%s' "$conf" | field allowed_roles)
    local app_role prov_role app prov
    app_role=$(runtime_role "$SERVICE" "$NODE_KEY"); prov_role=$(provisioner_role "$SERVICE" "$NODE_KEY")
    app=$(runtime_user "$SERVICE" "$NODE_KEY"); prov=$(provisioner_user "$SERVICE" "$NODE_KEY")
    check_user_length "$PLUGIN" "$app" && check_user_length "$PLUGIN" "$prov" || exit 1
    case "$PLUGIN" in
        postgresql*) [ -n "${OWNER_ROLE:-}" ] || die "OWNER_ROLE wajib untuk node PostgreSQL"; check_ident "$OWNER_ROLE" || exit 1 ;;
        mysql*) [ -n "${DB_PATTERNS:-}" ] || die "DB_PATTERNS wajib untuk node MariaDB"; check_patterns "$DB_PATTERNS" || exit 1 ;;
        *) die "plugin $PLUGIN belum didukung" ;;
    esac
    docker inspect "$NODE" >/dev/null 2>&1 || die "container node $NODE tidak ada"

    case "$STEP" in
        plan|setup)
            log "service $SERVICE node $NODE_KEY -> koneksi $CONNECTION ($PLUGIN), container $NODE"
            log "allowed_roles sekarang: ${allowed:-<kosong>}"
            log "allowed_roles baru    : $(merge_roles "$allowed" "$app_role" "$prov_role")"
            local u r
            for u in "$app" "$prov"; do log "user $u: $( [ -n "$(user_exists "$u")" ] && echo ada || echo 'belum ada, dibuat')"; done
            for r in "$app_role" "$prov_role"; do
                log "static role $r: $(V read -format=json "database/static-roles/$r" >/dev/null 2>&1 && echo 'ada, ditulis ulang' || echo 'belum ada, dibuat')"
            done
            case "$PLUGIN" in
                postgresql*) log "grant: $app dan $prov anggota $OWNER_ROLE, $prov anggota $app + CREATEDB" ;;
                *) log "grant: $app ALL, $prov CREATE pada $DB_PATTERNS" ;;
            esac
            if [ -n "${POLICY:-}" ]; then
                if V policy read "$POLICY" 2>/dev/null | grep -qF "database/static-creds/$SERVICE-*"; then
                    log "policy $POLICY mengizinkan database/static-creds/$SERVICE-*"
                else
                    log "PERINGATAN: policy $POLICY belum mengizinkan database/static-creds/$SERVICE-*"
                fi
            fi
            if [ "$STEP" = plan ] || [ "$APPLY" = 0 ]; then
                [ "$STEP" = setup ] && log "dry-run: tambah --apply untuk menjalankan"
                return 0
            fi

            case "$PLUGIN" in
                postgresql*) postgres_sql "$app" "$prov" "$OWNER_ROLE" "$(secret)" "$(secret)" | node_sql ;;
                *) mariadb_sql "$app" "$prov" "$DB_PATTERNS" "$(secret)" "$(secret)" | node_sql ;;
            esac
            log "user dan grant siap di $NODE"
            # baca ulang tepat sebelum menulis: role yang ditambahkan orang lain sementara itu ikut tergabung
            allowed=$(V read -format=json "database/config/$CONNECTION" | field allowed_roles)
            V write "database/config/$CONNECTION" allowed_roles="$(merge_roles "$allowed" "$app_role" "$prov_role")" >/dev/null
            log "allowed_roles $CONNECTION digabung"
            local stmt; stmt=$(rotation_statement "$PLUGIN")
            V write "database/static-roles/$app_role" db_name="$CONNECTION" username="$app" rotation_period="$ROTATION" rotation_statements="$stmt" >/dev/null
            V write "database/static-roles/$prov_role" db_name="$CONNECTION" username="$prov" rotation_period="$ROTATION" rotation_statements="$stmt" >/dev/null
            log "static role $app_role dan $prov_role ditulis (rotasi $ROTATION)"
            ;;
        verify) ;;
        *) die "langkah tidak dikenal: $STEP" ;;
    esac

    local user pw ok=0
    for r in "$app_role" "$prov_role"; do
        user=$(V read -field=username "database/static-creds/$r" 2>/dev/null) || { log "verify $r: static role tidak terbaca"; ok=1; continue; }
        pw=$(V read -field=password "database/static-creds/$r")
        if [ "$(login_check "$user" "$pw" 2>/dev/null | tr -d '[:space:]')" = 1 ]; then log "verify $r: login $user OK"; else log "verify $r: login $user GAGAL"; ok=1; fi
    done
    return $ok
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then main "$@"; fi
