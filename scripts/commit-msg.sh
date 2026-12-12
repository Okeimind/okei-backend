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

patterns="$(mktemp)"
trap 'rm -f "$patterns"' EXIT
grep -v '^[[:space:]]*#' "$list" | tr -d '\r' | sed '/^[[:space:]]*$/d' >"$patterns" || true
if [ ! -s "$patterns" ]; then
  echo "commit-msg: a lista apontada por OKEI_FORBIDDEN_TERMS_FILE está vazia." >&2
  exit 1
fi

count="$(sed '/^# -\{24\} >8 -\{24\}$/,$d' "$1" | grep -ciF -f "$patterns" || true)"
if [ "$count" -gt 0 ]; then
  echo "commit-msg: termo proibido na mensagem ($count linha(s) com ocorrência)" >&2
  echo "commit-msg: commit bloqueado." >&2
  exit 1
fi
