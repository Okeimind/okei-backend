#!/usr/bin/env bash
# Hook de pre-commit: roda o gitleaks sobre o stage e procura termos proibidos
# nos arquivos do stage, nos nomes desses arquivos e no autor e committer.
#
# A lista de termos fica fora do repositório. OKEI_FORBIDDEN_TERMS_FILE aponta
# para ela: um termo por linha, sem diferença entre maiúsculas e minúsculas;
# linhas vazias e linhas iniciadas por # são ignoradas.
#
# Instalação: scripts/install-hooks.sh
set -euo pipefail

list="${OKEI_FORBIDDEN_TERMS_FILE:-}"
if [ -z "$list" ]; then
  echo "pre-commit: defina OKEI_FORBIDDEN_TERMS_FILE com o caminho da lista de termos proibidos, fora do repositório." >&2
  exit 1
fi
if [ ! -r "$list" ]; then
  echo "pre-commit: não foi possível ler a lista apontada por OKEI_FORBIDDEN_TERMS_FILE ($list)." >&2
  exit 1
fi
if ! command -v gitleaks >/dev/null 2>&1; then
  echo "pre-commit: gitleaks não encontrado no PATH. Instale a versão indicada no README." >&2
  exit 1
fi

patterns="$(mktemp)"
trap 'rm -f "$patterns"' EXIT
grep -v '^[[:space:]]*#' "$list" | tr -d '\r' | sed '/^[[:space:]]*$/d' >"$patterns" || true
if [ ! -s "$patterns" ]; then
  echo "pre-commit: a lista apontada por OKEI_FORBIDDEN_TERMS_FILE está vazia." >&2
  exit 1
fi

# O gitleaks sai com 0 quando o git falha. Este é o git diff que ele roda.
if ! git diff -U0 --no-ext-diff --staged >/dev/null; then
  echo "pre-commit: o git não conseguiu ler o stage inteiro." >&2
  exit 1
fi

# Com a cor forçada na configuração, o gitleaks não reconhece o diff e não acha nada. O -c chega ao
# git que ele chama e vale mais que os arquivos, o ambiente e o -c do próprio git commit.
if ! git -c color.diff=false \
  -c alias.staged-secrets='!gitleaks git --staged --redact --no-banner --log-level warn .' \
  staged-secrets; then
  echo "pre-commit: o gitleaks encontrou um possível segredo no stage." >&2
  exit 1
fi

found=0
while IFS= read -r -d '' file; do
  if grep -qiF -f "$patterns" <<<"$file"; then
    echo "pre-commit: termo proibido no nome do arquivo $file" >&2
    found=1
  fi
  if grep -qiF -f "$patterns" < <(git show ":$file"); then
    echo "pre-commit: termo proibido no conteúdo de $file" >&2
    found=1
  fi
done < <(git diff --cached --name-only -z --diff-filter=ACMRT)

for ident in GIT_AUTHOR_IDENT GIT_COMMITTER_IDENT; do
  if grep -qiF -f "$patterns" < <(git var "$ident"); then
    echo "pre-commit: termo proibido em $ident" >&2
    found=1
  fi
done

if [ "$found" -ne 0 ]; then
  echo "pre-commit: commit bloqueado." >&2
  exit 1
fi
