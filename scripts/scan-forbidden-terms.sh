#!/usr/bin/env bash
# Procura termos proibidos no repositório git do diretório atual: arquivos do
# HEAD, linhas adicionadas e nomes de arquivo em cada commit de todos os refs,
# autor, committer e mensagem de cada commit, e nomes de branch e de tag.
#
# Uso: scripts/scan-forbidden-terms.sh <lista>
#
# A lista tem um termo por linha, sem diferença entre maiúsculas e minúsculas;
# linhas vazias e linhas iniciadas por # são ignoradas. A saída nunca mostra o
# termo nem a linha encontrada: só o arquivo ou o commit, o campo e o número de
# linhas com ocorrência. Nome de arquivo que contém um termo sai como
# "<nome omitido>". Sai com 1 quando encontra alguma ocorrência.
set -euo pipefail

if [ $# -ne 1 ] || [ ! -r "$1" ]; then
  echo "uso: $0 <lista>" >&2
  exit 2
fi

patterns="$(mktemp)"
trap 'rm -f "$patterns"' EXIT
grep -v '^[[:space:]]*#' "$1" | tr -d '\r' | sed '/^[[:space:]]*$/d' >"$patterns" || true
if [ ! -s "$patterns" ]; then
  echo "ERRO: a lista de termos está vazia." >&2
  exit 2
fi

found=0

# Conta as linhas da entrada padrão que contêm algum termo.
count() {
  grep -ciF -f "$patterns" || true
}

safe_name() {
  if [ "$(count <<<"$1")" -gt 0 ]; then
    echo "<nome omitido>"
  else
    echo "$1"
  fi
}

report() {
  echo "$1 ($2 linha(s) com ocorrência)"
  found=1
}

echo "Arquivos do HEAD"
while IFS= read -r -d '' file; do
  n="$(count <<<"$file")"
  [ "$n" -gt 0 ] && report "HEAD: nome de arquivo <nome omitido>" "$n"
  n="$(count < <(git cat-file blob "HEAD:$file"))"
  [ "$n" -gt 0 ] && report "HEAD: conteúdo de $(safe_name "$file")" "$n"
done < <(git ls-tree -r -z --name-only HEAD)

echo "Nomes de branch e de tag"
n="$(count < <(git for-each-ref --format='%(refname)'))"
[ "$n" -gt 0 ] && report "refs: nome de branch ou de tag" "$n"

echo "Histórico"
commits=0
while IFS= read -r commit; do
  commits=$((commits + 1))
  for field in "autor:%an" "e-mail do autor:%ae" "committer:%cn" "e-mail do committer:%ce" "mensagem:%B"; do
    n="$(count < <(git log -1 --format="${field#*:}" "$commit"))"
    [ "$n" -gt 0 ] && report "commit $commit: ${field%%:*}" "$n"
  done
  n="$(count < <(git show --no-color --format= -p -m --first-parent "$commit" | grep '^+' | grep -v '^+++ ' || true))"
  [ "$n" -gt 0 ] && report "commit $commit: linhas adicionadas" "$n"
  n="$(count < <(git show --no-color --format= --name-only -m --first-parent "$commit"))"
  [ "$n" -gt 0 ] && report "commit $commit: nomes de arquivo" "$n"
done < <(git rev-list --all)
echo "$commits commit(s) verificados"

if [ "$found" -ne 0 ]; then
  echo "Termos proibidos encontrados."
  exit 1
fi
echo "Nenhum termo proibido encontrado."
