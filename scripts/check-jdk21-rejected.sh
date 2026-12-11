#!/usr/bin/env bash
# Confere que o build recusa o JDK 21 na regra requireJavaVersion do enforcer.
#
# Procura o JDK 21 em JAVA21_HOME e, no macOS, pelo /usr/libexec/java_home.
# Sem JDK 21 na máquina, avisa e sai com 0.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"

jdk21="${JAVA21_HOME:-}"
if [ -z "$jdk21" ] && [ -x /usr/libexec/java_home ]; then
  jdk21="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
fi

if [ -z "$jdk21" ] || [ ! -x "$jdk21/bin/java" ]; then
  echo "AVISO: JDK 21 não encontrado (defina JAVA21_HOME). Verificação pulada."
  exit 0
fi

if ! "$jdk21/bin/java" -version 2>&1 | grep -q 'version "21'; then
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
