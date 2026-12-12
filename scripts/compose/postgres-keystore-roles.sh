#!/usr/bin/env bash
# Roda uma vez, na primeira subida do PostgreSQL do keystore do compose.yaml
# (docker-entrypoint-initdb.d), com o volume vazio.
#
# Cria os dois papéis do keystore com as senhas de
# .okei-local/compose/postgres-keystore.env: ks_migrator, dono das tabelas, e
# ks_app, o runtime. A migração db/keystore/V1__keystore.sql encontra os papéis
# já criados, reaplica os atributos e não mexe na senha; ela roda depois, pela
# aplicação no perfil local, com o administrador do keystore.
set -euo pipefail

for name in OKEI_KEYSTORE_DB_MIGRATOR_PASSWORD OKEI_KEYSTORE_DB_APP_PASSWORD; do
  if [ -z "${!name:-}" ]; then
    echo "postgres-keystore-roles: $name vazia; gere .okei-local/compose/postgres-keystore.env com scripts/dev-credentials.sh" >&2
    exit 1
  fi
done

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v migrator_password="$OKEI_KEYSTORE_DB_MIGRATOR_PASSWORD" \
  -v app_password="$OKEI_KEYSTORE_DB_APP_PASSWORD" <<'SQL'
CREATE ROLE ks_migrator LOGIN PASSWORD :'migrator_password';
CREATE ROLE ks_app LOGIN PASSWORD :'app_password';
SQL
