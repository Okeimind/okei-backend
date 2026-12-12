#!/usr/bin/env bash
# Liga scripts/pre-commit.sh como hook de pre-commit e scripts/commit-msg.sh
# como hook de commit-msg do repositório git do diretório atual. Rode na raiz
# do clone: scripts/install-hooks.sh
#
# Num worktree, os hooks vão para o diretório de hooks comum do repositório,
# que é o que o git usa.
set -euo pipefail

scripts="$(cd "$(dirname "$0")" && pwd)"

if ! git rev-parse --git-dir >/dev/null 2>&1; then
  echo "install-hooks: rode dentro de um repositório git." >&2
  exit 1
fi

if [ -n "$(git config --get core.hooksPath || true)" ]; then
  echo "install-hooks: core.hooksPath está definido e o git ignora .git/hooks." >&2
  echo "install-hooks: ligue $scripts/pre-commit.sh e $scripts/commit-msg.sh nesse diretório ou remova a configuração." >&2
  exit 1
fi

hooks="$(git rev-parse --git-path hooks)"
mkdir -p "$hooks"
hooks="$(cd "$hooks" && pwd)"

for hook in pre-commit commit-msg; do
  target="$hooks/$hook"
  if [ -e "$target" ] && [ ! -L "$target" ]; then
    echo "install-hooks: já existe um hook em $target. Mova-o antes de instalar." >&2
    exit 1
  fi
done

for hook in pre-commit commit-msg; do
  ln -sf "$scripts/$hook.sh" "$hooks/$hook"
  echo "Hook de $hook instalado em $hooks/$hook."
done

if [ -z "${OKEI_FORBIDDEN_TERMS_FILE:-}" ]; then
  echo "Defina OKEI_FORBIDDEN_TERMS_FILE com o caminho da lista de termos proibidos antes do próximo commit."
fi
