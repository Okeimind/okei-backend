# Âncora da trilha

Este guia descreve o job de checkpoint do módulo `audit` (`audit.anchor`): o que ele grava, quando, em que ordem, o que faz diante da WORM, a parada persistente e como se reconhece, os alertas e as métricas, e o que a simulação local não prova. A trilha está em `docs/dev/audit.md`, o verificador em `docs/dev/audit-verify.md`, a porta do carimbo em `docs/dev/tsa.md` e a `WormPort` em `docs/dev/keystore.md`.

## Job por ambiente

Há uma âncora por ambiente: `production` e `sandbox` têm cada um a própria cadeia de checkpoints, com ids contíguos a partir de 1, a própria TSA (a de `sandbox` é a de teste), o próprio prefixo na WORM (`checkpoints/{ambiente}/`) e a própria parada. A parada ou a falha de um ambiente não impede a rodada do outro.

O job (`AnchorJob`) existe só no perfil `worker`, com o banco principal, o laço de tarefas recorrentes, uma `WormPort` e a `TimestampPort`. Roda com `@Scheduled` a cada `okei.audit.anchor.interval` e com `@SchedulerLock` do ShedLock (trava `audit-anchor`), uma rodada por ambiente, com o `Clock` injetado. Nos perfis `api`, `seal` e `validator` não há bean do job nem da escrita em `checkpoints/`. Sem `WormPort` ou sem `TimestampPort`, o `worker` sobe sem o job; até haver o adaptador da WORM do provedor, isso vale para todo ambiente fora do modo local.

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
| `okei.audit.anchor.worm-timeout` | `30s` | Prazo reservado às chamadas à WORM numa rodada de um ambiente; o adaptador do provedor usa o mesmo valor |

O `worker` não sobe se `lock-at-most-for` não passar da soma, nos dois ambientes, do prazo de conexão e do de leitura da TSA (`okei.tsa.connect-timeout`, 5 s, e `okei.tsa.read-timeout`, 10 s) com o `worm-timeout`. Com a trava vencida durante uma TSA lenta, outra instância começaria a mesma rodada; a escrita condicional da WORM ainda deixa só uma gravar o id, mas a trava evita a corrida.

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

Nenhuma transação do banco fica aberta, nem conexão do pool reservada, durante o carimbo e a escrita na WORM: cada leitura e escrita do banco pega a conexão, confirma e devolve. A unicidade do id vem da escrita condicional da WORM: a rodada que perde a disputa pelo id não grava linha e termina com `KEY_TAKEN`, e a seguinte lê o anterior da WORM e segue.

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

Toda `anchor_divergence` e toda `anchor_extra_version` gravam uma linha em `audit_anchor_halt`, em transação curta, com o ambiente, o motivo, o id do checkpoint e o instante. Motivos, conjunto fechado: `checkpoint_differs`, `checkpoints_missing`, `database_ahead`, `restored_leaf_mismatch`, `extra_version` e `worm_object_invalid`.

Enquanto houver parada sem reconhecimento, o job não grava nenhum checkpoint daquele ambiente. A parada vale além da rodada: a rodada seguinte, outra instância e um reinício do `worker` a encontram no banco. Em cada rodada parada, o job reemite o alerta de cada parada e repete a conferência das folhas do checkpoint regravado da WORM (`anchor halt recheck` no log). Sem a parada, a rodada seguinte ao caso do último apagado com um evento alterado encontraria o banco igual à WORM e gravaria o próximo checkpoint sobre a cadeia reescrita.

### Como se reconhece

O reconhecimento é uma linha em `audit_anchor_halt_ack`, com o ambiente, o id da parada, o id do operador (obrigatório) e o instante. Só a operação insere, com a credencial administrativa do banco e pelo runbook, depois de investigar a divergência com a verificação completa:

```sql
INSERT INTO public.audit_anchor_halt_ack (environment, halt_id, operator_id, acknowledged_at)
VALUES ('production', '<id da parada>', '<id do operador>', now());
```

Nenhum papel de runtime tem `INSERT` nessa tabela; o `app_worker` só a lê. Depois do reconhecimento, a rodada seguinte relê a WORM e o banco; se a divergência continuar, grava uma parada nova na mesma rodada. A parada de um ambiente não para o outro.

## Tabelas e papéis

| Tabela | `app_worker` | Outros papéis de runtime |
|---|---|---|
| `audit_checkpoint`, `audit_checkpoint_leaf` | `SELECT`, `INSERT` | nada |
| `audit_anchor_halt` | `SELECT`, `INSERT` | nada |
| `audit_anchor_halt_ack` | `SELECT` | nada |

Nenhum papel de runtime tem `UPDATE`, `DELETE` nem `TRUNCATE` nessas tabelas. O gatilho `audit_checkpoint_immutable` recusa os três em `audit_checkpoint` e `audit_checkpoint_leaf`, e o `audit_anchor_halt_immutable` recusa os três em `audit_anchor_halt` e `audit_anchor_halt_ack` (`AT005`), também para o dono e o administrador: ninguém apaga uma parada nem troca o operador de um reconhecimento pelo SQL comum. O limite vale para as quatro tabelas: o dono desliga o gatilho (`ALTER TABLE ... DISABLE TRIGGER`), e o superusuário passa por ele com o modo réplica (`SET session_replication_role = replica`). Com a parada apagada assim, o job volta a gravar; quem detecta é a WORM, na verificação completa. Nenhuma das quatro tabelas tem dado de tenant.

## Alertas e métricas

| Métrica | Tipo | Rótulos |
|---|---|---|
| `okei.anchor.alerts` | contador | `alert` (`anchor_gap`, `anchor_divergence`, `anchor_extra_version`, `anchor_restored_from_worm`) e `environment`, nenhum outro |
| `okei.anchor.halted` | gauge | `environment`; 1 com parada sem reconhecimento, 0 sem ela |

O job emite `anchor_divergence`, `anchor_extra_version` e `anchor_restored_from_worm`, como métrica e como uma linha de log `WARN` (`anchor alert: alert=... environment=... checkpoint_id=... reason=...`). O `anchor_gap` faz parte do conjunto e é disparado pela conferência diária contra a WORM. O log traz o ambiente, o id do checkpoint e o motivo; nunca o objeto, o carimbo, os escopos, a chave da WORM nem o payload. Cada rodada grava uma linha `anchor round` com o ambiente, o resultado, o id e as durações. A ligação ao canal de alertas segue o padrão do monitoramento.

## O que a simulação não prova

O adaptador local da WORM é um diretório com a regra no código: quem tem o sistema de arquivos apaga ou troca os arquivos, e o identificador de versão é sempre `1`. A escrita condicional do provedor, a listagem de versões pela API, o modo compliance e as permissões da identidade que grava em `checkpoints/` (sem apagar, sem mudar retenção, sem configurar o bucket) só o provedor real prova. Nos testes, o atacante é o administrador do banco, que nunca chama a WORM, e a WORM que acrescenta versões existe só em `src/test`.

No perfil `local`, a WORM fica em `.okei-local/worm` da raiz do repositório, fora do Compose, resolvida como caminho absoluto também quando a aplicação ou os testes rodam no diretório do módulo (vale o `.okei-local` que tem o `ports.env`). Ela sobrevive ao `docker compose down -v`. Quem apaga o volume do banco e sobe a aplicação à mão apaga também `.okei-local/worm/checkpoints/`; senão, a primeira rodada encontra checkpoints na WORM que o banco não tem e para com `checkpoints_missing`. O `LocalEnvironmentIT` faz essa limpeza sozinho quando encontra o banco novo, sem checkpoint nem parada.

## Riscos aceitos

- Janela sem âncora: eventos gravados depois do último checkpoint podem ser reescritos, truncados ou inventados por quem tem a credencial de administração do banco, e o checkpoint seguinte ancora o que estiver gravado. A janela é de até 5 minutos para qualquer evento, mais longa durante queda da TSA ou da WORM.
- Origem do evento: a âncora prova o estado da cadeia no `genTime`, não que cada evento veio de uma ação legítima. Um evento inventado e gravado na janela fica ancorado como qualquer outro; o sinal de evento retroativo do verificador pega o evento com data antiga.
- Interrupção da âncora: quem controla o `worker` ou a credencial da TSA pode parar os checkpoints. Isso aparece como lacuna e alerta; não é impedido.

A verificação completa contra a WORM, a conferência diária e a conferência do modo compliance chegam depois.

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
| `LogPiiScanTest` | Caminhos de falha do job com canário no carimbo, no escopo e na chave da WORM |
