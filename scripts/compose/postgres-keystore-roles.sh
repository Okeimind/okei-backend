#!/usr/bin/env bash
# Roda uma vez, na primeira subida do PostgreSQL do keystore do compose.yaml
# (docker-entrypoint-initdb.d), com o volume vazio.
#
# Cria os papéis do keystore com as senhas de
# .okei-local/compose/postgres-keystore.env: ks_migrator, dono das tabelas,
# ks_app, o runtime, e ks_maintainer, a reescrita diária da signer_key. As
# migrações de db/keystore encontram os papéis já criados, com os
# atributos certos, e não mexem neles nem na senha; um atributo a mais aqui
# faria a migração falhar. Elas rodam depois, pela aplicação no perfil local, com
# o administrador do keystore.
set -euo pipefail

for name in OKEI_KEYSTORE_DB_MIGRATOR_PASSWORD OKEI_KEYSTORE_DB_APP_PASSWORD \
  OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD; do
  if [ -z "${!name:-}" ]; then
    echo "postgres-keystore-roles: $name vazia; gere .okei-local/compose/postgres-keystore.env com scripts/dev-credentials.sh" >&2
    exit 1
  fi
done

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v migrator_password="$OKEI_KEYSTORE_DB_MIGRATOR_PASSWORD" \
  -v app_password="$OKEI_KEYSTORE_DB_APP_PASSWORD" \
  -v maintainer_password="$OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD" <<'SQL'
CREATE ROLE ks_migrator LOGIN PASSWORD :'migrator_password';
CREATE ROLE ks_app LOGIN PASSWORD :'app_password';
CREATE ROLE ks_maintainer LOGIN PASSWORD :'maintainer_password';
SQL
