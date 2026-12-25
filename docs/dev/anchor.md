# Âncora da trilha

Este guia descreve o job de checkpoint do módulo `audit` (`audit.anchor`): o que ele grava, quando, em que ordem, o que faz diante da WORM, a parada persistente e como se reconhece, a verificação completa contra a WORM, a conferência diária, o modo compliance, a WORM do provedor, os alertas e as métricas, e o que a simulação local não prova. A trilha está em `docs/dev/audit.md`, o verificador em `docs/dev/audit-verify.md`, a porta do carimbo em `docs/dev/tsa.md` e a `WormPort` em `docs/dev/keystore.md`.

## Job por ambiente

Há uma âncora por ambiente: `production` e `sandbox` têm cada um a própria cadeia de checkpoints, com ids contíguos a partir de 1, a própria TSA (a de `sandbox` é a de teste), o próprio prefixo na WORM (`checkpoints/{ambiente}/`) e a própria parada. A parada ou a falha de um ambiente não impede a rodada do outro.

O job (`AnchorJob`) existe só no perfil `worker`, com o banco principal, o laço de tarefas recorrentes, uma `WormPort` e a `TimestampPort`. Roda com `@Scheduled` a cada `okei.audit.anchor.interval` e com `@SchedulerLock` do ShedLock (trava `audit-anchor`), uma rodada por ambiente, com o `Clock` injetado. Nos perfis `api`, `seal` e `validator` não há bean do job, da conferência diária nem da escrita em `checkpoints/`.

Fora do modo local, o `worker` não sobe sem as duas portas. Sem a `TimestampPort`, a recusa é a da TSA (`docs/dev/tsa.md`). Sem a `WormPort`, a recusa nomeia as propriedades do bucket da WORM do provedor que faltam, `okei.worm.provider.production.bucket` e `okei.worm.provider.sandbox.bucket`, sem trazer valor; o adaptador do provedor lê as mesmas propriedades (seção "WORM do provedor"). Não há propriedade que desligue a âncora nem as lápides: sem a `WormPort`, o job da âncora e a destruição de chaves não nascem, e o `worker` gravaria trilha sem âncora e destruiria chave sem a lápide na WORM. No modo local, a WORM é o adaptador local e pode faltar (por exemplo, sem `okei.worm.local.directory`); aí o `worker` sobe sem o job.

### Recusa de subida do worker

A conferência fica no `WorkerStartupCheck`, criado pela `WorkerStartupConfiguration`, que a `OkeiApplication` importa. Ela não está entre as configurações automáticas, e por isso `spring.autoconfigure.exclude` não a desliga. Fora do modo local, ela primeiro confere os limites dos agendamentos (seção seguinte), antes de criar qualquer bean da aplicação. O resto roda no perfil `worker`, depois de criados todos os beans e antes de qualquer tarefa agendada, e olha a presença de cada bean, sem depender do motivo da falta. Fora do modo local, confere nesta ordem:

1. a `WormPort`;
2. a `TimestampPort`;
3. o modo compliance dos buckets de `production` e de `sandbox` (seção "Modo compliance");
4. os beans da âncora (`AnchorJob` e `AnchorConferenceJob`) e das lápides (`KeyDestruction`, `TombstoneUnion`, `DestructionVerifier` e `KeyMaintenanceSchedules`) e a conferência dos gatilhos do banco principal (`MainTriggerGuardJob`, em `docs/dev/gatilhos-do-banco.md`).

A mensagem nomeia o que falta, sem valor. Os beans do item 4 precisam do banco principal e do laço de tarefas recorrentes: sem o `DataSource` ou com `okei.jobs.enabled=false`, o `worker` fora do modo local também não sobe.

Quem controla a implantação do `worker` ainda para a âncora de outros jeitos, como parar o `worker` ou trocar o artefato. Isso aparece como lacuna e alerta, sem ser impedido (seção "Riscos aceitos").

### Limites dos agendamentos de segurança

Um intervalo de anos, uma trava longa ou um `cron` desligado parariam um controle periódico sem nenhum aviso. Por isso o `worker` fora do modo local não sobe com uma destas propriedades fora do limite (`SecurityScheduleLimits`). Os limites são inclusivos:

| Propriedade | Piso | Teto |
|---|---|---|
| `okei.audit.anchor.interval` | 10 s | 1 min |
| `okei.audit.anchor.lock-at-most-for` | acima do prazo da rodada (seção "Periodicidade") | 15 min |
| `okei.audit.anchor.conference-interval` | 1 h | 1 dia |
| `okei.audit.anchor.conference-lock-at-most-for` | maior que zero | 2 h |
| `okei.audit.verify.gap-limit` | maior que zero | 1 h 15 min |
| `okei.audit.verify.max-stamp-delay` | a resolução do `genTime` mais a diferença de relógio (`docs/dev/audit-verify.md`) | 5 min |
| `okei.keystore.rewrite.retry-interval` | 1 min | 1 h |
| `okei.keystore.rewrite.lock-timeout` | 1 ms | 5 s |
| `okei.main-trigger-guard.interval` | 1 h | 1 dia |
| `okei.security.control.startup-retry-interval` | 1 min | 1 h |
| `okei.keystore.rewrite.cron` | nenhum | 1 h entre dois disparos |
| `okei.privacy.destruction-verifier.cron` | nenhum | 1 dia entre dois disparos |

A mensagem nomeia a propriedade e o limite, sem o valor configurado. Nenhum valor é corrigido: zero, negativo, vazio, texto que não é duração e `cron` inválido também recusam a subida. Um número sem unidade conta em milissegundos, então `okei.audit.anchor.interval=60` são 60 ms e fica abaixo do piso.

O `cron` é conferido nos 366 dias seguintes à subida, em UTC: conta o intervalo da subida ao primeiro disparo e os intervalos entre disparos, até o primeiro depois da janela. São recusadas a expressão `-`, que desliga o agendamento, a que não dispara na janela e a que deixa passar mais que o teto entre dois disparos. A expressão que só roda em parte do ano, como a diária só em janeiro (`0 30 3 * 1 *`) ou a que pula os dias 29 a 31, é recusada em qualquer dia de subida.

No modo local os valores são livres, e só o `worker` tem essa recusa. Ela cobre a configuração. O controle parado por outra causa, como o processo fora do ar, a trava esquecida, a TSA ou a WORM sem resposta, não é recusado: aparece pela idade da última execução concluída (seção "Alertas e métricas"). A fila de jobs não entra na tabela. `okei.jobs.enabled=false` é recusado porque tira os beans da âncora, e `okei.jobs.poll-interval` e `okei.jobs.lease` ainda não têm limite.

### Leitura da trilha

O job lê a trilha com o papel `app_worker`, sem contexto de tenant, só por duas funções de bootstrap, que devolvem tipo e id do escopo, `seq` e hash, filtrados pelo ambiente pedido:

| Função | Devolve |
|---|---|
| `list_advanced_heads(p_environment)` | As cabeças do ambiente cujo `(escopo, last_seq)` não é folha de nenhum checkpoint do mesmo ambiente, por antijunção com o índice da folha. Não há corte por instante: um evento confirmado depois da leitura com instante anterior ficaria de fora |
| `event_hash_at(p_environment, p_scope_type[], p_scope_id[], p_seq[])` | Uma linha `(ord, hash)` por posição pedida, com o hash gravado do evento ou nulo. Até 10.000 posições por chamada, com os três vetores do mesmo tamanho; fora disso, `AT006`. O job pagina as folhas |

As duas ficam na lista do `BootstrapCatalogIT` (`security-definer-functions.txt`), só o `app_worker` as executa, e o `app_api` recebe `42501`.

## Periodicidade

A cada rodada, por ambiente:

- com qualquer cabeça do ambiente que avançou, grava no máximo um checkpoint a cada 5 minutos, contados do `created_at` do último checkpoint do ambiente;
- sem cabeça que avançou, grava o checkpoint de batimento quando o último tem 1 hora ou mais: zero folhas e a raiz da lista vazia, `SHA-256("")` (`e3b0c442...b855`);
- sem nenhum checkpoint anterior no ambiente, não há batimento.

No pior caso saem 12 checkpoints por hora (288 por dia) por ambiente, e 24 por dia no mínimo.

| Propriedade | Padrão | Uso |
|---|---|---|
| `okei.audit.anchor.interval` | `1m` | Intervalo entre rodadas e espera antes da primeira |
| `okei.audit.anchor.lock-at-most-for` | `5m` | Tempo máximo da trava do ShedLock de uma rodada |
| `okei.audit.anchor.worm-timeout` | `30s` | Prazo reservado às chamadas à WORM numa rodada de um ambiente, usado só na conta da trava. O adaptador do provedor tem prazos próprios (`okei.worm.provider.connect-timeout` e `.read-timeout`, por chamada) |
| `okei.audit.anchor.conference-interval` | `1d` | Intervalo entre conferências diárias; a primeira depois da subida sai pelo que falta dele desde a última conclusão gravada |
| `okei.audit.anchor.conference-lock-at-most-for` | `1h` | Tempo máximo da trava do ShedLock de uma conferência (`audit-anchor-conference`) |

O `worker` não sobe se `lock-at-most-for` não passar da soma, nos dois ambientes, do prazo de conexão e do de leitura da TSA (`okei.tsa.connect-timeout`, 5 s, e `okei.tsa.read-timeout`, 10 s) com o `worm-timeout`. Com a trava vencida durante uma TSA lenta, outra instância começaria a mesma rodada; a escrita condicional da WORM ainda deixa só uma gravar o id, mas a trava evita a corrida. No modo de escrita sem condição do provedor, a trava é o que impede a segunda versão, e o `worm-timeout` precisa cobrir as chamadas da rodada com os prazos e as tentativas configurados no provedor.

## Checkpoint

O cabeçalho é `{created_at, environment, id, leaf_count, merkle_root, prev_checkpoint_hash}`, com `created_at` em ISO-8601 UTC até microssegundos, lido do `Clock` antes do pedido do carimbo, e `prev_checkpoint_hash` igual ao `checkpoint_hash` do anterior do mesmo ambiente (nulo só no primeiro). `checkpoint_hash = SHA-256(JCS(cabeçalho))`. O ambiente entra no cabeçalho e, por ele, no que a TSA carimba: o mesmo cabeçalho com outro `environment` dá outro `checkpoint_hash`.

A árvore é a da RFC 9162 do `Merkle`, com as folhas em ordem de escopo opaco; a prova de inclusão de cada cabeça leva à raiz carimbada. A `TimestampPort` recebe o SHA-256 dos 32 bytes do `checkpoint_hash` e o ambiente do checkpoint.

Objeto na WORM, chave `checkpoints/{ambiente}/{id com 20 dígitos}`: a JCS de `{checkpoint_hash, header, leaves, tsa_gen_time, tsa_token}`, com o carimbo em Base64 e, por folha, `hash`, `index`, `proof`, `scope` (opaco, `envelope:<id>`) e `seq`. Não tem dado de tenant. A linha do banco é igual ao objeto quando a forma JCS dela dá os mesmos bytes e ela aponta a chave e o identificador da versão. Um checkpoint de 10.000 folhas dá um objeto de cerca de 11 MB.

O carimbo pode ser conferido com uma ferramenta comum: com os 32 bytes do `checkpoint_hash` em `checkpoint-hash.bin`, o token em `checkpoint-token.der` e os certificados públicos da raiz e da intermediária, `openssl ts -verify -data checkpoint-hash.bin -in checkpoint-token.der -token_in -CAfile ca-root.pem -untrusted ca-intermediate.pem` responde `Verification: OK`. O `AnchorIT` grava esses arquivos em `okei-platform/target/anchor-openssl/`.

## Ordem: WORM antes do banco

Cada rodada, por ambiente:

1. trava do ShedLock (uma para os dois ambientes);
2. leitura da WORM: a última chave de `checkpoints/{ambiente}/` e as versões dela. Com a WORM fora do ar, a rodada termina aqui e nenhum carimbo é pedido;
3. leitura do banco, em transação curta: as paradas sem reconhecimento e o último checkpoint;
4. decisão pela tabela da seção seguinte;
5. `list_advanced_heads`, em transação curta, e a decisão pelo relógio;
6. montagem da árvore, do cabeçalho e do `checkpoint_hash`;
7. carimbo;
8. escrita na WORM só se a chave não existir;
9. linha e folhas no banco, em transação curta.

Nenhuma transação do banco fica aberta, nem conexão do pool reservada, durante o carimbo e a escrita na WORM: cada leitura e escrita do banco pega a conexão, confirma e devolve. A unicidade do id vem da escrita condicional da WORM: a rodada que perde a disputa pelo id não grava linha e termina com `KEY_TAKEN`, e a seguinte lê o anterior da WORM e segue. O adaptador também lista a chave logo antes da gravação e não grava se ela já aparece (seção "Gravação").

| Falha | Efeito |
|---|---|
| WORM fora do ar na leitura | Nada pedido nem gravado (`WORM_UNAVAILABLE`) |
| TSA fora do ar (`TimestampUnavailableException`) | Nada gravado na WORM nem no banco (`STAMP_UNAVAILABLE`); a rodada seguinte tenta de novo com o mesmo id livre. A lacuna aparece no verificador e na conferência diária |
| TSA recusa ou carimbo que não confere (`TimestampRejectedException`, `InvalidTimestampException`) | Um pedido só na rodada, sem repetir; log `ERROR` com a classe e a métrica da porta (`okei.tsa.requests`); nada gravado (`STAMP_REFUSED`). A rodada seguinte, no intervalo do job, pede de novo |
| Escrita na WORM recusada depois do carimbo | Nada no banco |
| Queda depois do carimbo e antes da WORM | O carimbo se perde e o id segue livre |
| Queda depois da WORM e antes do banco | O objeto fica sem a linha; a rodada seguinte regrava a linha a partir dele |

Este job não passa pela fila de jobs. A regra de três fases dos jobs da fila (trabalho de banco, chamada externa sem transação e conclusão), que o `JobRunner` ganha em outra entrega, vale para os jobs da fila; aqui as fases já ficam separadas no próprio job. O tempo da chamada à TSA e o da escrita na WORM saem na linha de log da rodada (`stamp_ms`, `worm_ms`), só como registro.

## O anterior vem da WORM

Antes de montar o checkpoint N, o job compara o último do banco com a última chave da WORM e com a versão mais antiga dela:

| Estado | O job |
|---|---|
| Último do banco igual à última chave | Segue |
| Falta no banco só o último da WORM, e o anterior confere com o objeto dele | Regrava a linha e as folhas a partir do objeto, emite `anchor_restored_from_worm` e confere cada folha contra o hash gravado do evento no `seq` dela (`event_hash_at` em lote), na mesma transação. Conferindo, grava o seguinte na mesma rodada; senão, grava a parada no mesmo `COMMIT`, emite `anchor_divergence` e para |
| Faltam no banco dois ou mais do fim, até todos | Para com `anchor_divergence`; a escrita condicional da WORM recusa reusar o id que sobrou livre |
| Último do banco diferente do objeto da mesma chave (por exemplo, refeito com carimbo novo) | Para com `anchor_divergence` |
| Banco com checkpoint que a WORM não tem | Para com `anchor_divergence` |
| Chave ou objeto da WORM fora do formato | Para com `anchor_divergence` |
| Chave com mais de uma versão | Para com `anchor_extra_version` |

A regravação faz o próprio `COMMIT` antes de o job montar o seguinte: uma queda depois dela não deixa dois checkpoints faltando no banco. Em toda rodada que grava depois de regravar, o resultado traz a restauração antes do checkpoint seguinte.

### A conferência depois de regravar é parcial

A conferência das folhas do checkpoint regravado é um sinal barato: ela compara o hash gravado do evento no `seq` da folha, sem recalcular a cadeia. Dois casos passam por ela, e o `AnchorWormRestoreIT` mostra os dois passando no job e reprovando no verificador da cadeia:

- o conteúdo de um evento da folha alterado sem recalcular o hash: o job regrava, registra a restauração e segue; o verificador reprova com `HASH_MISMATCH`;
- outro escopo, coberto só pelo checkpoint anterior, reescrito de forma consistente: o job regrava e segue; o verificador reprova com `ANCHORED_HEAD_MISMATCH`.

Quem decide é a verificação completa contra a WORM, que chama esse verificador.

## Parada persistente

No job, toda `anchor_divergence` e toda `anchor_extra_version` gravam uma linha em `audit_anchor_halt`, em transação curta, com o ambiente, o motivo, o id do checkpoint e o instante. Motivos, conjunto fechado: `checkpoint_differs`, `checkpoints_missing`, `database_ahead`, `restored_leaf_mismatch`, `extra_version` e `worm_object_invalid`. Na conferência diária, só a divergência de conteúdo grava parada (`checkpoint_differs` ou `database_ahead`); o `anchor_extra_version` e o `anchor_divergence` com o motivo `worm_not_compliant` só alertam, todo dia, e reprovam na verificação completa (seção "Conferência diária").

Enquanto houver parada sem reconhecimento, o job não grava nenhum checkpoint daquele ambiente. A parada vale além da rodada: a rodada seguinte, outra instância e um reinício do `worker` a encontram no banco. Em cada rodada parada, o job reemite o alerta de cada parada e repete a conferência das folhas do checkpoint regravado da WORM (`anchor halt recheck` no log). Sem a parada, a rodada seguinte ao caso do último apagado com um evento alterado encontraria o banco igual à WORM e gravaria o próximo checkpoint sobre a cadeia reescrita.

### Como se reconhece

O reconhecimento é uma linha em `audit_anchor_halt_ack`, com o ambiente, o id da parada, o id do operador (obrigatório) e o instante. Só a operação insere, com a credencial administrativa do banco e pelo runbook, depois de investigar a divergência com a verificação completa:

```sql
INSERT INTO public.audit_anchor_halt_ack (environment, halt_id, operator_id, acknowledged_at)
VALUES ('production', '<id da parada>', '<id do operador>', now());
```

Nenhum papel de runtime tem `INSERT` nessa tabela; o `app_worker` só a lê. Depois do reconhecimento, a rodada seguinte relê a WORM e o banco; se a divergência continuar, grava uma parada nova na mesma rodada. A parada de um ambiente não para o outro.

Com mais de uma versão na última chave, o reconhecimento não destrava o ambiente. A segunda versão fica na WORM até o fim da retenção, e cada rodada depois de reconhecer a encontra e grava outra parada com `extra_version`. Nenhum comando de hoje libera a âncora desse ambiente: ele fica sem checkpoint novo, e a trilha continua sendo gravada no banco sem âncora. O operador investiga as duas versões, compara a mais antiga com a linha do banco e mantém o alerta aberto.

Podem existir duas paradas pendentes da mesma divergência, com o mesmo motivo e o mesmo id, quando o job e a conferência diária a encontram ao mesmo tempo. O operador reconhece todas as paradas pendentes do ambiente: enquanto restar uma, o job não grava.

## Tabelas e papéis

| Tabela | `app_worker` | Outros papéis de runtime |
|---|---|---|
| `audit_checkpoint`, `audit_checkpoint_leaf` | `SELECT`, `INSERT` | nada |
| `audit_anchor_halt` | `SELECT`, `INSERT` | nada |
| `audit_anchor_halt_ack` | `SELECT` | nada |
| `control_run` | `SELECT`, `INSERT` em `control` e `environment`, `UPDATE` em `conclusions` | nada |

Nenhum papel de runtime tem `UPDATE`, `DELETE` nem `TRUNCATE` nas quatro primeiras. O gatilho `audit_checkpoint_immutable` recusa os três em `audit_checkpoint` e `audit_checkpoint_leaf`, e o `audit_anchor_halt_immutable` recusa os três em `audit_anchor_halt` e `audit_anchor_halt_ack` (`AT005`), também para o dono e o administrador: ninguém apaga uma parada nem troca o operador de um reconhecimento pelo SQL comum. O limite vale para as cinco tabelas: o dono desliga o gatilho (`ALTER TABLE ... DISABLE TRIGGER`), e o superusuário passa por ele com o modo réplica (`SET session_replication_role = replica`). Com a parada apagada assim, o job volta a gravar; quem detecta é a WORM, na verificação completa. Nenhuma das cinco tem dado de tenant. A `control_run` está na subseção "Conclusão gravada e primeira rodada depois da subida".

## Alertas e métricas

| Métrica | Tipo | Rótulos |
|---|---|---|
| `okei.anchor.alerts` | contador | `alert` (`anchor_gap`, `anchor_divergence`, `anchor_extra_version`, `anchor_restored_from_worm`) e `environment`, nenhum outro |
| `okei.anchor.halted` | gauge | `environment`; 1 com parada sem reconhecimento, 0 sem ela |
| `okei.anchor.checkpoint.last.success` | gauge | `environment`; instante do último checkpoint gravado |
| `okei.anchor.conference.last.success` | gauge | `environment`; instante da última conferência diária concluída |

O job emite `anchor_divergence`, `anchor_extra_version` e `anchor_restored_from_worm`, como métrica e como uma linha de log `WARN` (`anchor alert: alert=... environment=... checkpoint_id=... reason=...`). A conferência diária emite `anchor_divergence` (com a parada, motivo `checkpoint_differs` ou `database_ahead`; ou sem parada, motivo `worm_not_compliant`), `anchor_extra_version` (motivo `extra_version`) e `anchor_gap` (motivo `none`), na mesma linha de log, e o gauge acompanha a parada que ela grava. O log traz o ambiente, o id do checkpoint e o motivo; nunca o objeto, o carimbo, os escopos, a chave da WORM nem o payload. Cada rodada grava uma linha `anchor round` com o ambiente, o resultado, o id e as durações. A ligação ao canal de alertas segue o padrão do monitoramento.

### Última execução concluída de cada controle

Os alertas acima saem do próprio job, e um job que não roda não emite nada. Por isso cada controle periódico publica o instante da última execução concluída, em segundos desde a época, e quem calcula a idade é o monitoramento, fora do `worker`:

| Controle | Métrica | Rótulo | Quando avança | Depois da subida |
|---|---|---|---|---|
| Checkpoint | `okei.anchor.checkpoint.last.success` | `environment` | Na rodada que grava um checkpoint, inclusive o de batimento | O `created_at` do último checkpoint do ambiente no banco |
| Conferência diária | `okei.anchor.conference.last.success` | `environment` | Na conferência que chega ao fim, com ou sem alerta | O `concluded_at` do ambiente na `control_run` |
| Reescrita do keystore | `okei.keystore.rewrite.round.last.success` | nenhum | Quando a última partição da rodada do dia é reescrita | O estado gravado no keystore (`docs/dev/keystore.md`) |
| Ciclo de WAL do keystore | `okei.keystore.wal.cycle.last.success` | nenhum | Na conclusão do ciclo | O `succeeded_at` gravado no keystore |
| Verificador de destruição | `okei.privacy.destruction.verifier.last.success` | nenhum | Na verificação agendada que lê todas as fontes, com ou sem achado | O `concluded_at` na `control_run` |

A conferência dos gatilhos do banco principal publica o `okei.main.trigger.guard.last.success`, sem rótulo. Ela roda em toda subida, não grava na `control_run` e não entra no contador de relógio desta seção. No alerta de idade abaixo, o teto dela é de 27 h (`docs/dev/gatilhos-do-banco.md`).

Execução que falha, para, é interrompida ou não tem nada a fazer não mexe no valor. A rodada do checkpoint que termina em `IDLE` também não: com cabeça nova ou com o batimento, um checkpoint sai pelo menos de hora em hora, e é a gravação que se mede. O checkpoint achado no banco e conferido com a WORM, gravado por outra instância ou regravado depois de uma queda, conta com o `created_at` dele. Um `created_at` no futuro não é publicado: até ele passar nenhum outro checkpoint é devido, e a âncora parada pareceria recente.

Nenhuma dessas séries publica um instante no futuro. Uma conclusão marcada com o relógio adiantado guarda também a idade pelo relógio monotônico, e depois da correção a série mostra o instante verdadeiro dela. A conclusão seguinte volta a contar. O contador `okei.security.control.clock.anomaly`, com o rótulo `control` (`checkpoint`, `conference`, `keystore_rewrite`, `keystore_wal_cycle` ou `destruction_verifier`), soma um a cada execução que acha um instante gravado mais de 1 minuto no futuro, com uma linha de log sem o instante. Na reescrita e no ciclo de WAL, esse instante conta como prazo vencido, e o controle roda (`docs/dev/keystore.md`).

A tolerância é de 1 minuto, fixa no código (`ClockAnomaly.TOLERANCE`), porque os relógios de duas instâncias nunca marcam a mesma hora. Um instante até 1 minuto à frente vale agora: não conta anomalia, não vence prazo, e a série publica agora. Ela vale só para os controles desta lista. A janela e a ordem dos `genTime` da âncora seguem os limites do verificador, como `okei.audit.verify.max-stamp-delay`.

Uma parada por relógio adiantado continua, e nela o que avisa é a idade da série: a âncora não grava outro checkpoint até a data do último passar. O relógio da aplicação adiantado não prende a trava das tarefas agendadas: ela é gravada, conferida e solta com a hora do banco, com a sessão em UTC, e a tabela `shedlock` não recebe instante da aplicação. O relógio do próprio banco adiantado grava uma trava no futuro, que a tentativa seguinte corta para o teto da tarefa (seção "Trava presa e o pior tempo sem rodar").

Antes da primeira conclusão conhecida a série não existe, e ela nunca vale zero, que seria lido como uma idade de décadas. Com o banco ou o keystore fora do ar na subida, a série aparece na primeira rodada que os ler. Os gauges só existem no `worker`. Com mais de uma instância, cada uma publica o que ela mesma concluiu, e vale o maior valor entre elas. Nenhum traz chave de objeto, `key_ref`, id de checkpoint, carimbo nem escopo.

O alerta sobre essas séries é o `security_control_stale`, com os rótulos `control` e `environment`. Ele é avaliado no monitoramento, fora deste código, e ainda não está configurado. A regra é:

- dispara quando a idade da última conclusão passa do teto do controle mais a margem: 1 h 15 min para o checkpoint, 27 h para a conferência e o verificador, 24 h para a reescrita e o ciclo de WAL;
- a idade é a da conclusão gravada, que atravessa o reinício. Só o controle que nunca concluiu fica sem série, e nesse caso a regra usa no lugar a idade da subida do processo, pelo `process.start.time` que o Micrometer já publica;
- a ausência por mais de 15 min só conta na série da subida do `worker`, que mostra se ele está vivo. A da conferência e a do verificador saem do banco na subida e só faltam até a primeira conclusão deles;
- o reinício em laço, que nunca deixaria a idade da subida crescer, é o `worker_restart_loop`: mais de 3 mudanças do `process.start.time` do `worker` em 1 h.

O `anchor_gap` e o `keystore_wal_cycle_overdue` continuam como estão: dizem o que aconteceu, e o `security_control_stale` diz que nada está acontecendo.

### Conclusão gravada e primeira rodada depois da subida

A conferência diária e o verificador de destruição rodam uma vez por dia e não deixam outro rastro no banco. A última conclusão de cada um fica na tabela `control_run`, do banco principal, sem tenant:

| Coluna | Conteúdo |
|---|---|
| `control` | `anchor_conference` ou `destruction_verifier` |
| `environment` | `production` ou `sandbox` para a conferência; `all` para o verificador, que não é por ambiente |
| `concluded_at` | Instante da última conclusão, do relógio do banco |
| `conclusions` | Quantas vezes o controle concluiu |

O `worker` só diz qual controle concluiu. Quem põe o instante é o gatilho `control_run_database_time`, com a hora do banco, e ele recusa, também do dono e do administrador, um instante trazido por quem grava (`CR001`) e uma contagem que não avance de um em um (`CR002`). O `control_run_no_removal` recusa apagar ou esvaziar a tabela (`CR003`). Um `worker` com a hora errada não grava uma conclusão no futuro. Se o relógio do próprio banco estava adiantado e foi corrigido, a linha é lida como vencida, conta uma anomalia, e a conclusão seguinte a corrige. A trava gravada com o mesmo relógio adiantado segura essa conclusão por no máximo o teto dela mais 1 minuto, contados do corte (seção "Trava presa e o pior tempo sem rodar").

Quem tem a credencial do administrador desliga o gatilho da `control_run` ou troca o corpo da função dele e grava uma conclusão no futuro. O `worker` confere em execução a definição dos dois gatilhos, na subida e uma vez por dia, e aponta a troca (`docs/dev/gatilhos-do-banco.md`). A conclusão gravada com o gatilho desligado e religado entre duas rodadas não é apontada.

- A conferência grava a linha do ambiente dela quando chega ao fim, com ou sem alerta. Com a WORM fora do ar ou com erro, não grava.
- O verificador grava quando a tarefa agendada termina, com ou sem achado. A verificação rodada à mão, no fim de um lote do expurgo ou no runbook, não grava nem mexe na série: ela não prova que o agendador está vivo.
- A gravação é um comando só, fora das chamadas à WORM e ao keystore. Se falhar, o controle continua valendo, o log leva a classe da exceção, e a série avança com o relógio da aplicação. A linha fica velha, e a próxima subida roda o controle mais cedo.

Na subida, a série dos dois controles sai dessa tabela. Com a aplicação pronta, o `worker` agenda a primeira rodada de cada um numa thread própria:

- sem conclusão gravada, com ela vencida ou com data no futuro, roda na hora;
- com conclusão recente, espera só o que falta do intervalo: `okei.audit.anchor.conference-interval` para a conferência, e o maior tempo entre dois disparos do `okei.privacy.destruction-verifier.cron` para o verificador.

O tempo decorrido é calculado pelo banco, na consulta que lê a linha. Um `worker` que reinicia a cada 20 h roda os dois controles 4 h depois de cada subida, e a idade não passa do intervalo. A rodada usa a mesma trava do ShedLock da agendada, e quem a obtém confere antes se outra instância já concluiu: duas subidas juntas dão uma execução só. Uma rodada demorada ou com falha não segura nem derruba a subida.

Na parada do `worker`, a rodada da subida em andamento é interrompida, e a parada espera por até 10 segundos ela terminar, com o banco ainda aberto, para que solte a trava. Os 10 segundos valem para os dois controles juntos e começam depois da parada em fases do Spring (`spring.lifecycle.timeout-per-shutdown-phase`). Só então o banco fecha. O prazo que a implantação dá ao processo antes de matá-lo precisa cobrir a soma; morto antes, é uma queda.

A rodada da subida que termina sem uma conclusão nova se repete a cada 15 minutos (`okei.security.control.startup-retry-interval`), com a mesma trava, até a contagem `conclusions` passar da que a subida leu. É o caso da trava com outra instância ou presa por uma queda e da rodada que falhou. Com o banco fora do ar na subida, a leitura inicial é que se repete, porque sem ela não há com que comparar. Depois da conclusão nova, a repetição para; se o controle concluiu por outro caminho, para sem rodar. Cada repetição agendada deixa no log `control startup run`, com o controle, o ambiente e `result=retry_scheduled`.

O agendamento normal não muda com a repetição: a conferência a cada intervalo contado da subida, e o verificador no `cron`. Não há propriedade que desligue a rodada da subida nem a repetição.

### Trava presa e o pior tempo sem rodar

Com o relógio do banco certo, nenhuma trava é gravada além de agora mais o teto da tarefa. Antes de cada tentativa, o `worker` corta para agora mais esse teto a trava da tarefa que passa dele (`SchedulerLocks`), com a hora do banco. O corte vai até o teto, e não até agora, porque quem tomou a trava com o relógio adiantado pode ainda estar rodando. A trava dentro do teto e a já vencida ficam como estão. Isso vale para toda tarefa com trava.

O teto é o maior prazo que a subida aceita na propriedade da trava (seção "Limites dos agendamentos de segurança"), e não o prazo configurado. Nas travas fixas no código, é a própria constante. Por isso instâncias com prazos diferentes no ar, como numa implantação gradual, não cortam a trava em uso uma da outra.

Quem corta a trava ainda não consegue tomá-la, e agenda uma tentativa única para 1 minuto depois do novo prazo, com a mesma trava. Se ela encontrar a trava tomada de novo, não se repete, e o agendamento normal não muda. A tentativa fica na memória da instância: se o `worker` reiniciar antes, valem a rodada da subida e o agendamento normal.

Cada corte soma um no contador `okei.scheduler.lock.clock.anomaly`, com o rótulo `task`, e deixa uma linha de log com o nome da tarefa, sem o instante nem o prazo. Se o próprio corte falha, o log leva a classe da exceção, e a trava é tentada mesmo assim. A tentativa agendada sai como `scheduler lock retry scheduled`, e a que falha, como `scheduler lock retry failed`. A parada do `worker` descarta a tentativa que espera e interrompe a que roda; isso não é falha, e quando deixa linha ela é `scheduler lock retry ended by the shutdown`, em INFO.

O pior tempo sem rodar depois de corrigido o relógio, contado da primeira tentativa, é o teto da trava mais 1 minuto:

| Tarefa (`task`) | Teto da trava | Pior tempo sem rodar |
|---|---|---|
| `audit-anchor` | 15 min (`okei.audit.anchor.lock-at-most-for`) | 16 min |
| `audit-anchor-conference` | 2 h (`okei.audit.anchor.conference-lock-at-most-for`) | 2 h 1 min |
| `keystore-rewrite` | 30 min | 31 min |
| `destruction-verifier` | 30 min | 31 min |
| `main-trigger-guard` | 10 min | 11 min |

A primeira tentativa de um controle diário é a do horário dele, ou a da subida do `worker`, se ele estiver vencido.

Os casos em que a trava segura uma tarefa, ou a solta antes da hora:

- **Queda, ou parada que não terminou a tempo, no meio da rodada.** A trava fica presa pelo prazo configurado, sem corte. Um controle diário vencido roda pela repetição da subida, em até 1 h 15 min na conferência e 45 min no verificador, com os prazos padrão. Se nenhuma instância subir depois da queda, ele espera o agendamento normal.
- **Relógio do banco adiantado e depois corrigido.** A trava fica no futuro, a tentativa seguinte a corta, e a tarefa roda no tempo da tabela.
- **Relógio do banco atrasado e depois corrigido para a frente.** A trava vence antes da hora, e outra instância pode rodar a mesma tarefa junto, uma vez só. Isso é próprio de trava por tempo, e o corte não muda a trava vencida. Cada tomada da trava grava em `locked_by` o nome da máquina e um sufixo aleatório próprio. Por isso a primeira rodada, ao terminar, não solta a trava da segunda, nem no mesmo processo (a da subida e a agendada) nem em outro com o mesmo nome de máquina, e uma terceira não entra. O sufixo só serve para isso: o corte e a consulta abaixo procuram a trava pelo nome da tarefa e pelo prazo, qualquer que seja o dono. A reescrita tem a trava da própria partição, e a conferência e o verificador só leem e gravam a conclusão. No checkpoint, a rodada lista a chave antes de gravar e não grava se ela já aparece na listagem, e a escrita condicional recusa a segunda gravação quando as duas a listam vazia: o ambiente segue. Num provedor sem a condição (`unconditional`), ou que a aceita e a ignora, a listagem estreita a corrida, sem fechá-la: se as duas listam a chave vazia, as duas gravam, e a segunda versão gera `anchor_extra_version` e a parada do ambiente, e reconhecer a parada não o destrava (seção "Como se reconhece"). É raro, não tira a integridade da trilha e aparece pelo alerta.

O corte à mão, no banco principal, faz o mesmo que o `worker` faz sozinho. Fica só para o caso de um defeito impedir o corte, que aparece no log como `scheduler lock limit failed`. Rode com o papel `app_worker`. Entre os papéis da aplicação, só ele e o `app_seal` têm `UPDATE` na `shedlock`; o `app_ops` não tem. Antes, confira com `SELECT now()` que o relógio do banco já está certo.

Conferência diária:

```sql
UPDATE public.shedlock SET lock_until = now() + interval '2 hours'
WHERE name = 'audit-anchor-conference' AND lock_until > now() + interval '2 hours';
```

Verificador de destruição:

```sql
UPDATE public.shedlock SET lock_until = now() + interval '30 minutes'
WHERE name = 'destruction-verifier' AND lock_until > now() + interval '30 minutes';
```

O intervalo é o teto da trava da tarefa, da tabela acima, também quando o prazo configurado é menor. O corte vai até ele, e não até agora, porque uma instância pode ainda estar rodando com a trava. O `now()` vale em qualquer fuso da sessão, porque a coluna guarda o instante com fuso.

`UPDATE 1` diz que a trava estava presa, e `UPDATE 0`, que não estava. Depois do corte, reinicie o `worker`: a rodada vencida sai pela repetição da subida, quando o prazo passa. Sem reiniciar, ela espera o agendamento normal. Para as outras tarefas, o comando é o mesmo com o nome e o teto de cada uma.

## Verificação completa contra a WORM

A verificação completa (`WormVerifier`, em `audit.anchor`) é a do modo só com o banco (`docs/dev/audit-verify.md`) mais a WORM, por ambiente. Ela parte da listagem de `checkpoints/{ambiente}/` e exige igualdade nos dois sentidos entre as chaves e as linhas do banco do mesmo ambiente; depois roda as conferências do modo só com o banco, com os achados da WORM e do carimbo juntos no checkpoint de mesmo id. O checkpoint com algum desses achados deixa de conferir, e os eventos cobertos por ele saem reprovados.

| Motivo | Quando |
|---|---|
| `WORM_KEY_MISSING` | Falta a chave do id entre 1 e a última chave do ambiente, por exemplo quando uma chave fora de sequência foi gravada sem passar pelo job |
| `CHECKPOINT_MISSING_IN_DATABASE` | A WORM tem a chave e o banco não tem a linha, como no último checkpoint apagado |
| `CHECKPOINT_DIFFERS_FROM_WORM` | A linha do banco difere da versão mais antiga da chave (bytes da forma JCS, chave e versão) |
| `CHECKPOINT_MISSING_IN_WORM` | O banco tem a linha e a WORM não tem a chave |
| `WORM_EXTRA_VERSION` | A chave tem mais de uma versão |
| `WORM_NOT_COMPLIANT` | Alguma versão da chave fora do modo compliance, ou com retenção que acaba antes do `created_at` mais `okei.worm.minimum-retention` |
| `STAMP_UNTRUSTED_TSA` | O certificado que assinou o carimbo guardado não encadeia às âncoras de confiança do ambiente |
| `STAMP_INVALID_SIGNATURE` | A assinatura do carimbo guardado não confere |
| `STAMP_INVALID_TSA_CERTIFICATE` | O certificado da TSA não tem só o uso `timeStamping` crítico, está fora da validade no `genTime` ou não é o referido nos atributos assinados |

O carimbo guardado em cada linha é conferido sem rede pela `StoredTimestampCheck` (raiz de `shared`), implementada em `shared.adapters.tsa` pelo `StoredTimestampVerifier` sobre o mesmo verificador de resposta da `TimestampPort`, com as mesmas âncoras de `okei.tsa.{ambiente}.trust-anchors`: assinatura, ligação do certificado ao atributo assinado, uso `timeStamping` crítico e validade no `genTime`, cadeia até as âncoras no `genTime` e resumo. O contrato da `TimestampPort` não muda, e a revogação do certificado da TSA continua fora. O carimbo da TSA de teste, que é a de `sandbox`, reprova num checkpoint de `production`. O nonce, a política e o desvio são do pedido e ficam fora: o token guardado não tem pedido.

O relatório sai no modo `WITH_WORM`, com `stamp_signature_checked: true` e sem `not_covered`: os três limites do modo só com o banco (`RESTAMPED_CHECKPOINT`, `DELETED_LAST_CHECKPOINTS` e `STAMP_FROM_ANOTHER_KEY`) são cobertos aqui, pela comparação com a WORM e pela conferência do carimbo. O relatório do modo só com o banco continua com os três.

O perito roda a verificação completa com a mesma conexão administrativa somente leitura do modo só com o banco e com a WORM do ambiente:

```java
VerificationReport report =
    WormVerifier.over(connection, worm, storedTimestampCheck, WormCompliance.from(environment),
            VerifierOptions.defaults(), clock)
        .verify("production", ScopeSelection.all());
```

O banco é lido antes da WORM. Com o job rodando, um checkpoint gravado durante a verificação pode sair como `CHECKPOINT_MISSING_IN_DATABASE` no último id; a verificação se repete, ou roda com o `worker` parado. A WORM é lida com a transação somente leitura do perito aberta, numa conexão dele, fora do pool do `worker`.

## Conferência diária

A conferência diária (`AnchorConference`, agendada pelo `AnchorConferenceJob`) roda no `worker`, sem tenant, com o ShedLock (trava `audit-anchor-conference`) e o `Clock` injetado, uma vez a cada `okei.audit.anchor.conference-interval`, por ambiente. Não chama a TSA, e cada leitura do banco é uma transação curta, fora das chamadas à WORM.

- Lista as versões de todas as chaves de `checkpoints/{ambiente}/`: chave com mais de uma versão gera `anchor_extra_version`; versão fora do modo compliance gera `anchor_divergence` com o motivo `worm_not_compliant`.
- Compara com a versão mais antiga da chave cada checkpoint gravado no banco desde a conferência anterior. Linha diferente do objeto gera `anchor_divergence` e grava a parada `checkpoint_differs`; linha sem chave, a parada `database_ahead`. A parada vale só no ambiente em que ocorreu, e o job para de gravar nele até o reconhecimento. A retenção de cada versão desses checkpoints precisa ir até o `created_at` mais o prazo; em modo compliance ela não encurta, e a data conferida uma vez continua valendo.
- Intervalo acima de `okei.audit.verify.gap-limit` (1 h 15 min) entre os `genTime` de checkpoints consecutivos gera `anchor_gap`, sem parada.

"Desde a conferência anterior" sai da marca, guardada em memória por ambiente: o último id conferido sem divergência de conteúdo. A marca não passa de um id com divergência, mesmo com ids íntegros depois dele. Fica onde está enquanto a divergência existir, e a conferência repete o alerta a cada rodada até o operador corrigir a linha e reconhecer a parada. A parada pendente não é gravada de novo; reconhecida sem a linha corrigida, a conferência seguinte grava outra. O `anchor_extra_version` e o `worm_not_compliant` não seguram a marca. A primeira conferência depois da subida compara todos os checkpoints do ambiente; com mais de uma instância, cada uma tem a própria marca. Com a WORM fora do ar, a conferência não confere nada e a marca fica.

A conferência diária não percebe linha de checkpoint apagada do banco quando a chave segue na WORM, nem depois de reiniciar o `worker`; só a verificação completa a vê, com `CHECKPOINT_MISSING_IN_DATABASE`. A conferência de uma instância só compara os checkpoints gravados depois da marca: a troca de um checkpoint que ela já conferiu, abaixo da marca, só aparece na primeira conferência de uma instância nova, depois de reiniciar o `worker`, ou na verificação completa. O job da âncora só percebe a falta ou a troca no fim da sequência (seção "O anterior vem da WORM").

## Modo compliance

A `WormPort` tem duas consultas só de leitura: a retenção de uma versão (`retention(chave, versão)`, modo e fim) e a configuração de bloqueio do bucket de um ambiente (`bucketLock(WormEnvironment)`, modo e retenção padrão). Há um bucket por ambiente; a retenção da versão chega pela chave, que já traz o ambiente. A regra fica em `WormCompliance` (raiz de `shared`).

| Propriedade | Padrão | Uso |
|---|---|---|
| `okei.worm.minimum-retention` | nenhum | Prazo mínimo de retenção de cada versão, contado do `created_at`, e da retenção padrão de cada bucket. Obrigatória fora do modo local |
| `okei.worm.provider.production.bucket` | nenhum | Bucket da WORM do provedor em `production`; lida pelo adaptador do provedor e nomeada na recusa de subida sem `WormPort` |
| `okei.worm.provider.sandbox.bucket` | nenhum | O mesmo para `sandbox` |

Na subida do `worker` fora do modo local, depois de criados os beans e antes de qualquer tarefa agendada, o `WorkerStartupCheck` confere o bucket de `production` e o de `sandbox`: basta um sem bloqueio de objeto (`no_object_lock`), em modo governance (`governance_mode`), sem retenção padrão ou com ela menor que o prazo (`short_retention`), ou no modo simulado (`simulated_outside_local_mode`) para a subida ser recusada, com o ambiente recusado e o motivo na mensagem, sem valor. Sem o prazo, a subida também é recusada, com a propriedade nomeada. A verificação completa reprova com `WORM_NOT_COMPLIANT` e a conferência diária alerta.

O adaptador local reporta o modo simulado (`SIMULATED`), sem data, nas duas consultas; ele vale só no modo local decidido pelo `LocalEnvironmentGuard` (perfil `local` ou `test` e `okei.environment` igual a `local` ou `test`, juntos). A recusa da subida sem o modo de escrita configurado é do adaptador do provedor, descrito a seguir.

## WORM do provedor

O `S3WormAdapter` (`shared.adapters.worm`) é a `WormPort` sobre a API S3 com Object Lock. Existe só fora do modo local, nos perfis `api`, `worker` e `seal`, quando alguma das propriedades abaixo tem valor. Com só parte das obrigatórias, a aplicação não sobe, e a mensagem nomeia as que faltam, sem valor. O `validator` não tem o bean, e o `ArchitectureTest` recusa o pacote no alcance dele. A simulação em diretório continua só no modo local.

| Propriedade | Padrão | Uso |
|---|---|---|
| `okei.worm.provider.endpoint` | nenhum | Endereço da API S3 do provedor. Use `https`; o adaptador aceita `http`, que os testes usam no loopback |
| `okei.worm.provider.region` | nenhum | Região da assinatura das requisições |
| `okei.worm.provider.access-key`, `okei.worm.provider.secret-key` | nenhum | Credencial da identidade que grava na WORM, separada da dos documentos |
| `okei.worm.provider.production.bucket` | nenhum | Bucket de `production` |
| `okei.worm.provider.sandbox.bucket` | nenhum | Bucket de `sandbox`, diferente do de `production` |
| `okei.worm.provider.write-mode` | nenhum | `conditional` ou `unconditional` (seção "Gravação") |
| `okei.worm.provider.path-style-access` | `false` | Bucket no caminho da URL, para o endereço que não aceita o bucket no nome do host |
| `okei.worm.provider.connect-timeout` | `5s` | Prazo para abrir a conexão |
| `okei.worm.provider.read-timeout` | `20s` | Prazo de cada tentativa depois de aberta a conexão, até o fim da resposta |
| `okei.worm.provider.read-attempts` | `3` | Tentativas de cada leitura, listagem e consulta, de 1 a 10. A gravação tem sempre uma |

Nada disso é lido de `okei.storage.s3`: a identidade, os buckets e as permissões da WORM são outros.

### Bucket por ambiente

O segundo segmento da chave escolhe o bucket: `checkpoints/production/...` e `tombstones/production/...` vão ao de `production`. A chave com outro segmento é recusada por todas as operações, sem requisição. O prefixo que traz o ambiente inteiro (`checkpoints/production/`) lista só o bucket dele; qualquer outro (`tombstones/`, ou vazio) lista os dois e junta em ordem crescente.

Uma chave de um ambiente achada no bucket do outro só pode ter sido gravada fora da aplicação. Ela não é devolvida, e o adaptador registra `worm bucket holds keys of another environment`, com o ambiente do bucket e a contagem, sem a chave.

A retenção padrão de cada bucket precisa ser maior ou igual à maior retenção do ambiente dele, porque checkpoints e lápides ficam no mesmo bucket.

### Gravação

A gravação não manda modo nem data de retenção: vale a retenção padrão do bucket, e a identidade do `worker` não precisa da permissão de mudar retenção. O modo de escrita diz só se vai a condição de gravar apenas se a chave não existir (`If-None-Match: *`):

- `conditional`: o provedor atende a escrita condicional e recusa a chave que já existe;
- `unconditional`: o provedor não atende, e uma segunda gravação criaria uma versão nova.

Não há valor padrão. O valor sai do item (d) da sonda rodada no provedor do ambiente (seção "Sonda de Object Lock"). A aplicação não descobre sozinha, porque descobrir exige gravar, e o que se grava em modo compliance não se apaga.

Nos dois modos, depois de gravar, o adaptador lista as versões da chave. Só devolve sucesso se houver uma, a que acabou de gravar; com mais de uma, sai `WormObjectExistsException`. Isso também pega o provedor que ignora a condição em silêncio.

Também nos dois modos, o adaptador lista as versões da chave antes de gravar, depois do carimbo e logo antes da gravação. Se a chave já aparece na listagem, com o mesmo conteúdo ou com outro, nada é gravado, e sai `WormObjectExistsException`, como na recusa do provedor. O custo das duas conferências são duas listagens por checkpoint e por lápide. A rodada da âncora termina com `KEY_TAKEN`, e a seguinte compara o objeto com o banco pela tabela da seção "O anterior vem da WORM": segue se os dois conferem, regrava a linha se só ela falta, e para se diferem. Se essa listagem falha, nada é gravado, e a rodada seguinte tenta de novo.

A gravação não é repetida automaticamente, nem quando a conexão cai sem resposta. Tempo esgotado, queda da conexão, 5xx e 403 saem como `WormException`, nunca como sucesso nem como chave existente. Quando o provedor aplicou a gravação e a resposta não chegou, o objeto fica na WORM sem a linha no banco; a rodada seguinte lê a WORM primeiro, regrava a linha e emite `anchor_restored_from_worm`. Esse alerta logo depois de uma `WORM_UNAVAILABLE` pode vir só disso, sem ataque.

Num provedor sem a condição, ou que a ignora, repetir uma gravação criaria uma versão que fica até o fim da retenção. A listagem de antes evita isso para todo gravador da WORM, o checkpoint e a lápide da destruição de chave (`docs/dev/keystore.md`). Repetir uma destruição, inclusive depois de um tempo esgotado em que o provedor já tinha gravado, usa a lápide que está lá.

Listar e gravar são dois passos, e a listagem estreita a corrida sem fechá-la. Num provedor sem a condição, ou que a aceita e a ignora em silêncio, duas rodadas da âncora que listam a chave vazia ao mesmo tempo gravam as duas, e o ambiente para com `anchor_extra_version` sem que o reconhecimento o destrave. Do mesmo modo, duas destruições da mesma chave ao mesmo tempo leem vazio e gravam as duas. As duas terminam certas, com a lápide mais antiga, mas a segunda versão fica até o fim da retenção, e o verificador de destruição emite `anchor_extra_version` em toda rodada. Hoje nenhum código de produção chama a destruição. Quem passar a chamar usa a fila de jobs, com no máximo um job pendente por chave. Uma chamada fora da fila durante o job ainda pode causar esse alerta, que se investiga como qualquer segunda versão. O modo `conditional`, num provedor que cumpre a condição, fecha a corrida.

### Leitura e marcador de exclusão

`list` e `versions` saem da listagem de versões, com todas as páginas. Uma página que não diz se acabou é falha, e a listagem nunca volta incompleta. As versões vêm da mais antiga para a mais nova pelo instante de modificação e, no empate, pela ordem inversa da resposta. O corpo cortado no meio também é falha.

Um `DELETE` sem versão deixa o conteúdo onde está e cria um marcador de exclusão, que esconderia a chave na listagem comum. Aqui a chave continua listada, as versões de conteúdo continuam legíveis e a leitura pelo identificador do marcador volta vazia. Só quem tem permissão de apagar cria marcador, e nenhuma identidade da aplicação tem; o adaptador registra `worm bucket holds delete markers`, com o ambiente do bucket e a contagem, sem a chave.

Nas duas consultas, a falta de configuração de Object Lock vira falta de bloqueio, e a versão sem retenção, falta de retenção. Falha de rede, erro do provedor, modo desconhecido e campo ausente saem como `WormException`: nada disso é lido como modo compliance. O log de falha traz a operação, o ambiente, o status e o código de erro do provedor (`worm provider call failed`), nunca a chave, o bucket, a URL ou o corpo da resposta.

### Permissões

O adaptador usa cinco operações da API S3. A identidade do `worker` precisa destas permissões, em `checkpoints/` e `tombstones/` dos buckets da WORM dos dois ambientes, e de nenhuma outra:

| Operação | Permissão |
|---|---|
| Gravar um objeto, sem cabeçalho de Object Lock | `s3:PutObject` |
| Ler uma versão | `s3:GetObjectVersion` |
| Listar versões | `s3:ListBucketVersions` |
| Ler a retenção de uma versão | `s3:GetObjectRetention` |
| Ler a configuração de bloqueio do bucket | `s3:GetBucketObjectLockConfiguration` |

O `WormOperations`, nos testes, compara toda requisição recebida com essa lista. Apagar, mudar retenção, configurar o bucket e a listagem comum de objetos ficam fora dela. Os nomes são os da API S3; o equivalente no provedor entra aqui quando for conferido nele.

### Sonda de Object Lock

A `ObjectLockProbe` (em `src/test`) roda nove operações num servidor S3 e dá a cada uma o veredito `atende`, `diverge` ou `não atende`, comparando com a documentação da API. O relatório fica em `okei-platform/target/object-lock-probe/`. Resultado no SeaweedFS do Compose (`chrislusf/seaweedfs:4.57`):

| Item | Operação | Resultado |
|---|---|---|
| a | Criar o bucket com Object Lock ligado | atende |
| b | Ler e gravar a retenção padrão em compliance | atende |
| c | Gravar um objeto e ler a retenção da versão | atende |
| d | Escrita condicional | atende (412, uma versão) |
| e | Segunda versão e listagem de versões | atende (a mais nova primeiro) |
| f | Apagar versão em compliance é recusado | atende (403) |
| g | Encurtar a retenção é recusado | atende (403) |
| h | Exclusão sem versão cria marcador | atende |
| i | Listagem além de 1.000 itens | atende (1.001 em duas páginas) |

Fora da sonda, uma diferença apareceu: a consulta da retenção de uma versão em bucket sem Object Lock responde 404 com `ObjectLockConfigurationNotFoundError`, e a documentação traz 400 com `InvalidRequest`. O adaptador lê os dois como falta de retenção.

Object Lock e escrita condicional no provedor de produção: não verificado. Antes de subir o `worker` num ambiente com provedor, rode a sonda nele, num bucket que ainda não existe e que só ela vai usar. Ela cria o bucket e grava cerca de mil objetos em modo compliance, que ficam bloqueados até o fim da retenção e não podem ser apagados antes. Use a menor retenção que o provedor aceitar. A credencial é a de administração, que cria bucket:

```bash
export OKEI_PROBE_S3_ACCESS_KEY=... OKEI_PROBE_S3_SECRET_KEY=...
./mvnw -B -pl okei-platform -am verify -DskipTests -DskipITs=false \
  -Dit.test='ObjectLockProbeIT#theConfiguredProvider' -Dfailsafe.failIfNoSpecifiedTests=false \
  -Dokei.probe.s3.endpoint=https://<endereço> -Dokei.probe.s3.region=<região> \
  -Dokei.probe.s3.bucket=<bucket só da sonda> -Dokei.probe.s3.retention-days=1
```

Cada propriedade também é lida da variável de ambiente de mesmo nome (`OKEI_PROBE_S3_SECRET_KEY`), e `okei.probe.s3.path-style-access` vale como no adaptador. Sem nenhuma, o teste é pulado; com parte delas, falha sem abrir conexão. O relatório termina com o resumo:

- os itens (a), (b), (c), (f), (g) e (i) precisam dar `atende`; com qualquer um fora disso, o `worker` não sobe com esse provedor;
- o (d) escolhe o modo de escrita: `atende`, `conditional`; qualquer outro resultado, `unconditional`;
- (e) e (h) podem divergir se os testes do adaptador cobrirem a diferença.

### O que o servidor simulado prova

As falhas e os desvios do provedor rodam contra o `SimulatedS3`, um servidor de teste no loopback. Ele responde às operações de Object Lock como a documentação da API descreve, sem copiar o comportamento de um provedor. Prova que o adaptador fala a API como documentada e que cada falha sai como falha. Não prova o modo compliance, a retenção, as identidades separadas nem o comportamento de um provedor real.

## O que a simulação não prova

O adaptador local da WORM é um diretório com a regra no código: quem tem o sistema de arquivos apaga ou troca os arquivos, e o identificador de versão é sempre `1`. A escrita condicional do provedor, a listagem de versões pela API, o modo compliance, a retenção de cada versão e as permissões da identidade que grava em `checkpoints/` (sem apagar, sem mudar retenção, sem configurar o bucket) só o provedor real prova. O adaptador local reporta o modo simulado nas duas consultas, aceito só no modo local; nos testes, o modo compliance, o governance, a falta de bloqueio e a retenção curta vêm de um duplo da `WormPort`, que só confere a regra do lado da aplicação. A prova de que o provedor recusa apagar uma versão e encurtar a retenção, com a credencial de administração, fica para o teste no provedor real, em staging. Nos testes, o atacante é o administrador do banco, que nunca chama a WORM, e a WORM que acrescenta versões existe só em `src/test`.

No perfil `local`, a WORM fica em `.okei-local/worm` da raiz do repositório, fora do Compose, resolvida como caminho absoluto também quando a aplicação ou os testes rodam no diretório do módulo (vale o `.okei-local` que tem o `ports.env`). Ela sobrevive ao `docker compose down -v`. Quem apaga o volume do banco e sobe a aplicação à mão apaga também `.okei-local/worm/checkpoints/`; senão, a primeira rodada encontra checkpoints na WORM que o banco não tem e para com `checkpoints_missing`. O `LocalEnvironmentIT` faz essa limpeza sozinho quando encontra o banco novo, sem checkpoint nem parada.

## Riscos aceitos

- Janela sem âncora: eventos gravados depois do último checkpoint podem ser reescritos, truncados ou inventados por quem tem a credencial de administração do banco, e o checkpoint seguinte ancora o que estiver gravado. A janela é de até 5 minutos para qualquer evento, mais longa durante queda da TSA ou da WORM.
- Origem do evento: a âncora prova o estado da cadeia no `genTime`, não que cada evento veio de uma ação legítima. Um evento inventado e gravado na janela fica ancorado como qualquer outro; o sinal de evento retroativo do verificador pega o evento com data antiga.
- Interrupção da âncora: quem controla o `worker` ou a credencial da TSA pode parar os checkpoints. Isso aparece como lacuna e alerta; não é impedido.
- Confiança na WORM e em quem controla o provedor: a verificação completa confia no modo compliance do bucket e em quem controla o provedor da WORM e a conta. Quem tem a administração da conta do provedor e consegue contornar o bloqueio grava uma versão como primeira de uma chave, troca o bucket ou apaga objetos; a verificação lê o que o provedor reporta, inclusive o modo e a retenção, e não tem como provar mais que isso. A separação das identidades e a recusa do provedor são conferidas no provedor real.

## Testes

| Teste | O que confere |
|---|---|
| `AnchorScheduleTest` | Agrupamento de 5 minutos e batimento de 1 hora com o relógio simulado nos limites (4 min 59,999 s e 5 min; 59 min 59,999 s e 1 h), em segundo inteiro, `.500` e microssegundos; sem batimento sem anterior; ids contíguos por ambiente; a trava contra os prazos da TSA e da WORM, com o `worker` que não sobe com trava curta |
| `AnchorIT` | Cabeçalho com o ambiente, `checkpoint_hash`, carimbo sobre ele e não sobre a raiz, provas de inclusão, objeto igual à linha, TSA e prefixo do ambiente, ids contíguos e encadeados, verificador passando; 10.000 folhas, com o tamanho do objeto e o custo da `list_advanced_heads` |
| `AnchorFailureIT` | WORM fora do ar sem carimbo, TSA fora do ar com o mesmo id na rodada seguinte, falha permanente da TSA sem repetir, escrita na WORM recusada e as duas quedas |
| `AnchorTransactionIT` | TSA lenta e WORM lenta com um pool de uma conexão: sem sessão do job em transação no `pg_stat_activity` e conexão livre para outra thread |
| `AnchorWormRestoreIT` | Os seis estados diante da WORM e os dois limites da conferência depois de regravar |
| `AnchorHaltIT` | Três rodadas paradas, outra instância, reinício, reconhecimento, parada nova, papéis sem acesso ao reconhecimento, paradas e reconhecimentos só de inserção para o dono e o administrador (com o limite do modo réplica) e parada por ambiente |
| `AnchorRaceIT` | Duas rodadas sem a trava disputando o mesmo id |
| `AnchorAlertsIT` | Conjunto fechado do contador, rótulos, gauge e log dos alertas sem valor sensível |
| `AnchorProfilesTest` | Beans só no `worker`; só a `CheckpointWorm` fala com a `WormPort`, só com chaves de `checkpoints/{ambiente}/`; nenhum adaptador no pacote |
| `BootstrapCatalogIT`, `RlsCatalogIT` | As duas funções de bootstrap com o ataque ao `search_path`, o teto e a separação de ambientes; a matriz de grants das quatro tabelas |
| `WormVerificationIT` | Verificação completa: intacta nos dois modos, último e penúltimo apagados, linha sem a WORM, chave fora de sequência, segunda versão, cadeia refeita como segundas versões, os dois limites da conferência depois de regravar, carimbo de `sandbox` em `production`, carimbo de outra chave (isca, ataque com a WORM igual e caso negativo), relatórios fixados por literal e um controle negativo por conferência |
| `AnchorDailyConferenceIT` | Conferência diária: intacta, divergência desde a anterior com parada só no ambiente, primeira conferência comparando tudo, linha sem chave, segunda versão, lacuna nos limites (segundo inteiro, `.500` e microssegundos) e WORM fora do ar; a marca antes do primeiro id com divergência de conteúdo, com linha falsa de id alto e com ids íntegros depois, e uma parada só enquanto não reconhecida |
| `ControlRunSchemaIT` | A `control_run`: colunas, restrições, gatilhos e grants por literal; instante de fora, contagem que volta e remoção recusados também do dono; a conclusão seguinte corrigindo um instante no futuro |
| `ControlRunRecordIT` | A conferência e o verificador gravam a conclusão com a hora do banco, só quando terminam e só pelo caminho agendado; falha na gravação; nenhuma conexão aberta durante a WORM |
| `ControlStartupRunIT` | Subida do `worker` com as tarefas ligadas e o relógio dez horas à frente: série vinda do banco, espera pelo que falta, conclusão vencida, duas instâncias juntas, rodada parada, rodada com falha e parada do `worker` no meio da rodada |
| `SchedulerLockLimitIT`, `SchedulerLockConcurrencyIT` | O corte da trava no futuro até o teto da própria tarefa, com a hora do banco; a trava de uma instância com prazo maior intacta; a tentativa única depois do corte; o detentor que ainda roda protegido, com duas e quatro instâncias; a trava em uso e a vencida intactas |
| `SchedulerLockCoverageTest`, `SchedulerLockMetricsTest` | Toda tarefa agendada com trava e teto, e um só `LockProvider`, o que corta; o contador e o log de cada corte |
| `SchedulerLockRetryTest` | A tentativa única: a hora dela, a tarefa que roda, a que não se repete e a falha pela classe |
| `AnchorWriteModesTest`, `AnchorLateClockIT` | Duas rodadas juntas nos dois modos de escrita: a segunda recusada pela listagem antes de gravar ou pela condição, e o ambiente parado com o alerta só quando as duas listaram a chave vazia; a chave que já existe com o mesmo conteúdo, com outro e sem a linha no banco |
| `ControlStartupRepeatIT` | A repetição da rodada da subida: trava com outra instância, WORM com falha, duas instâncias, conclusão pelo agendamento normal e as tarefas agendadas iguais |
| `ControlLockProcedureIT` | Os comandos desta página que cortam a trava no futuro, rodados com o `app_worker`: corte até o teto da tarefa, trava em uso e de outra tarefa intactas, e os papéis que não podem rodá-los |
| `ControlRestartLoopIT` | Reinício a cada 20 h: os dois controles rodam 4 h depois da subida, com a idade máxima em `target/control-restart-loop.txt` |
| `WormComplianceIT` | Subida do `worker` fora do modo local sem `WormPort` (propriedades nomeadas, sem valor), com o duplo em compliance, sem o prazo e com cada bucket fora do modo compliance; cada classe de configuração automática da WORM, da TSA, da âncora, das lápides, das tarefas e do banco excluída pela linha de comando, com o nome do que falta; os mesmos estados com o adaptador do provedor, sobre o servidor simulado e sobre o SeaweedFS; adaptador local no modo local; versões fora do modo compliance reprovando a verificação e alertando a conferência |
| `WormPortContractTest` | O contrato da porta no adaptador local, no duplo com versões e no adaptador do provedor; a assinatura pública da porta e dos adaptadores, sem método de apagar, de mudar retenção nem de configurar; o modo simulado do adaptador local |
| `S3WormAdapterTest` | O adaptador do provedor sobre o servidor simulado: modos de escrita, versões, paginação, marcador, bucket por ambiente, consultas, prazos, tentativas e a lista fixa de operações |
| `S3WormAdapterIT` | O contrato, os modos de escrita, a listagem, o marcador e as consultas sobre o SeaweedFS do Compose |
| `S3WormAutoConfigurationTest` | Perfis, um só bean no modo local, uma recusa por propriedade que falta e nenhum valor em mensagem |
| `ObjectLockProbeIT`, `ObjectLockProbeTest` | A sonda no SeaweedFS e no servidor simulado, com o controle que apaga versão protegida e encurta retenção; configuração incompleta e o resumo do relatório |
| `LogPiiScanTest` | Caminhos de falha do job, da verificação completa, da conferência diária, da subida e do adaptador do provedor, com canário no carimbo, no escopo, na chave da WORM e na credencial do provedor |
