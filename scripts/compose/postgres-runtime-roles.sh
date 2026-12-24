#!/usr/bin/env bash
# Roda uma vez, na primeira subida do PostgreSQL principal do compose.yaml
# (docker-entrypoint-initdb.d), com o volume vazio.
#
# Cria os papéis de login de runtime e o app_ops, da ferramenta de operação, com as senhas de
# .okei-local/compose/postgres.env.
# A migração V1__baseline_roles.sql encontra os papéis já criados, com os
# atributos certos, e não mexe neles nem na senha; um atributo a mais aqui faria
# a migração falhar. Ela roda depois, pela aplicação no perfil local, com o
# usuário administrador. O app_migrator fica sem senha: no ambiente local as
# migrações rodam com o administrador.
set -euo pipefail

for name in OKEI_DB_API_PASSWORD OKEI_DB_WORKER_PASSWORD OKEI_DB_SEAL_PASSWORD \
  OKEI_DB_VALIDATOR_PASSWORD OKEI_DB_OPS_PASSWORD; do
  if [ -z "${!name:-}" ]; then
    echo "postgres-runtime-roles: $name vazia; gere .okei-local/compose/postgres.env com scripts/dev-credentials.sh" >&2
    exit 1
  fi
done

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v api_password="$OKEI_DB_API_PASSWORD" \
  -v worker_password="$OKEI_DB_WORKER_PASSWORD" \
  -v seal_password="$OKEI_DB_SEAL_PASSWORD" \
  -v validator_password="$OKEI_DB_VALIDATOR_PASSWORD" \
  -v ops_password="$OKEI_DB_OPS_PASSWORD" <<'SQL'
CREATE ROLE app_api LOGIN PASSWORD :'api_password';
CREATE ROLE app_worker LOGIN PASSWORD :'worker_password';
CREATE ROLE app_seal LOGIN PASSWORD :'seal_password';
CREATE ROLE app_validator LOGIN PASSWORD :'validator_password';
CREATE ROLE app_ops LOGIN PASSWORD :'ops_password';
SQL
