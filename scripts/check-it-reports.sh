#!/usr/bin/env bash
# Confere, depois do Maven, que os testes de integração rodaram de fato. O Maven
# termina em sucesso mesmo quando algo pula ou exclui os *IT.
#
#   scripts/check-it-reports.sh --except <classe>   todas as classes menos esta
#   scripts/check-it-reports.sh --only <classe>     só esta classe
#
# Roda na raiz do repositório, com os módulos okei-* já construídos. Em cada
# módulo, compara os nomes das classes *IT dos fontes com os relatórios do
# Failsafe e exige ao menos um caso executado. Classe abstrata e interface não
# deixam relatório e ficam de fora. Também recusa relatório com falha, do
# Failsafe ou do Surefire: com a falha de teste ignorada no pom, o Maven termina
# em sucesso. Relatório cortado também não passa. Sai com 1 e mostra a diferença
# se algo não bater.
set -euo pipefail
export LC_ALL=C

if [ $# -ne 2 ] || [ -z "$2" ] || { [ "$1" != --except ] && [ "$1" != --only ]; }; then
  echo "uso: $0 --except|--only <classe>" >&2
  exit 2
fi
mode="$1"
class="$2"

work="$(mktemp -d)"
trap 'rm -rf "${work:?}"' EXIT

selected() {
  if [ "$mode" = --only ]; then
    [ "$1" = "$class" ]
  else
    [ "$1" != "$class" ]
  fi
}

# Na dúvida, a classe conta: só sai quem é declarada como abstrata ou interface.
# Vale o que vem antes do nome; o resto da linha pode ter comentário ou outro tipo.
concrete() {
  local declaration
  declaration="$(grep -oE "^[a-z @-]*(class|interface|record|enum) +$2([^A-Za-z0-9_]|\$)" "$1" || true)"
  [ -z "$declaration" ] || grep -qvE '(^|[ @])(abstract|interface) ' <<<"$declaration"
}

expected_classes() {
  local sources="$1/src/test/java" file name path
  [ -d "$sources" ] || return 0
  find "$sources" -name '*IT.java' | while IFS= read -r file; do
    name="$(basename "$file" .java)"
    if selected "$name" && concrete "$file" "$name"; then
      path="${file#"$sources"/}"
      path="${path%.java}"
      echo "${path//\//.}"
    fi
  done
}

# O relatório inteiro: o cabeçalho com as quatro contas e o fechamento no fim.
readable() {
  local suite count
  suite="$(grep -m1 '<testsuite ' "$1" || true)"
  for count in tests errors skipped failures; do
    [[ "$suite" =~ \ $count=\"[0-9]+\" ]] || return 1
  done
  [ "$(tail -n 1 "$1")" = '</testsuite>' ]
}

# Uma linha por relatório: a classe de fora, os casos e os pulados.
reports() {
  local directory="$1/target/failsafe-reports" file name suite
  [ -d "$directory" ] || return 0
  find "$directory" -name 'TEST-*.xml' | while IFS= read -r file; do
    name="$(basename "$file" .xml)"
    name="${name#TEST-}"
    suite="$(grep -m1 '<testsuite ' "$file" || true)"
    echo "${name%%\$*}" \
      "$(sed -nE 's/.* tests="([0-9]+)".*/\1/p' <<<"$suite")" \
      "$(sed -nE 's/.* skipped="([0-9]+)".*/\1/p' <<<"$suite")"
  done
}

find okei-*/ -path '*/target/*-reports/TEST-*.xml' | sort >"$work/files"
while IFS= read -r file; do
  readable "$file" || echo "relatório que não dá para ler: $file"
done <"$work/files" >"$work/unreadable"
if [ -s "$work/unreadable" ]; then
  cat "$work/unreadable"
  exit 1
fi

failed=0
total=0
for directory in okei-*/; do
  module="${directory%/}"
  expected_classes "$module" | sort -u >"$work/expected"
  reports "$module" >"$work/reports"
  cut -d' ' -f1 "$work/reports" | sort -u >"$work/reported"
  expected="$(grep -c . "$work/expected" || true)"
  executed="$(awk '{ sum += $2 - $3 } END { print sum + 0 }' "$work/reports")"
  total=$((total + expected))

  if [ "$expected" -gt 0 ] || [ -s "$work/reported" ]; then
    echo "$module: $expected classes de integração, $executed casos executados"
  fi
  awk '$2 == $3 { print "  todos os casos pulados: " $1 }' "$work/reports"
  if ! cmp -s "$work/expected" "$work/reported"; then
    comm -23 "$work/expected" "$work/reported" | sed 's/^/  sem relatório: /'
    comm -13 "$work/expected" "$work/reported" | sed 's/^/  relatório a mais: /'
    failed=1
  fi
  if [ "$expected" -gt 0 ] && [ "$executed" -eq 0 ]; then
    echo "  nenhum caso executado"
    failed=1
  fi
done

failures="$(find okei-*/ -path '*/target/*-reports/TEST-*.xml' \
  -exec grep -lE '<testsuite .* (errors|failures)="[1-9]' {} + | sort | sed 's/^/  /' || true)"
if [ -n "$failures" ]; then
  echo "relatórios com falha que o Maven ignorou:"
  echo "$failures"
  failed=1
fi

if [ "$total" -eq 0 ]; then
  echo "nenhuma classe de integração para conferir"
  failed=1
fi
exit "$failed"
