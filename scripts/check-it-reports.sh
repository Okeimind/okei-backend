#!/usr/bin/env bash
# Confere, depois do Maven, que os testes de integração rodaram de fato. O Maven
# termina em sucesso mesmo quando algo pula ou exclui os *IT.
#
#   scripts/check-it-reports.sh --except <classes>   todas as classes menos estas
#   scripts/check-it-reports.sh --only <classes>     só estas classes
#
# <classes> são nomes sem pacote, separados por vírgula. Nome que não existe nos
# fontes reprova. Depois delas pode vir:
#
#   --require-case <Classe>#<caso>   o caso precisa ter rodado e passado
#
# Roda na raiz do repositório, com os módulos okei-* já construídos. Em cada
# módulo, compara os nomes das classes *IT dos fontes com os relatórios do
# Failsafe e exige ao menos um caso executado. Classe abstrata e interface não
# deixam relatório e ficam de fora. Também recusa relatório com falha, do
# Failsafe ou do Surefire: com a falha de teste ignorada no pom, o Maven termina
# em sucesso. Relatório cortado também não passa.
#
# Caso pulado reprova, a não ser que esteja em scripts/ci-allowed-skips.txt com
# o motivo. A permissão é do caso, e outro caso pulado da mesma classe reprova.
# Também reprova a linha da lista sem motivo, repetida, de classe ou caso que não
# existe nos fontes ou de caso que não foi pulado quando a classe rodou. A classe
# que o filtro do Maven deixou de fora não conta como pulada.
#
# Sai com 1 e mostra a diferença se algo não bater. Precisa do perl no PATH.
set -euo pipefail
export LC_ALL=C

usage() {
  echo "uso: $0 --except|--only <classe>[,<classe>...] [--require-case <Classe>#<caso>]" >&2
  exit 2
}

allowed_skips="scripts/ci-allowed-skips.txt"
class_name='[A-Za-z_][A-Za-z0-9_]*'

[ $# -eq 2 ] || [ $# -eq 4 ] || usage
[ "$1" = --except ] || [ "$1" = --only ] || usage
[[ "$2" =~ ^$class_name(,$class_name)*$ ]] || usage
mode="$1"
classes=",$2,"
required=""
if [ $# -eq 4 ]; then
  [ "$3" = --require-case ] && [[ "$4" =~ ^$class_name#$class_name$ ]] || usage
  required="$4"
fi

work="$(mktemp -d)"
trap 'rm -rf "${work:?}"' EXIT
failed=0

selected() {
  if [ "$mode" = --only ]; then
    [[ "$classes" == *",$1,"* ]]
  else
    [[ "$classes" != *",$1,"* ]]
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

# Os casos da lista vão para $work/allowed, e cada defeito dela para a saída.
read_allowed_skips() {
  local line entry reason source
  : >"$work/allowed"
  if [ ! -r "$allowed_skips" ]; then
    echo "$allowed_skips não existe"
    return
  fi
  while IFS= read -r line || [ -n "$line" ]; do
    read -r entry reason <<<"${line%$'\r'}"
    case "$entry" in "" | \#*) continue ;; esac
    source=""
    if [[ "$entry" =~ ^([A-Za-z0-9_.]+)#($class_name)$ ]]; then
      source="$(find okei-*/src/test/java -path "*/src/test/java/${BASH_REMATCH[1]//.//}.java" 2>/dev/null)"
    fi
    if [ -z "$source" ] || ! grep -qE "(^|[^A-Za-z0-9_])${entry#*#}\(" "$source"; then
      echo "$allowed_skips: caso que não existe nos fontes: $entry"
    fi
    [[ "$reason" =~ [A-Za-z] ]] || echo "$allowed_skips: caso sem motivo: $entry"
    if grep -qxF -- "$entry" "$work/allowed"; then
      echo "$allowed_skips: caso repetido: $entry"
    fi
    echo "$entry" >>"$work/allowed"
  done <"$allowed_skips"
}

# Os casos pulados dos relatórios do módulo, um por linha, como <classe>#<caso>. As
# repetições de um caso parametrizado e as classes internas contam para o caso e
# para a classe de fora. Pulada antes dos casos, a classe só com parametrizados sai
# como initializationError.
skipped_cases() {
  local directory="$1/target/failsafe-reports"
  [ -d "$directory" ] || return 0
  find "$directory" -name 'TEST-*.xml' -exec perl -e '
    for my $file (@ARGV) {
      my ($class) = $file =~ m{/TEST-([^/]*?)(?:\$[^/]*)?\.xml$};
      open(my $in, "<", $file) or die "$file: $!\n";
      my $report = do { local $/; <$in> };
      $report =~ s/<!\[CDATA\[.*?\]\]>//gs;
      while ($report =~ m{<testcase\b((?:[^>"]|"[^"]*")*?)(?:/>|>(.*?)</testcase>)}gs) {
        my ($attributes, $body) = ($1, $2 // "");
        next unless $body =~ /<skipped\b/;
        my ($case) = $attributes =~ /\sname="([A-Za-z0-9_]*)/;
        print $class, "#", $case // "", "\n";
      }
    }
  ' {} +
}

# Confere os pulos de um módulo contra a lista e mostra cada um. $1 é a saída de
# reports() e $2, a de skipped_cases().
check_skips() {
  local count entry declared found
  while read -r count entry; do
    if grep -qxF -- "$entry" "$work/allowed"; then
      echo "  pulado, com o motivo na lista: $entry ($count)"
    else
      echo "  pulado fora de $allowed_skips: $entry ($count)"
      failed=1
    fi
  done < <(sort "$2" | uniq -c)
  while IFS= read -r entry; do
    if grep -q "^${entry%%#*} " "$1" && ! grep -qxF -- "$entry" "$2"; then
      echo "  na lista de casos pulados, mas não foi pulado: $entry"
      failed=1
    fi
  done < <(sort -u "$work/allowed")
  # O pulo que só aparece na conta do cabeçalho não tem nome para procurar na lista.
  declared="$(awk '{ sum += $3 } END { print sum + 0 }' "$1")"
  found="$(wc -l <"$2")"
  if [ "$declared" -ne "$found" ]; then
    echo "  os relatórios contam $declared casos pulados e mostram $((found))"
    failed=1
  fi
}

# O estado do caso $2 nos relatórios da classe $1: executado, pulado, com falha ou
# ausente. O texto que o teste imprimiu fica num CDATA e sai antes da leitura.
case_state() {
  find okei-*/ -path '*/target/failsafe-reports/TEST-*.xml' \
    \( -name "TEST-*.$1.xml" -o -name "TEST-*.$1\$*.xml" \) \
    -exec perl -e '
      my $case = shift;
      my %found;
      for my $file (@ARGV) {
        open(my $in, "<", $file) or die "$file: $!\n";
        my $report = do { local $/; <$in> };
        $report =~ s/<!\[CDATA\[.*?\]\]>//gs;
        while ($report =~ m{<testcase\b((?:[^>"]|"[^"]*")*?)(?:/>|>(.*?)</testcase>)}gs) {
          my ($attributes, $body) = ($1, $2 // "");
          next unless $attributes =~ /\sname="\Q$case\E(?:\([^"]*)?"/;
          $found{$body =~ /<skipped\b/ ? "pulado"
            : $body =~ /<\w*(?:failure|error)\b/i ? "com falha" : "executado"}++;
        }
      }
      my ($state) = grep { $found{$_} } "com falha", "pulado", "executado";
      print $state // "ausente", "\n";
    ' "$2" {} +
}

# O argumento com nome errado deixaria a classe certa sem conferência.
tr ',' '\n' <<<"$2" | sort -u >"$work/named"
while IFS= read -r name; do
  if [ -z "$(find okei-*/src/test/java -name "$name.java" 2>/dev/null)" ]; then
    echo "classe do argumento que não existe nos fontes: $name"
    failed=1
  fi
done <"$work/named"

read_allowed_skips >"$work/list-problems"
if [ -s "$work/list-problems" ]; then
  cat "$work/list-problems"
  failed=1
fi

find okei-*/ -path '*/target/*-reports/TEST-*.xml' | sort >"$work/files"
while IFS= read -r file; do
  readable "$file" || echo "relatório que não dá para ler: $file"
done <"$work/files" >"$work/unreadable"
if [ -s "$work/unreadable" ]; then
  cat "$work/unreadable"
  exit 1
fi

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
  skipped_cases "$module" >"$work/skipped"
  check_skips "$work/reports" "$work/skipped"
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

if [ -n "$required" ]; then
  state="$(case_state "${required%%#*}" "${required#*#}")"
  echo "caso exigido ${state:-ausente}: $required"
  [ "$state" = executado ] || failed=1
fi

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
