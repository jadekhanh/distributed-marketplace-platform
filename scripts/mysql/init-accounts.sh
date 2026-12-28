#!/usr/bin/env bash
# Creates the nine marketplace schemas and, per service, two MySQL accounts:
#
#   mp_<svc>_app      runtime account   SELECT, INSERT, UPDATE, DELETE      on its own schema only
#   mp_<svc>_migrate  Flyway account    the above + CREATE, ALTER, INDEX, REFERENCES  on its own schema only
#
# DROP is deliberately NOT granted: a database-level DROP privilege also allows DROP DATABASE of the account's own
# schema, and these credentials live in application containers. The existing migrations never drop anything
# (ALTER covers DROP COLUMN / DROP INDEX). A future migration that must DROP TABLE needs that grant added
# deliberately by an administrator for that release (README, "Database accounts").
#
# No GRANT OPTION, no global or wildcard-database privilege, no access to any other schema.
# NOTE the escaped underscore in `marketplace\_<svc>`: in a database-level GRANT an unescaped `_` is a
# single-character wildcard, so `marketplace_auth` would also match e.g. `marketplaceXauth`.
#
# Ways to run it (same code, the image entrypoint decides):
#   1. Fresh data directory: mounted into /docker-entrypoint-initdb.d/ (mode 755). The entrypoint EXECUTES executable
#      files (standalone branch below, root connection over the server's socket using MYSQL_ROOT_PASSWORD from the
#      container environment) and SOURCES non-executable ones (docker_process_sql branch; e.g. a Kubernetes ConfigMap).
#      Runs once, only on an empty data dir. Keep the mode 755: on Docker Desktop a 644 bind mount looks executable
#      to root but cannot be executed.
#   2. Existing server, explicitly by an operator (see README "Moving an existing database"):
#        docker compose exec -T mysql bash /docker-entrypoint-initdb.d/01-init-accounts.sh
#      (root credentials come from the container's own environment.)
#
# Inputs (environment only; never on a command line, never printed):
#   MYSQL_ROOT_PASSWORD (standalone mode only) and, for every service <SVC> in
#   AUTH CART CATALOG INVENTORY NOTIFICATION ORDER PAYMENT REVIEW SELLER:
#   MYSQL_<SVC>_APP_PASSWORD, MYSQL_<SVC>_MIGRATION_PASSWORD
#
# Repeat behaviour: schemas and accounts use IF NOT EXISTS, so an existing account keeps its password
# (rotate deliberately with ALTER USER); grants are re-applied (idempotent). Nothing is dropped or revoked.
# Passwords must be at least 20 characters from [A-Za-z0-9+/=_.:@%^*,~-]; this makes interpolation into the SQL
# text safe by construction (no quote, backslash, whitespace or newline can occur). Any violation aborts
# the whole run before a single statement is executed, naming only the variable.

mp_services="auth cart catalog inventory notification order payment review seller"

mp_fail() { echo "init-accounts: $*" >&2; return 1; }

mp_provision() {
  local svc up var pw sql=""
  for svc in $mp_services; do
    up=$(printf '%s' "$svc" | tr '[:lower:]' '[:upper:]')
    for kind in APP MIGRATION; do
      var="MYSQL_${up}_${kind}_PASSWORD"
      pw="${!var-}"
      [ -n "$pw" ] || { mp_fail "$var is not set or empty"; return 1; }
      [[ "$pw" =~ ^[A-Za-z0-9+/=_.:@%^*,~-]{20,}$ ]] || { mp_fail "$var must be at least 20 characters from [A-Za-z0-9+/=_.:@%^*,~-]"; return 1; }
    done
  done
  for svc in $mp_services; do
    up=$(printf '%s' "$svc" | tr '[:lower:]' '[:upper:]')
    local app_var="MYSQL_${up}_APP_PASSWORD" mig_var="MYSQL_${up}_MIGRATION_PASSWORD"
    local db="marketplace_${svc}" dbq="marketplace\\_${svc}"
    sql+="CREATE DATABASE IF NOT EXISTS \`${db}\`;"$'\n'
    sql+="CREATE USER IF NOT EXISTS 'mp_${svc}_app'@'%' IDENTIFIED BY '${!app_var}';"$'\n'
    sql+="CREATE USER IF NOT EXISTS 'mp_${svc}_migrate'@'%' IDENTIFIED BY '${!mig_var}';"$'\n'
    sql+="GRANT SELECT, INSERT, UPDATE, DELETE ON \`${dbq}\`.* TO 'mp_${svc}_app'@'%';"$'\n'
    sql+="GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES ON \`${dbq}\`.* TO 'mp_${svc}_migrate'@'%';"$'\n'
  done
  if declare -F docker_process_sql >/dev/null 2>&1; then
    docker_process_sql <<<"$sql" || { mp_fail "SQL execution failed"; return 1; }
  else
    [ -n "${MYSQL_ROOT_PASSWORD-}" ] || { mp_fail "MYSQL_ROOT_PASSWORD is not set"; return 1; }
    MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket -uroot -hlocalhost \
      --socket="${MYSQL_SOCKET:-/var/run/mysqld/mysqld.sock}" <<<"$sql" 2>&1 | grep -v "Using a password" >&2
    [ "${PIPESTATUS[0]}" -eq 0 ] || { mp_fail "SQL execution failed"; return 1; }
  fi
  sql=""
  echo "init-accounts: provisioned 9 schemas and 18 accounts"
}

mp_provision
mp_rc=$?
if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then exit "$mp_rc"; fi
[ "$mp_rc" -eq 0 ]
