#!/usr/bin/env bash
# Test fungsi murni vault-node-setup.sh (nama user / role, gabung allowed_roles, SQL per engine). Tanpa docker / Vault.
#   bash vault-node-setup.test.sh
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=vault-node-setup.sh
source "$HERE/vault-node-setup.sh"

PASS=0; FAIL=0
eq() { # nama; harapan; hasil
    if [ "$2" = "$3" ]; then PASS=$((PASS + 1)); else FAIL=$((FAIL + 1)); printf 'GAGAL %s\n  harap: %s\n  dapat: %s\n' "$1" "$2" "$3"; fi
}
has() { # nama; potongan; teks
    case "$3" in *"$2"*) PASS=$((PASS + 1)) ;; *) FAIL=$((FAIL + 1)); printf 'GAGAL %s: tidak ada "%s" di\n%s\n' "$1" "$2" "$3" ;; esac
}
fails() { # nama; perintah...
    local n=$1; shift
    if ( "$@" ) >/dev/null 2>&1; then FAIL=$((FAIL + 1)); printf 'GAGAL %s: harusnya ditolak\n' "$n"; else PASS=$((PASS + 1)); fi
}

eq "role runtime" "sds-mobile-api-n2-shared" "$(runtime_role sds-mobile-api n2-shared)"
eq "role provisioner" "sds-mobile-api-provisioner-n2-shared" "$(provisioner_role sds-mobile-api n2-shared)"
eq "user runtime" "sds_mobile_api_n2_shared" "$(runtime_user sds-mobile-api n2-shared)"
eq "user provisioner" "csa_express_api_provisioner_n1_isolate" "$(provisioner_user csa-express-api n1-isolate)"
eq "node key huruf besar jadi kecil" "sds-desktop-api-n2-dedicated" "$(runtime_role sds-desktop-api N2-DEDICATED)"

eq "allowed_roles digabung, urutan lama tetap" "cbro_x,sds-mobile-api-n2-shared,sds-mobile-api-provisioner-n2-shared" \
    "$(merge_roles 'cbro_x' sds-mobile-api-n2-shared sds-mobile-api-provisioner-n2-shared)"
eq "allowed_roles tanpa duplikat" "cbro_x,a" "$(merge_roles 'cbro_x,a' a)"
eq "allowed_roles kosong" "a,b" "$(merge_roles '' a b)"

sql=$(mariadb_sql u_app u_prov 'sds\_mobile\_%,oniv\_salesman\_%' pw1 pw2)
has "mariadb buat user runtime" "CREATE USER IF NOT EXISTS 'u_app'@'%'" "$sql"
has "mariadb grant runtime per pola" 'GRANT ALL PRIVILEGES ON `oniv\_salesman\_%`.* TO '"'u_app'@'%'" "$sql"
has "mariadb provisioner hanya CREATE" 'GRANT CREATE ON `sds\_mobile\_%`.* TO '"'u_prov'@'%'" "$sql"

sql=$(postgres_sql u_app u_prov sds_absence pw1 pw2)
has "postgres role pemilik NOLOGIN" "CREATE ROLE sds_absence NOLOGIN" "$sql"
has "postgres runtime anggota pemilik" "GRANT sds_absence TO u_app" "$sql"
has "postgres provisioner CREATEDB" "ALTER ROLE u_prov CREATEDB" "$sql"
has "postgres provisioner anggota pemilik" "GRANT sds_absence TO u_prov" "$sql"

has "rotasi mysql" "ALTER USER '{{name}}'@'%'" "$(rotation_statement mysql-database-plugin)"
has "rotasi postgres" 'ALTER ROLE "{{name}}" WITH PASSWORD' "$(rotation_statement postgresql-database-plugin)"

eq "host dari connection_url mysql" "mariadb-sds-n2-shared" "$(url_host '{{username}}:{{password}}@tcp(mariadb-sds-n2-shared:3306)/')"
eq "host dari connection_url postgres" "postgres-16-n1-shared" \
    "$(url_host 'postgresql://{{username}}:{{password}}@postgres-16-n1-shared:5432/postgres?sslmode=disable')"

fails "service tidak valid" check_name "Sds Mobile"
fails "node tidak valid" check_name "n2;drop"
fails "pola database tidak valid" check_patterns "sds_mobile_%'; DROP"
fails "role pemilik tidak valid" check_ident "sds-absence"
fails "user mariadb lebih dari 80" check_user_length mysql-database-plugin "$(printf 'a%.0s' $(seq 1 81))"
fails "user postgres lebih dari 63" check_user_length postgresql-database-plugin "$(printf 'a%.0s' $(seq 1 64))"

printf '%d lulus, %d gagal\n' "$PASS" "$FAIL"
[ "$FAIL" = 0 ]
