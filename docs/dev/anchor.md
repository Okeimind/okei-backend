# Âncora da trilha

Este guia descreve o job de checkpoint do módulo `audit` (`audit.anchor`): o que ele grava, quando, em que ordem, o que faz diante da WORM, a parada persistente e como se reconhece, a verificação completa contra a WORM, a conferência diária, o modo compliance, os alertas e as métricas, e o que a simulação local não prova. A trilha está em `docs/dev/audit.md`, o verificador em `docs/dev/audit-verify.md`, a porta do carimbo em `docs/dev/tsa.md` e a `WormPort` em `docs/dev/keystore.md`.

## Job por ambiente

Há uma âncora por ambiente: `production` e `sandbox` têm cada um a própria cadeia de checkpoints, com ids contíguos a partir de 1, a própria TSA (a de `sandbox` é a de teste), o próprio prefixo na WORM (`checkpoints/{ambiente}/`) e a própria parada. A parada ou a falha de um ambiente não impede a rodada do outro.

O job (`AnchorJob`) existe só no perfil `worker`, com o banco principal, o laço de tarefas recorrentes, uma `WormPort` e a `TimestampPort`. Roda com `@Scheduled` a cada `okei.audit.anchor.interval` e com `@SchedulerLock` do ShedLock (trava `audit-anchor`), uma rodada por ambiente, com o `Clock` injetado. Nos perfis `api`, `seal` e `validator` não há bean do job, da conferência diária nem da escrita em `checkpoints/`.

Fora do modo local, o `worker` não sobe sem as duas portas. Sem a `TimestampPort`, a recusa é a da TSA (`docs/dev/tsa.md`). Sem a `WormPort`, a recusa nomeia as propriedades do bucket da WORM do provedor que faltam, `okei.worm.provider.production.bucket` e `okei.worm.provider.sandbox.bucket`, sem trazer valor; o adaptador do provedor lê as mesmas propriedades. Não há propriedade que desligue a âncora nem as lápides: sem a `WormPort`, o job da âncora e a destruição de chaves não nascem, e o `worker` gravaria trilha sem âncora e destruiria chave sem a lápide na WORM. Até o adaptador do provedor existir, o `worker` só sobe no modo local. No modo local, a WORM é o adaptador local e pode faltar (por exemplo, sem `okei.worm.local.directory`); aí o `worker` sobe sem o job.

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
| `okei.audit.anchor.conference-interval` | `1d` | Intervalo entre conferências diárias e espera antes da primeira |
| `okei.audit.anchor.conference-lock-at-most-for` | `1h` | Tempo máximo da trava do ShedLock de uma conferência (`audit-anchor-conference`) |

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

No job, toda `anchor_divergence` e toda `anchor_extra_version` gravam uma linha em `audit_anchor_halt`, em transação curta, com o ambiente, o motivo, o id do checkpoint e o instante. Motivos, conjunto fechado: `checkpoint_differs`, `checkpoints_missing`, `database_ahead`, `restored_leaf_mismatch`, `extra_version` e `worm_object_invalid`. Na conferência diária, só a divergência de conteúdo grava parada (`checkpoint_differs` ou `database_ahead`); o `anchor_extra_version` e o `anchor_divergence` com o motivo `worm_not_compliant` só alertam, todo dia, e reprovam na verificação completa (seção "Conferência diária").

Enquanto houver parada sem reconhecimento, o job não grava nenhum checkpoint daquele ambiente. A parada vale além da rodada: a rodada seguinte, outra instância e um reinício do `worker` a encontram no banco. Em cada rodada parada, o job reemite o alerta de cada parada e repete a conferência das folhas do checkpoint regravado da WORM (`anchor halt recheck` no log). Sem a parada, a rodada seguinte ao caso do último apagado com um evento alterado encontraria o banco igual à WORM e gravaria o próximo checkpoint sobre a cadeia reescrita.

### Como se reconhece

O reconhecimento é uma linha em `audit_anchor_halt_ack`, com o ambiente, o id da parada, o id do operador (obrigatório) e o instante. Só a operação insere, com a credencial administrativa do banco e pelo runbook, depois de investigar a divergência com a verificação completa:

```sql
INSERT INTO public.audit_anchor_halt_ack (environment, halt_id, operator_id, acknowledged_at)
VALUES ('production', '<id da parada>', '<id do operador>', now());
```

Nenhum papel de runtime tem `INSERT` nessa tabela; o `app_worker` só a lê. Depois do reconhecimento, a rodada seguinte relê a WORM e o banco; se a divergência continuar, grava uma parada nova na mesma rodada. A parada de um ambiente não para o outro.

Podem existir duas paradas pendentes da mesma divergência, com o mesmo motivo e o mesmo id, quando o job e a conferência diária a encontram ao mesmo tempo. O operador reconhece todas as paradas pendentes do ambiente: enquanto restar uma, o job não grava.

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

O job emite `anchor_divergence`, `anchor_extra_version` e `anchor_restored_from_worm`, como métrica e como uma linha de log `WARN` (`anchor alert: alert=... environment=... checkpoint_id=... reason=...`). A conferência diária emite `anchor_divergence` (com a parada, motivo `checkpoint_differs` ou `database_ahead`; ou sem parada, motivo `worm_not_compliant`), `anchor_extra_version` (motivo `extra_version`) e `anchor_gap` (motivo `none`), na mesma linha de log, e o gauge acompanha a parada que ela grava. O log traz o ambiente, o id do checkpoint e o motivo; nunca o objeto, o carimbo, os escopos, a chave da WORM nem o payload. Cada rodada grava uma linha `anchor round` com o ambiente, o resultado, o id e as durações. A ligação ao canal de alertas segue o padrão do monitoramento.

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

Na subida do `worker` fora do modo local, depois de criados os beans e antes de qualquer tarefa agendada, o `WormStartupCheck` confere o bucket de `production` e o de `sandbox`: basta um sem bloqueio de objeto (`no_object_lock`), em modo governance (`governance_mode`), sem retenção padrão ou com ela menor que o prazo (`short_retention`), ou no modo simulado (`simulated_outside_local_mode`) para a subida ser recusada, com o ambiente recusado e o motivo na mensagem, sem valor. Sem o prazo, a subida também é recusada, com a propriedade nomeada. A verificação completa reprova com `WORM_NOT_COMPLIANT` e a conferência diária alerta.

O adaptador local reporta o modo simulado (`SIMULATED`), sem data, nas duas consultas; ele vale só no modo local decidido pelo `LocalEnvironmentGuard` (perfil `local` ou `test` e `okei.environment` igual a `local` ou `test`, juntos). A recusa da subida sem o modo de escrita configurado é do adaptador do provedor.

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
| `WormComplianceIT` | Subida do `worker` fora do modo local sem `WormPort` (propriedades nomeadas, sem valor), com o duplo em compliance, sem o prazo e com cada bucket fora do modo compliance; adaptador local no modo local; versões fora do modo compliance reprovando a verificação e alertando a conferência |
| `WormPortContractTest` | As duas consultas na assinatura pública, só de leitura, e o modo simulado do adaptador local |
| `LogPiiScanTest` | Caminhos de falha do job, da verificação completa, da conferência diária e da subida, com canário no carimbo, no escopo e na chave da WORM |
