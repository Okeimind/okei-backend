#!/usr/bin/env bash
# Escolhe o commit com que o CI compara o contrato da API e o escreve na saída
# padrão, como commit=<SHA>. O andamento e os erros vão para a saída de erro.
#
# Lê as variáveis do GitHub Actions (GITHUB_EVENT_NAME, GITHUB_REF, GITHUB_SHA,
# GITHUB_BASE_REF e GITHUB_EVENT_PATH) e:
#   GH_TOKEN                 token do gh, só no push
#   CONTRACT_COMPARED_SINCE  SHA completo do commit da main em que a comparação
#                            começou; nenhuma busca passa dele para trás
#
# pull_request   a branch de destino
# push na main   o ancestral mais próximo, só pelos primeiros pais, que o CI já
#                comparou: a execução do ci.yml do push dele na main terminou em
#                success, e cada job de JOBS também. Execução em andamento não
#                conta. Sem nenhum até CONTRACT_COMPARED_SINCE, vale esse commit.
#                O push forçado reprova: um verde pode ter saído da história
# outro push     o commit anterior ou, na branch nova, a main
#
# Sai com 1, sem escrever commit nenhum, se a consulta falha, se a resposta não
# dá para ler ou está incompleta, ou se o commit não existe no clone.
set -uo pipefail

REPO="Okeimind/okei-backend"

# O job que compara e o que escolhe a referência. O segundo só existe nas
# execuções em que a comparação já fazia parte do CI.
JOBS="Build, licenças e segredos
Referência do contrato"

broken() {
  echo "ERRO: $1" >&2
  exit 1
}

chosen() {
  echo "Referência do contrato: $1 ($2)" >&2
  echo "commit=$1"
  exit 0
}

# O commit que o nome indica, desde que exista no clone.
resolve() {
  git rev-parse --verify --quiet --end-of-options "$1^{commit}"
}

# A saída de erro do gh não é repassada: ela pode trazer cabeçalho da requisição.
query() {
  gh api "repos/$REPO/$1" --hostname github.com 2>/dev/null </dev/null
}

# A execução mais recente do push do commit na main. Nada, se não houve.
# shellcheck disable=SC2016 # variáveis do jq
RUN_FILTER='
  if (.total_count | type) != "number" or (.workflow_runs | length) < .total_count
    then error("incompleto") else . end
  | if all(.workflow_runs[]; .head_sha == $sha and .repository.full_name == $repo) then .
    else error("outro commit") end
  | [.workflow_runs[] | select(.event == "push" and .head_branch == "main")]
  | if length == 0 then empty else max_by(.run_number) end
  | if (.id | type) != "number" or (.status | type) != "string"
      or (.status == "completed" and (.conclusion | type) != "string")
    then error("sem conclusão") else . end
  | [.id, .status, .conclusion // "-"] | @tsv'

# A conclusão do job na última tentativa, ou o estado dele. Nada, se ele não existe.
# shellcheck disable=SC2016 # variáveis do jq
JOB_FILTER='
  if (.total_count | type) != "number" or (.jobs | length) < .total_count
    then error("incompleto") else . end
  | if all(.jobs[]; .head_sha == $sha and (.name | type) == "string"
      and (.status | type) == "string" and (.run_attempt | type) == "number") then .
    else error("outro commit") end
  | [.jobs[] | select(.name == $name)]
  | if length == 0 then empty else max_by([.run_attempt, .id]) end
  | if .status == "completed" then .conclusion // error("sem conclusão") else .status end'

# Se o CI comparou o contrato do commit $1 e terminou verde.
compared() {
  local sha="$1" body run id status conclusion name result

  body="$(query "actions/workflows/ci.yml/runs?head_sha=$sha&per_page=100")" ||
    broken "não foi possível consultar as execuções do ci.yml no commit $sha. Rode o job de novo."
  run="$(jq -er --arg sha "$sha" --arg repo "$REPO" "$RUN_FILTER" <<<"$body" 2>/dev/null)"
  case $? in
    0) ;;
    4) # jq -e sem nenhuma saída
      [ -n "$body" ] || broken "resposta vazia nas execuções do commit $sha."
      echo "$sha: nenhuma execução do push na main" >&2
      return 1
      ;;
    *) broken "resposta inesperada nas execuções do commit $sha." ;;
  esac
  IFS=$'\t' read -r id status conclusion <<<"$run"
  if [ "$status" != completed ] || [ "$conclusion" != success ]; then
    echo "$sha: execução $id: $status, $conclusion" >&2
    return 1
  fi

  body="$(query "actions/runs/$id/jobs?filter=all&per_page=100")" ||
    broken "não foi possível consultar os jobs da execução $id. Rode o job de novo."
  while IFS= read -r name; do
    result="$(jq -er --arg sha "$sha" --arg name "$name" "$JOB_FILTER" <<<"$body" 2>/dev/null)"
    case $? in
      0) ;;
      4)
        [ -n "$body" ] || broken "resposta vazia nos jobs da execução $id."
        result=ausente
        ;;
      *) broken "resposta inesperada nos jobs da execução $id." ;;
    esac
    if [ "$result" != success ]; then
      echo "$sha: execução $id: $name: $result" >&2
      return 1
    fi
  done <<<"$JOBS"
}

# O push forçado tira commits da main, e o que só existia neles deixaria de ser
# comparado. O evento é o do próprio push também numa nova tentativa, então uma
# execução antiga é conferida com o commit anterior a ela, e não com a main de hoje.
refuse_forced_push() {
  local event before forced
  event="$(jq -er 'if (.before | type) == "string" and (.forced | type) == "boolean"
      then [.before, .forced] | @tsv else error("incompleto") end' \
    "${GITHUB_EVENT_PATH:-}" 2>/dev/null)" ||
    broken "o evento do push não diz o commit anterior ou se o push foi forçado."
  IFS=$'\t' read -r before forced <<<"$event"
  [[ "$before" =~ ^[0-9a-f]{40}$ ]] || broken "o commit anterior do evento não é um SHA."
  if [ "$forced" = true ] ||
    ! git merge-base --is-ancestor "$before" "$GITHUB_SHA" 2>/dev/null; then
    broken "push forçado na main: o commit anterior, $before, saiu da história ou o evento veio como forçado. Antes de outro push, traga-o de volta com git merge $before e envie sem forçar."
  fi
}

pushed_to_main() {
  local since="${CONTRACT_COMPARED_SINCE:-}" line commit
  [[ "$since" =~ ^[0-9a-f]{40}$ ]] ||
    broken "CONTRACT_COMPARED_SINCE precisa do SHA completo de 40 dígitos."
  command -v gh >/dev/null || broken "gh não encontrado no PATH."
  command -v jq >/dev/null || broken "jq não encontrado no PATH."

  line="$(git rev-list --first-parent "${GITHUB_SHA:-}" -- 2>/dev/null | tail -n +2)" ||
    broken "o commit ${GITHUB_SHA:-} não existe no clone."
  refuse_forced_push
  grep -qxF -- "$since" <<<"$line" ||
    broken "$since não está entre os primeiros pais de ${GITHUB_SHA:-}. O clone tem o histórico completo?"
  while IFS= read -r commit; do
    if [ "$commit" = "$since" ]; then
      chosen "$commit" "nenhum verde depois do commit em que a comparação começou"
    elif compared "$commit"; then
      chosen "$commit" "último commit da main que o CI comparou"
    fi
  done <<<"$line"
}

pushed_elsewhere() {
  local before commit
  before="$(jq -er '.before | strings' "${GITHUB_EVENT_PATH:-}" 2>/dev/null)" ||
    broken "o evento não diz o commit anterior."
  if [[ "$before" =~ ^0+$ ]]; then
    commit="$(resolve origin/main)" || broken "origin/main não existe no clone."
    chosen "$commit" "origin/main, porque a branch é nova"
  fi
  commit="$(resolve "$before")" || broken "o commit anterior $before não existe no clone."
  chosen "$commit" "commit anterior da branch"
}

case "${GITHUB_EVENT_NAME:-}:${GITHUB_REF:-}" in
  pull_request:*)
    commit="$(resolve "origin/${GITHUB_BASE_REF:-}")" ||
      broken "origin/${GITHUB_BASE_REF:-} não existe no clone."
    chosen "$commit" "origin/$GITHUB_BASE_REF"
    ;;
  push:refs/heads/main) pushed_to_main ;;
  push:refs/heads/*) pushed_elsewhere ;;
  *) broken "evento sem referência definida: ${GITHUB_EVENT_NAME:-nenhum}." ;;
esac
