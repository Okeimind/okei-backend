#!/usr/bin/env bash
# Confere que o build recusa o JDK 21 na regra requireJavaVersion do enforcer.
#
# Usa o JDK 21 de JAVA21_HOME. Com a variável definida, um caminho sem
# bin/java faz o script falhar. Sem a variável, procura pelo
# /usr/libexec/java_home do macOS e, sem JDK 21 na máquina, avisa e sai com 0.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"

if [ -n "${JAVA21_HOME:-}" ]; then
  jdk21="$JAVA21_HOME"
  if [ ! -x "$jdk21/bin/java" ]; then
    echo "ERRO: JAVA21_HOME=$jdk21 não tem bin/java executável." >&2
    exit 1
  fi
else
  jdk21=""
  if [ -x /usr/libexec/java_home ]; then
    jdk21="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
  fi
  if [ -z "$jdk21" ] || [ ! -x "$jdk21/bin/java" ]; then
    echo "AVISO: JDK 21 não encontrado (defina JAVA21_HOME). Verificação pulada."
    exit 0
  fi
fi

if ! grep -q 'version "21' < <("$jdk21/bin/java" -version 2>&1); then
  echo "ERRO: $jdk21 não é um JDK 21." >&2
  exit 1
fi

log="$(mktemp)"
trap 'rm -f "$log"' EXIT

echo "Rodando o build com o JDK em $jdk21"
if (cd "$root" && JAVA_HOME="$jdk21" ./mvnw -B -N validate >"$log" 2>&1); then
  cat "$log"
  echo "ERRO: o build passou com JDK 21." >&2
  exit 1
fi

if ! grep -q 'RequireJavaVersion' "$log" || ! grep -q 'O build exige o JDK 25.' "$log"; then
  cat "$log"
  echo "ERRO: o build falhou por outro motivo." >&2
  exit 1
fi

grep -E 'RequireJavaVersion|O build exige o JDK 25' "$log"
echo "OK: o enforcer recusou o JDK 21."
