#!/usr/bin/env bash
# Gera a AC de teste do okei-devtools em .okei-local/pki/: PKCS#12 da AC, do selo,
# do selo revogado e da TSA, certificados públicos em PEM, LCRs e a senha dos
# PKCS#12, gerada a cada geração. Sem --force, não refaz o material existente.
#
# Uso: scripts/dev-pki.sh [--force]
#
# A URL da LCR gravada nos certificados é http://HOST:PORTA, com o host de
# OKEI_DEVTOOLS_CRL_HOST (padrão localhost). A porta vem de
# OKEI_DEVTOOLS_CRL_PORT; sem ela, de OKEI_PORT_CRL do ambiente ou, sem ela, do
# .okei-local/ports.env gerado por scripts/dev-ports.sh; sem nenhuma, 18319. É a
# mesma porta em que o Compose publica a LCR. Cada clone ou worktree gera o
# próprio material. Se o jar do okei-devtools ainda não existir, o script o
# empacota com o Maven Wrapper. Se o jar for mais antigo que o pom.xml ou que
# algum arquivo de src/main do módulo, o script recusa e pede
# ./mvnw -pl okei-devtools -am package, em vez de gerar o material com código velho.
set -euo pipefail

if [ $# -gt 1 ] || { [ $# -eq 1 ] && [ "$1" != "--force" ]; }; then
  echo "uso: $0 [--force]" >&2
  exit 2
fi

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
out="$root/.okei-local/pki"
host="${OKEI_DEVTOOLS_CRL_HOST:-localhost}"
ports_file="$root/.okei-local/ports.env"

crl_port_from_file() {
  if [ -f "$ports_file" ]; then
    sed -n 's/^[[:space:]]*OKEI_PORT_CRL[[:space:]]*=[[:space:]]*\([^[:space:]]*\)[[:space:]]*$/\1/p' \
      "$ports_file" | tail -n 1
  fi
}

port="${OKEI_DEVTOOLS_CRL_PORT:-${OKEI_PORT_CRL:-}}"
if [ -z "$port" ]; then
  port="$(crl_port_from_file)"
fi
port="${port:-18319}"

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
  (cd "$root" && ./mvnw -B -q -pl okei-devtools -am package -DskipTests)
  jar="$(find_jar)"
fi
if [ -z "$jar" ]; then
  echo "dev-pki: jar do okei-devtools não encontrado em okei-devtools/target/" >&2
  exit 1
fi

sources=()
for path in "$root/okei-devtools/pom.xml" "$root/okei-devtools/src/main"; do
  if [ -e "$path" ]; then
    sources+=("$path")
  fi
done
if [ ${#sources[@]} -gt 0 ] && [ -n "$(find "${sources[@]}" -newer "$jar" -print -quit)" ]; then
  echo "dev-pki: o jar em okei-devtools/target/ é mais antigo que os fontes do módulo." >&2
  echo "dev-pki: rode ./mvnw -pl okei-devtools -am package e repita." >&2
  exit 1
fi

java="java"
if [ -n "${JAVA_HOME:-}" ]; then
  java="$JAVA_HOME/bin/java"
fi

umask 077
exec "$java" -jar "$jar" generate --dir "$out" --crl-host "$host" --crl-port "$port" "$@"
