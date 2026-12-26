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
# Sai com 1 e mostra a diferença se algo não bater. Precisa do python3 no PATH, só
# com a biblioteca padrão.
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

# Lê com um parser de XML os relatórios de $work/files. Arquivo cortado, CDATA aberto
# e entidade quebrada não passam, e o texto que um teste imprimiu nunca vira caso. O
# DOCTYPE, que o Failsafe não escreve, é recusado antes de qualquer entidade. Sai uma
# linha por achado, com os campos separados por tabulação:
#
#   ilegivel  <arquivo>  <motivo>
#   falha     <arquivo>
#   classe    <módulo>  <classe de fora>  <casos>  <pulados>
#   caso      <módulo>  <classe de fora>  <caso>  executado|pulado|com falha
#
# As duas primeiras valem para o Failsafe e o Surefire; as outras, só para o Failsafe.
# As repetições de um caso parametrizado e as classes internas contam para o caso e
# para a classe de fora. Pulada antes dos casos, a classe só com parametrizados sai
# como initializationError.
read_reports() {
  python3 -I -X utf8 - "$work/files" <<'PYTHON'
import re
import sys
import xml.etree.ElementTree as ElementTree


class Builder(ElementTree.TreeBuilder):
    def doctype(self, name, pubid, system):
        raise ValueError("tem DOCTYPE")


def parse(path):
    parser = ElementTree.XMLParser(target=Builder())
    suite = ElementTree.parse(path, parser).getroot()
    if suite.tag != "testsuite":
        raise ValueError("a raiz não é testsuite")
    counts = {}
    for count in ("tests", "errors", "skipped", "failures"):
        if not re.fullmatch("[0-9]+", suite.get(count, "")):
            raise ValueError("sem a conta " + count)
        counts[count] = int(suite.get(count))
    return suite, counts


def name_of(case):
    name = case.get("name", "")
    known = re.fullmatch(r"([A-Za-z0-9_]*)(\(.*)?", name, re.DOTALL)
    return known[1] if known else " ".join(name.split())


def state_of(case):
    tags = [child.tag.lower() for child in case]
    if "skipped" in tags:
        return "pulado"
    if any(tag.endswith(("failure", "error")) for tag in tags):
        return "com falha"
    return "executado"


def show(*fields):
    print(*fields, sep="\t")


with open(sys.argv[1], encoding="utf-8") as files:
    paths = files.read().splitlines()
for path in paths:
    try:
        suite, counts = parse(path)
    except (ElementTree.ParseError, ValueError) as error:
        show("ilegivel", path, error)
        continue
    if counts["errors"] or counts["failures"]:
        show("falha", path)
    module, *_, directory, file = path.split("/")
    if directory != "failsafe-reports":
        continue
    outer = file[len("TEST-") : -len(".xml")].split("$")[0]
    show("classe", module, outer, counts["tests"], counts["skipped"])
    for case in suite.findall("testcase"):
        show("caso", module, outer, name_of(case), state_of(case))
PYTHON
}

# Uma linha por relatório do módulo: a classe de fora, os casos e os pulados.
reports() {
  awk -F '\t' -v module="$1" '$1 == "classe" && $2 == module { print $3, $4, $5 }' "$work/read"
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

# Os casos pulados do módulo, um por linha, como <classe>#<caso>.
skipped_cases() {
  awk -F '\t' -v module="$1" \
    '$1 == "caso" && $2 == module && $5 == "pulado" { print $3 "#" $4 }' "$work/read"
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
# ausente. Uma repetição que não passou vale pelo caso inteiro.
case_state() {
  awk -F '\t' -v class="$1" -v name="$2" '
    $1 == "caso" && $4 == name {
      parts = split($3, part, ".")
      if (part[parts] == class) found[$5] = 1
    }
    END {
      if ("com falha" in found) print "com falha"
      else if ("pulado" in found) print "pulado"
      else if ("executado" in found) print "executado"
      else print "ausente"
    }' "$work/read"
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
read_reports >"$work/read"
unreadable="$(awk -F '\t' '$1 == "ilegivel" { print "  " $2 " (" $3 ")" }' "$work/read")"
if [ -n "$unreadable" ]; then
  echo "relatórios que não dá para ler:"
  echo "$unreadable"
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
  echo "caso exigido $state: $required"
  [ "$state" = executado ] || failed=1
fi

failures="$(awk -F '\t' '$1 == "falha" { print "  " $2 }' "$work/read")"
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
