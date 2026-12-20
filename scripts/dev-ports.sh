#!/usr/bin/env bash
# Grava .okei-local/ports.env com o nome do projeto do Compose e um bloco de
# sete portas livres no host, uma por porta publicada pelo compose.yaml. O
# Compose lê o arquivo por --env-file; o perfil local e os testes leem o mesmo
# arquivo. O diretório .okei-local/ é ignorado pelo git, e o arquivo guarda só o
# nome do projeto e números de porta.
#
# Uso: scripts/dev-ports.sh [--force] [projeto]
#
# Sem o nome do projeto, vale o nome do diretório do repositório, normalizado
# como o Compose faz (minúsculas, só letras, dígitos, "-" e "_"). Sem --force, o
# script não refaz o arquivo existente. Depois de trocar as portas, gere de novo
# o material da PKI com scripts/dev-pki.sh --force: a porta da LCR fica gravada
# nos certificados.
#
# Os blocos ficam entre 20000 e 29999, de dez em dez portas, e o primeiro bloco
# tentado sai do nome do projeto (cksum). Porta livre é a que nenhum processo
# escuta em 127.0.0.1 e nenhum contêiner do Docker publica, parado ou não.
set -euo pipefail

usage() {
  echo "uso: $0 [--force] [projeto]" >&2
  exit 2
}

force=""
name=""
for arg in "$@"; do
  case "$arg" in
    --force) [ -z "$force" ] || usage; force=1 ;;
    -*) usage ;;
    *) [ -z "$name" ] || usage; name="$arg" ;;
  esac
done

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
dir="$root/.okei-local"
file="$dir/ports.env"

if [ -z "$name" ]; then
  name="$(basename "$root")"
fi
project="$(printf '%s' "$name" | tr '[:upper:]' '[:lower:]' | LC_ALL=C tr -cd 'a-z0-9_-' | sed 's/^[-_]*//')"
if [ -z "$project" ]; then
  echo "dev-ports: o nome do projeto precisa ter ao menos uma letra ou dígito." >&2
  usage
fi

if [ -e "$file" ] && [ -z "$force" ]; then
  echo "dev-ports: $file já existe; o arquivo não muda. Use --force para escolher outro bloco." >&2
  exit 1
fi

# Variáveis na ordem das portas dentro do bloco.
variables=(
  OKEI_PORT_POSTGRES
  OKEI_PORT_KEYSTORE
  OKEI_PORT_S3
  OKEI_PORT_SMTP
  OKEI_PORT_MAILPIT
  OKEI_PORT_TSA
  OKEI_PORT_CRL
)
first=20000
blocks=1000
step=10

# Portas publicadas por contêineres do Docker, inclusive os parados. A consulta lê só
# as ligações de porta; sem o Docker na máquina, a lista fica vazia.
published=" "
if command -v docker >/dev/null 2>&1; then
  ids="$(docker ps -aq 2>/dev/null || true)"
  if [ -n "$ids" ]; then
    # Um contêiner removido entre as duas consultas faz o inspect sair com erro; a
    # saída dos outros continua valendo.
    # shellcheck disable=SC2086
    published=" $({ docker inspect --format \
      '{{range $p, $b := .HostConfig.PortBindings}}{{range $b}}{{.HostPort}} {{end}}{{end}}' \
      $ids 2>/dev/null || true; } | tr '\n' ' ') "
  fi
fi

in_use() {
  local port="$1"
  case "$published" in
    *" $port "*) return 0 ;;
  esac
  (: <>"/dev/tcp/127.0.0.1/$port") 2>/dev/null
}

start=$(($(printf '%s' "$project" | cksum | awk '{print $1}') % blocks))
chosen=""
for ((i = 0; i < blocks; i++)); do
  base=$((first + ((start + i) % blocks) * step))
  free=1
  for ((j = 0; j < ${#variables[@]}; j++)); do
    if in_use $((base + j)); then
      free=""
      break
    fi
  done
  if [ -n "$free" ]; then
    chosen="$base"
    break
  fi
done
if [ -z "$chosen" ]; then
  echo "dev-ports: nenhum bloco de ${#variables[@]} portas livres entre $first e $((first + blocks * step - 1))." >&2
  exit 1
fi

umask 077
mkdir -p "$dir"
chmod 700 "$dir"
tmp="$(mktemp "$dir/ports.env.XXXXXX")"
trap 'rm -f "$tmp"' EXIT
{
  echo "# Gerado por scripts/dev-ports.sh. Fica fora do git; só o nome do projeto e as portas."
  echo "COMPOSE_PROJECT_NAME=$project"
  for ((j = 0; j < ${#variables[@]}; j++)); do
    echo "${variables[$j]}=$((chosen + j))"
  done
} >"$tmp"
chmod 600 "$tmp"
mv "$tmp" "$file"
trap - EXIT

echo "Projeto $project com as portas $chosen a $((chosen + ${#variables[@]} - 1)) em $file."
echo "Suba com: docker compose --env-file .okei-local/ports.env up -d --wait"
echo "Se o material da PKI já existia com outra porta de LCR, rode scripts/dev-pki.sh --force."
