#!/usr/bin/env bash
# Gera as credenciais do ambiente local em .okei-local/compose.env: senhas
# aleatórias dos dois PostgreSQL, dos papéis de runtime do banco principal, dos
# dois papéis do keystore e as chaves do S3 local. O diretório .okei-local/ é
# ignorado pelo git.
#
# Cada serviço do compose.yaml lê por env_file só as variáveis que usa, num
# arquivo próprio em .okei-local/compose/<serviço>.env. Cada papel da aplicação
# no perfil local lê do mesmo jeito só as que usa, em
# .okei-local/roles/<papel>.env. Esses arquivos saem do compose.env a cada
# execução, também quando ele já existia, e nada mais lê o compose.env.
#
# Gera também a chave mestra do KMS local, 32 bytes aleatórios em
# .okei-local/kms/master.key (diretório 700, arquivo 600). Nenhum contêiner a
# usa, e ela não entra no compose.env nem nos arquivos dos serviços. A chave que
# já existe nunca é refeita, nem com --force: outra chave mestra deixa ilegíveis
# as chaves já gravadas no keystore local.
#
# Uso: scripts/dev-credentials.sh [--force]
#
# Sem --force, não refaz o compose.env existente; só acrescenta as variáveis que
# faltam nele, como as que chegaram depois da primeira execução, e devolve a
# permissão 600 a ele e à chave mestra. Os bancos
# guardam a senha no volume na primeira subida; depois de --force, ou quando uma
# variável de banco foi acrescentada, recrie os volumes com
# docker compose --env-file .okei-local/ports.env down -v.
set -euo pipefail

if [ $# -gt 1 ] || { [ $# -eq 1 ] && [ "$1" != "--force" ]; }; then
  echo "uso: $0 [--force]" >&2
  exit 2
fi

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
dir="$root/.okei-local"
file="$dir/compose.env"
services="$dir/compose"
roles="$dir/roles"

secret() {
  local length="$1" value=""
  while [ ${#value} -lt "$length" ]; do
    value="$value$(head -c 512 /dev/urandom | LC_ALL=C tr -dc 'A-Za-z0-9')"
  done
  printf '%s' "${value:0:$length}"
}

tmp=""
trap 'rm -f "$tmp"' EXIT
umask 077
mkdir -p "$dir" "$services" "$roles"
chmod 700 "$dir" "$services" "$roles"

# Grava <diretório>/<nome>.env só com as variáveis pedidas, copiadas do compose.env.
env_file() {
  local target="$1/$2.env" name line
  shift 2
  tmp="$(mktemp "$target.XXXXXX")"
  echo "# Gerado por scripts/dev-credentials.sh a partir de compose.env. Fica fora do git." >"$tmp"
  for name in "$@"; do
    line="$(grep -E "^$name=" "$file" || true)"
    if [ -z "$line" ]; then
      echo "dev-credentials: $name não está em $file; gere de novo com --force." >&2
      exit 1
    fi
    echo "$line" >>"$tmp"
  done
  chmod 600 "$tmp"
  mv "$tmp" "$target"
  tmp=""
}

# Variável e tamanho do valor gerado, na ordem do arquivo.
variables=(
  OKEI_DB_ADMIN_PASSWORD:32
  OKEI_DB_API_PASSWORD:32
  OKEI_DB_WORKER_PASSWORD:32
  OKEI_DB_SEAL_PASSWORD:32
  OKEI_DB_VALIDATOR_PASSWORD:32
  OKEI_DB_OPS_PASSWORD:32
  OKEI_KEYSTORE_DB_ADMIN_PASSWORD:32
  OKEI_KEYSTORE_DB_MIGRATOR_PASSWORD:32
  OKEI_KEYSTORE_DB_APP_PASSWORD:32
  OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD:32
  OKEI_S3_ACCESS_KEY:20
  OKEI_S3_SECRET_KEY:40
)

if [ -e "$file" ] && [ "${1:-}" != "--force" ]; then
  chmod 600 "$file"
  added=""
  for entry in "${variables[@]}"; do
    name="${entry%%:*}"
    if ! grep -qE "^$name=" "$file"; then
      # Sem a quebra no fim do arquivo, a variável nova colaria na última linha.
      if [ -n "$(tail -c 1 "$file")" ]; then
        echo >>"$file"
      fi
      echo "$name=$(secret "${entry##*:}")" >>"$file"
      added="$added $name"
    fi
  done
  if [ -z "$added" ]; then
    echo "Credenciais já existem em $file; o arquivo não muda. Use --force para gerar outras."
  else
    echo "Acrescentadas a $file:$added. Os valores que já existiam não mudam."
    echo "Os bancos criam os papéis só com o volume vazio: recrie os volumes com docker compose --env-file .okei-local/ports.env down -v."
  fi
else
  tmp="$(mktemp "$dir/compose.env.XXXXXX")"
  {
    echo "# Gerado por scripts/dev-credentials.sh. Fica fora do git; não copie para o repositório."
    for entry in "${variables[@]}"; do
      echo "${entry%%:*}=$(secret "${entry##*:}")"
    done
  } >"$tmp"
  chmod 600 "$tmp"
  mv "$tmp" "$file"
  tmp=""
  echo "Credenciais geradas em $file."
fi

env_file "$services" postgres OKEI_DB_ADMIN_PASSWORD OKEI_DB_API_PASSWORD \
  OKEI_DB_WORKER_PASSWORD OKEI_DB_SEAL_PASSWORD OKEI_DB_VALIDATOR_PASSWORD OKEI_DB_OPS_PASSWORD
env_file "$services" postgres-keystore OKEI_KEYSTORE_DB_ADMIN_PASSWORD \
  OKEI_KEYSTORE_DB_MIGRATOR_PASSWORD OKEI_KEYSTORE_DB_APP_PASSWORD OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD
env_file "$services" seaweedfs OKEI_S3_ACCESS_KEY OKEI_S3_SECRET_KEY
echo "Variáveis de cada serviço do Compose em $services/."

# A senha de administração vai a todo papel que aplica migrações na subida. O ops não aplica.
env_file "$roles" api OKEI_DB_ADMIN_PASSWORD OKEI_DB_API_PASSWORD \
  OKEI_KEYSTORE_DB_ADMIN_PASSWORD OKEI_KEYSTORE_DB_APP_PASSWORD \
  OKEI_S3_ACCESS_KEY OKEI_S3_SECRET_KEY
env_file "$roles" worker OKEI_DB_ADMIN_PASSWORD OKEI_DB_WORKER_PASSWORD \
  OKEI_KEYSTORE_DB_ADMIN_PASSWORD OKEI_KEYSTORE_DB_APP_PASSWORD \
  OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD OKEI_S3_ACCESS_KEY OKEI_S3_SECRET_KEY
env_file "$roles" seal OKEI_DB_ADMIN_PASSWORD OKEI_DB_SEAL_PASSWORD \
  OKEI_KEYSTORE_DB_ADMIN_PASSWORD OKEI_KEYSTORE_DB_APP_PASSWORD \
  OKEI_S3_ACCESS_KEY OKEI_S3_SECRET_KEY
env_file "$roles" validator OKEI_DB_ADMIN_PASSWORD OKEI_DB_VALIDATOR_PASSWORD
env_file "$roles" ops OKEI_DB_OPS_PASSWORD
echo "Variáveis de cada papel da aplicação em $roles/."

kms="$dir/kms"
master="$kms/master.key"
mkdir -p "$kms"
chmod 700 "$kms"
if [ -e "$master" ]; then
  chmod 600 "$master"
  echo "Chave mestra do KMS local já existe em $master; o arquivo não muda."
else
  tmp="$(mktemp "$kms/master.key.XXXXXX")"
  head -c 32 /dev/urandom >"$tmp"
  chmod 600 "$tmp"
  mv "$tmp" "$master"
  tmp=""
  echo "Chave mestra do KMS local gerada em $master."
  echo "Se o volume do keystore já tinha chaves, recrie-o (docker compose --env-file .okei-local/ports.env down -v): elas não abrem com outra chave mestra."
fi
