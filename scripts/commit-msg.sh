#!/usr/bin/env bash
# Hook de commit-msg: procura termos proibidos na mensagem do commit antes de o
# commit existir, para o termo não entrar nem no histórico local.
#
# A lista de termos é a mesma do pre-commit, apontada por
# OKEI_FORBIDDEN_TERMS_FILE: um termo por linha, sem diferença entre maiúsculas
# e minúsculas; linhas vazias e linhas iniciadas por # são ignoradas. A saída
# mostra só o campo e o número de linhas com ocorrência, nunca o termo nem a
# linha. As linhas de comentário do editor também são lidas; o diff do
# commit -v, depois da linha de corte, fica de fora, porque o pre-commit já
# confere o stage.
#
# Antes da lista, o hook recusa atribuição a IA na mensagem, com as regras de
# scripts/check-ai-attribution.sh, as mesmas que o CI aplica ao histórico. A
# saída mostra só o nome da regra que pegou. Essa checagem lê o arquivo
# inteiro, sem parar na linha de corte: com -m, -F ou --cleanup=whitespace o git
# grava o que vem depois dela. O autor e o committer, lidos com git var, passam
# pela mesma checagem.
#
# Instalação: scripts/install-hooks.sh
set -euo pipefail

list="${OKEI_FORBIDDEN_TERMS_FILE:-}"
if [ -z "$list" ]; then
  echo "commit-msg: defina OKEI_FORBIDDEN_TERMS_FILE com o caminho da lista de termos proibidos, fora do repositório." >&2
  exit 1
fi
if [ ! -r "$list" ]; then
  echo "commit-msg: não foi possível ler a lista apontada por OKEI_FORBIDDEN_TERMS_FILE ($list)." >&2
  exit 1
fi
if [ $# -lt 1 ] || [ ! -r "$1" ]; then
  echo "commit-msg: arquivo da mensagem não informado ou ilegível." >&2
  exit 1
fi

# O hook instalado é um link para este arquivo; o script de regras fica ao lado
# do original.
self="$0"
while [ -L "$self" ]; do
  target="$(readlink "$self")"
  case "$target" in
    /*) self="$target" ;;
    *) self="$(dirname "$self")/$target" ;;
  esac
done
attribution="$(dirname "$self")/check-ai-attribution.sh"
if [ ! -r "$attribution" ]; then
  echo "commit-msg: não foi possível ler $attribution." >&2
  exit 1
fi

message="$(mktemp)"
patterns="$(mktemp)"
trap 'rm -f "$message" "$patterns"' EXIT
# Com LC_ALL=C, uma mensagem fora do UTF-8 não derruba o sed.
LC_ALL=C sed '/^# -\{24\} >8 -\{24\}$/,$d' "$1" >"$message"

blocked=0

# Roda uma checagem de atribuição e mostra cada regra que pegou.
attribution_check() {
  local where="$1" status=0 hits
  shift
  hits="$(bash "$attribution" "$@")" || status=$?
  if [ "$status" -eq 1 ]; then
    while IFS= read -r hit; do
      echo "commit-msg: atribuição a IA $where, regra $hit" >&2
    done <<<"$hits"
    blocked=1
  elif [ "$status" -eq 3 ]; then
    echo "commit-msg: mensagem com mais de 64 KiB antes da linha de corte, acima do limite da checagem de atribuição a IA. Reduza a mensagem." >&2
    blocked=1
  elif [ "$status" -ne 0 ]; then
    echo "commit-msg: a checagem de atribuição a IA falhou." >&2
    exit 1
  fi
}

attribution_check "na mensagem" "$1"
for who in AUTHOR:autor COMMITTER:committer; do
  if ! ident="$(git var "GIT_${who%%:*}_IDENT")"; then
    echo "commit-msg: não foi possível ler o ${who#*:} do commit." >&2
    exit 1
  fi
  # Pela entrada padrão: um nome grande não cabe num argumento.
  attribution_check "no ${who#*:}" --ident - <<<"$ident"
done
if [ "$blocked" -ne 0 ]; then
  echo "commit-msg: commit bloqueado." >&2
  exit 1
fi

grep -v '^[[:space:]]*#' "$list" | tr -d '\r' | sed '/^[[:space:]]*$/d' >"$patterns" || true
if [ ! -s "$patterns" ]; then
  echo "commit-msg: a lista apontada por OKEI_FORBIDDEN_TERMS_FILE está vazia." >&2
  exit 1
fi

count="$(grep -ciF -f "$patterns" "$message" || true)"
if [ "$count" -gt 0 ]; then
  echo "commit-msg: termo proibido na mensagem ($count linha(s) com ocorrência)" >&2
  echo "commit-msg: commit bloqueado." >&2
  exit 1
fi
