# Gatilhos do banco principal

Parte das regras do banco principal está em gatilhos: a trilha e o checkpoint só crescem, a conclusão dos controles leva a hora do banco, o outbox exige o evento de trilha e os envelopes seguem as máquinas de estado. Os papéis de runtime não mexem neles. Quem tem a credencial do `app_migrator`, dono das tabelas, ou a do administrador desliga um gatilho, o troca, o remove ou muda o corpo da função dele, e o dado passa a entrar sem a regra. A migração `V23__control_run.sql` diz isso no comentário dela.

O `worker` confere em execução se essas definições ainda são as das migrações (`ops.internal.guard`). A conferência aponta o desvio. Ela não o impede nem o desfaz.

## O que é conferido

A lista fixa está em `MainTriggers`: 25 gatilhos em 14 tabelas de `public`, com 16 funções.

| Tabelas | O que os gatilhos impõem |
|---|---|
| `envelope`, `document`, `signer`, `signing_link`, `signature_field`, `file` | Máquinas de estado e imutabilidade (`docs/dev/envelopes.md`) |
| `audit_event`, `audit_chain` | Trilha encadeada e só de acréscimo (`docs/dev/audit.md`) |
| `audit_checkpoint`, `audit_checkpoint_leaf`, `audit_anchor_halt`, `audit_anchor_halt_ack` | Checkpoint e parada da âncora só de acréscimo (`docs/dev/anchor.md`) |
| `outbox_event` | Evento de trilha correspondente (`docs/dev/outbox.md`) |
| `control_run` | Hora do banco e nenhuma remoção (`docs/dev/anchor.md`) |

De cada tabela, são lidos todos os gatilhos do `pg_trigger`, menos os internos do sistema, das chaves estrangeiras. O achado tem um de dois itens:

- `trigger`: gatilho a mais numa dessas tabelas, ou um da lista que falta ou tem outro momento, evento, nível, condição, função ou adiamento. O estado (`tgenabled`) esperado é `O`, o que o `CREATE TRIGGER` deixa: desligado (`D`), só em réplica (`R`) e sempre (`A`) são desvio.
- `trigger_function`: função de um gatilho da lista que falta, ou com outro corpo, outro `SECURITY`, outro ajuste (`proconfig`) ou outro dono. O corpo é comparado pelo SHA-256 do `prosrc`. A função usada em duas tabelas aparece nas duas.

A leitura usa a conexão do próprio `worker`, com o papel `app_worker`, e só tabelas de `pg_catalog`, que todo papel lê. Não há grant, migração nem dado de tenant envolvido.

## Quando roda e o que publica

A conferência roda na subida do `worker` e depois a cada `okei.main-trigger-guard.interval`, uma instância por vez, com a trava `main-trigger-guard` do ShedLock por até 10 minutos. O padrão é 24 h. Fora do modo local, o `worker` não sobe com o intervalo abaixo de 1 h ou acima de 1 dia (`docs/dev/anchor.md`, seção "Limites dos agendamentos de segurança"). Se outra instância está com a trava, a rodada é pulada e vale a seguinte.

Fora do modo local, o `worker` não sobe sem a conferência. Ela não é configuração automática, e `spring.autoconfigure.exclude` não a tira. Se faltar o banco ou o laço de tarefas de que ela precisa, com `okei.jobs.enabled=false` por exemplo, o `WorkerStartupCheck` recusa a subida e cita o `MainTriggerGuardJob`. A recusa é pela falta da conferência. Um achado não impede a subida: sai na métrica e no log.

| Métrica | Tipo | Rótulos |
|---|---|---|
| `okei.main.trigger.guard.findings` | gauge | `table`, uma das 14 tabelas, e `item`, `trigger` ou `trigger_function`; 1 com desvio na última conferência, 0 sem ele |
| `okei.main.trigger.guard.failures` | contador | nenhum; conferências que não chegaram ao fim |
| `okei.main.trigger.guard.last.success` | gauge | nenhum; instante da última conferência concluída, com ou sem achado |

Cada achado sai também numa linha de log `ERROR`, `main_trigger_changed: table <tabela> fails <item>`. Nem o log nem a métrica trazem a definição, o corpo, o hash ou o nome do objeto alterado, que é escolhido por quem altera. Para ver o que mudou, compare o catálogo (`\d+ <tabela>` e `\sf <função>` no `psql`) com a migração.

A falha da conferência, como o banco fora do ar, conta em `failures`, sai no log pela classe da exceção e não derruba o `worker`. A rodada seguinte tenta de novo, e até lá os gauges ficam com o último resultado. O `last.success` só existe depois da primeira conclusão do processo: a conferência não grava nada no banco, e por isso roda em toda subida. Com mais de uma instância, cada uma publica o que ela mesma viu, e basta uma com 1 para haver desvio. A regra do alerta fica no monitoramento, fora deste código, e ainda não está configurada.

## Como mudar um gatilho ou uma função da lista

A migração que cria, muda ou remove um gatilho de `public`, ou muda a função de um, leva no mesmo commit:

1. a linha em `MainTriggers`, com o SHA-256 do corpo novo se a função mudou;
2. o mesmo valor, escrito à mão, em `MainTriggerExpectations`, no teste.

O SHA-256 é o do texto entre os `$$` da função, como o banco o guarda:

```sql
SELECT encode(sha256(convert_to(prosrc, 'UTF8')), 'hex')
  FROM pg_proc WHERE oid = 'public.control_run_database_time()'::regprocedure;
```

O `MainTriggerCatalogIT` lê o catálogo do banco migrado e reprova o gatilho de `public` que não está na lista, citando o nome e a tabela. Um gatilho que a conferência não precisa vigiar entra na lista de exceção desse teste, com o motivo por escrito. Ela está vazia. Entrada sem uso, nas duas listas, também reprova.

Durante a implantação, um `worker` da versão anterior acusa a definição nova até ser trocado.

## O que ela não vê

- O dado gravado enquanto um gatilho esteve desligado e foi religado antes da rodada seguinte. A conferência olha a definição no momento da leitura, e não o que entrou na tabela.
- A janela entre duas rodadas, de até um dia no padrão. O desvio feito logo depois de uma rodada só aparece na seguinte.
- O que um superusuário faz sem mudar a definição. Com `session_replication_role = replica`, os gatilhos não disparam na sessão dele, e o catálogo continua igual.
- As outras defesas das mesmas tabelas: a função que a função do gatilho chama (`status_transition_allowed`, nas de envelope), regra (`CREATE RULE`), política de RLS, restrição e grant. Esta conferência não as lê; os testes da compilação conferem as das migrações.
- O próprio `worker` parado ou trocado. A idade do `last.success` é o que mostra a conferência que deixou de rodar.

Para a trilha, a detecção de dado alterado é do verificador e da WORM (`docs/dev/audit-verify.md`), que não dependem dos gatilhos.

## Testes

- `MainTriggersTest`: a lista do código é a escrita no teste.
- `MainTriggerGuardTest`: cada atributo mudado sozinho é desvio, sobre um catálogo simulado, e o SQL só cita `pg_catalog`.
- `MainTriggerGuardIT`: o banco migrado passa; gatilho desligado, só em réplica, trocado, removido e função alterada, com o dano mostrado antes, pelo administrador sem superusuário.
- `MainTriggerCatalogIT`: todo gatilho de `public` está numa das listas, e nenhuma entrada sobra.
- `MainTriggerGuardJobIT`: a rodada da subida com o `app_worker`, a trava entre duas instâncias, a falha e a rodada seguinte.
- `MainTriggerGuardRequiredIT`: a aplicação inteira no `worker`, com a conferência, sem ela e no modo local.
- `MainTriggerGuardConfigTest` e `MainTriggerGuardMetricsTest`: onde existe, a cadência, os limites e as séries.
