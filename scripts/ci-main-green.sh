#!/usr/bin/env bash
# Diz se um commit está verde na main, pelas conclusões do GitHub Actions.
#
#   scripts/ci-main-green.sh <commit>
#
# O commit é o SHA completo, e o repositório é sempre o de REPO: o script não lê
# o remoto do clone nem o GH_REPO. Toda resposta usada precisa ser desse commit.
#
# Saídas:
#   0  verde: o ci.yml e o forbidden-terms.yml do push na main terminaram, e cada
#      job deles está em success na última tentativa
#   1  vermelho: algum job terminou de outro jeito (failure, cancelled, skipped,
#      timed_out); a mensagem diz o job e a conclusão
#   2  sem resultado: execução em andamento, execução ou job ausente
#   3  erro de consulta: sem gh ou jq, sem login, commit inexistente, resposta
#      que não dá para ler ou que é de outro commit
#
# Usa o login do gh. Precisa do gh e do jq no PATH.
set -uo pipefail

REPO="Okeimind/okei-backend"

# Nome de cada job que precisa existir. Job fora desta lista também é conferido
# quando aparece; job desta lista que não aparece nunca conta como verde.
CI_JOBS="Referência do contrato
Build, licenças e segredos
Estresse do outbox
Testes com o Compose
Build recusa o JDK 21
Resultado do CI"
TERMS_JOBS="Atribuição a IA no histórico
Varredura de termos proibidos"

red=0
missing=0

broken() {
  echo "ERRO: $1" >&2
  exit 3
}

# A saída de erro do gh não é repassada: ela pode trazer cabeçalho da requisição.
# Resposta vazia é erro, para o jq não a ler como lista vazia.
query() {
  local answer
  answer="$(gh api "repos/$REPO/$1" --hostname github.com 2>/dev/null)" || return 1
  [ -n "$answer" ] || return 1
  printf '%s\n' "$answer"
}

# Execução que vale para o commit: a do push na main. Sem ela, a mais recente de
# outro evento, que pode mostrar vermelho e nunca basta para o verde.
# shellcheck disable=SC2016 # variáveis do jq
RUN_FILTER='
  if (.workflow_runs | length) < .total_count then error("incompleto") else . end
  | if all(.workflow_runs[]; .head_sha == $sha and .repository.full_name == $repo) then .
    else error("outro commit") end
  | [.workflow_runs[] | . + {main: (.event == "push" and .head_branch == "main")}]
  | if any(.main) then map(select(.main)) else . end
  | if length == 0 then empty
    else max_by(.run_number) | [.id, .main, .status, .conclusion // "-"] | @tsv end'

# Cada job uma vez, na última tentativa.
# shellcheck disable=SC2016 # variáveis do jq
JOB_FILTER='
  if (.jobs | length) < .total_count then error("incompleto") else . end
  | if all(.jobs[]; .head_sha == $sha) then . else error("outro commit") end
  | .jobs | group_by(.name)[] | max_by([.run_attempt, .id])
  | [.status, .conclusion // "-", .name] | @tsv'

check_workflow() {
  local file="$1" required="$2"
  local body run id on_main status conclusion jobs name found job_status job_conclusion

  body="$(query "actions/workflows/$file/runs?head_sha=$sha&per_page=100")" ||
    broken "não foi possível consultar as execuções do $file. Confira o gh auth status."
  run="$(jq -er --arg sha "$sha" --arg repo "$REPO" "$RUN_FILTER" <<<"$body" 2>/dev/null)"
  case $? in
    0) ;;
    4) # jq -e sem nenhuma saída
      echo "$file: nenhuma execução para o commit"
      missing=1
      return
      ;;
    *) broken "resposta inesperada nas execuções do $file." ;;
  esac
  IFS=$'\t' read -r id on_main status conclusion <<<"$run"

  if [ "$status" != completed ]; then
    echo "$file: execução $id em andamento ($status)"
    missing=1
    return
  fi

  body="$(query "actions/runs/$id/jobs?filter=all&per_page=100")" ||
    broken "não foi possível consultar os jobs da execução $id."
  jobs="$(jq -r --arg sha "$sha" "$JOB_FILTER" <<<"$body" 2>/dev/null)" ||
    broken "resposta inesperada nos jobs da execução $id."

  local before="$red"
  while IFS=$'\t' read -r job_status job_conclusion name; do
    [ -n "$name" ] || continue
    if [ "$job_status" != completed ]; then
      echo "$file: $name em andamento ($job_status)"
      missing=1
    else
      echo "$file: $name: $job_conclusion"
      [ "$job_conclusion" = success ] || red=1
    fi
  done <<<"$jobs"

  while IFS= read -r name; do
    found="$(cut -f3 <<<"$jobs" | grep -cxF -- "$name")"
    if [ "$found" -eq 0 ]; then
      echo "$file: $name: ausente"
      missing=1
    fi
  done <<<"$required"

  if [ "$conclusion" != success ] && [ "$red" -eq "$before" ]; then
    echo "$file: execução $id: $conclusion"
    red=1
  fi
  if [ "$on_main" != true ]; then
    echo "$file: sem execução do push na main; a $id é de outro evento"
    missing=1
  fi
}

if [ $# -ne 1 ] || ! [[ "$1" =~ ^[0-9a-f]{40}$ ]]; then
  broken "uso: scripts/ci-main-green.sh <commit>, com o SHA completo de 40 dígitos."
fi
command -v gh >/dev/null || broken "gh não encontrado no PATH."
command -v jq >/dev/null || broken "jq não encontrado no PATH."

# git/commits só aceita SHA: nome de branch ou de tag não é resolvido.
sha="$(query "git/commits/$1" | jq -er .sha 2>/dev/null)" ||
  broken "commit $1 não encontrado em $REPO, ou gh sem login. Confira o gh auth status."
[ "$sha" = "$1" ] || broken "$REPO devolveu outro commit para $1."

check_workflow ci.yml "$CI_JOBS"
check_workflow forbidden-terms.yml "$TERMS_JOBS"

if [ "$red" -ne 0 ]; then
  echo "VERMELHO: $REPO $sha"
  exit 1
fi
if [ "$missing" -ne 0 ]; then
  echo "SEM RESULTADO: $REPO $sha"
  exit 2
fi
echo "VERDE: $REPO $sha"
