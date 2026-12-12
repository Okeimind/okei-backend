#!/usr/bin/env bash
# Gera a AC de teste do okei-devtools em .okei-local/pki/: PKCS#12 da AC, do selo,
# do selo revogado e da TSA, certificados públicos em PEM, LCRs e a senha dos
# PKCS#12, gerada a cada geração. Sem --force, não refaz o material existente.
#
# Uso: scripts/dev-pki.sh [--force]
#
# A URL da LCR gravada nos certificados é http://HOST:PORTA, com o host de
# OKEI_DEVTOOLS_CRL_HOST (padrão localhost) e a porta de OKEI_DEVTOOLS_CRL_PORT
# (padrão 18319). Se o jar do okei-devtools ainda não existir, o script o
# empacota com o Maven Wrapper. Depois de mudar o módulo, rode
# ./mvnw -pl okei-devtools package antes deste script, porque ele usa o jar que
# estiver em okei-devtools/target/.
set -euo pipefail

if [ $# -gt 1 ] || { [ $# -eq 1 ] && [ "$1" != "--force" ]; }; then
  echo "uso: $0 [--force]" >&2
  exit 2
fi

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
out="$root/.okei-local/pki"
host="${OKEI_DEVTOOLS_CRL_HOST:-localhost}"
port="${OKEI_DEVTOOLS_CRL_PORT:-18319}"

shopt -s nullglob
find_jar() {
  local jars=("$root"/okei-devtools/target/okei-devtools-*.jar)
  if [ ${#jars[@]} -gt 0 ]; then
    echo "${jars[0]}"
  fi
}

jar="$(find_jar)"
if [ -z "$jar" ]; then
  echo "dev-pki: empacotando o okei-devtools" >&2
  (cd "$root" && ./mvnw -B -q -pl okei-devtools package -DskipTests)
  jar="$(find_jar)"
fi
if [ -z "$jar" ]; then
  echo "dev-pki: jar do okei-devtools não encontrado em okei-devtools/target/" >&2
  exit 1
fi

java="java"
if [ -n "${JAVA_HOME:-}" ]; then
  java="$JAVA_HOME/bin/java"
fi

umask 077
exec "$java" -jar "$jar" generate --dir "$out" --crl-host "$host" --crl-port "$port" "$@"
