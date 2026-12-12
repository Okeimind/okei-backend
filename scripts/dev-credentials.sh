#!/usr/bin/env bash
# Gera as credenciais do ambiente local em .okei-local/compose.env: senhas
# aleatórias dos dois PostgreSQL, dos papéis de runtime do banco principal e as
# chaves do S3 local. O compose.yaml lê o arquivo por env_file e o perfil local
# do okei-platform o importa. O diretório .okei-local/ é ignorado pelo git.
#
# Uso: scripts/dev-credentials.sh [--force]
#
# Sem --force, não refaz o arquivo existente. Os bancos guardam a senha no
# volume na primeira subida; depois de --force, recrie os volumes com
# docker compose down -v.
set -euo pipefail

if [ $# -gt 1 ] || { [ $# -eq 1 ] && [ "$1" != "--force" ]; }; then
  echo "uso: $0 [--force]" >&2
  exit 2
fi

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
dir="$root/.okei-local"
file="$dir/compose.env"

if [ -e "$file" ] && [ "${1:-}" != "--force" ]; then
  echo "Credenciais já existem em $file; nada a fazer. Use --force para gerar outras."
  exit 0
fi

secret() {
  local length="$1" value=""
  while [ ${#value} -lt "$length" ]; do
    value="$value$(head -c 512 /dev/urandom | LC_ALL=C tr -dc 'A-Za-z0-9')"
  done
  printf '%s' "${value:0:$length}"
}

umask 077
mkdir -p "$dir"
chmod 700 "$dir"
tmp="$(mktemp "$dir/compose.env.XXXXXX")"
trap 'rm -f "$tmp"' EXIT
{
  echo "# Gerado por scripts/dev-credentials.sh. Fica fora do git; não copie para o repositório."
  echo "OKEI_DB_ADMIN_PASSWORD=$(secret 32)"
  echo "OKEI_DB_API_PASSWORD=$(secret 32)"
  echo "OKEI_DB_WORKER_PASSWORD=$(secret 32)"
  echo "OKEI_DB_SEAL_PASSWORD=$(secret 32)"
  echo "OKEI_DB_VALIDATOR_PASSWORD=$(secret 32)"
  echo "OKEI_KEYSTORE_DB_ADMIN_PASSWORD=$(secret 32)"
  echo "OKEI_S3_ACCESS_KEY=$(secret 20)"
  echo "OKEI_S3_SECRET_KEY=$(secret 40)"
} >"$tmp"
chmod 600 "$tmp"
mv "$tmp" "$file"
trap - EXIT
echo "Credenciais geradas em $file."
