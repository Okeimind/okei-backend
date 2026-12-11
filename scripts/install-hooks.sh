#!/usr/bin/env bash
# Liga scripts/pre-commit.sh como hook de pre-commit do repositório git do
# diretório atual. Rode na raiz do clone: scripts/install-hooks.sh
set -euo pipefail

script="$(cd "$(dirname "$0")" && pwd)/pre-commit.sh"

if ! git rev-parse --git-dir >/dev/null 2>&1; then
  echo "install-hooks: rode dentro de um repositório git." >&2
  exit 1
fi

if [ -n "$(git config --get core.hooksPath || true)" ]; then
  echo "install-hooks: core.hooksPath está definido e o git ignora .git/hooks." >&2
  echo "install-hooks: ligue $script como pre-commit nesse diretório ou remova a configuração." >&2
  exit 1
fi

hooks="$(git rev-parse --absolute-git-dir)/hooks"
target="$hooks/pre-commit"
mkdir -p "$hooks"

if [ -e "$target" ] && [ ! -L "$target" ]; then
  echo "install-hooks: já existe um hook em $target. Mova-o antes de instalar." >&2
  exit 1
fi

ln -sf "$script" "$target"
echo "Hook de pre-commit instalado em $target."

if [ -z "${OKEI_FORBIDDEN_TERMS_FILE:-}" ]; then
  echo "Defina OKEI_FORBIDDEN_TERMS_FILE com o caminho da lista de termos proibidos antes do próximo commit."
fi
