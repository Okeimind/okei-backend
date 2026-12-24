# Verificação da trilha

Este guia descreve o verificador da trilha do módulo `audit` (`audit.verify`): os modos, o que cada um cobre e o que não cobre, as conferências, os motivos do relatório, os parâmetros e como o perito roda a verificação. A trilha, o `append` e o hash estão em `docs/dev/audit.md`.

## Modos

| Modo | Classe | Lê | Para quê |
|---|---|---|---|
| Só da cadeia | `ChainVerifier` | eventos e cabeça de um escopo | A trilha de um envelope no contexto da conta, pela RLS. Não lê checkpoint e não diz se um evento está ancorado |
| Só com o banco (`DATABASE_ONLY`) | `AuditVerifier` | eventos, cabeças, checkpoints e folhas de um ambiente | Diagnóstico e perícia com a conexão administrativa |
| Com a WORM (`WITH_WORM`) | `WormVerifier`, em `audit.anchor` | o banco, a WORM com as versões e as âncoras da TSA do ambiente | A verificação completa: este modo mais a igualdade nos dois sentidos com a WORM, as versões, o modo compliance e o carimbo guardado conferido contra as âncoras. Descrita em `docs/dev/anchor.md` |

O relatório do modo só com o banco declara o modo e traz `notCovered` com o conjunto fechado `RESTAMPED_CHECKPOINT`, `DELETED_LAST_CHECKPOINTS` e `STAMP_FROM_ANOTHER_KEY`, a única lista do que o modo não cobre. Ao lado, diz `stamp_signature_checked: false`: neste modo o `genTime` e o resumo são lidos do token sem validar a assinatura nem a cadeia de certificados da TSA, e um carimbo de uma TSA com outra chave passa.

## O que cada modo cobre

O modo só com o banco reprova:

- evento apagado, alterado, inserido no meio ou com o `seq` trocado, sem recálculo da cadeia;
- cabeça adiantada sem evento, cabeça com outro hash e eventos sem cabeça;
- escopo movido para outra conta e cadeia de outro escopo ou do outro ambiente colada, porque o tenant, o ambiente e o escopo estão no corpo hasheado;
- reescrita consistente da cadeia (apagar, alterar, inserir ou reordenar, recalculando tudo), porque a cabeça recalculada no `seq` da folha difere da folha;
- escopo apagado por inteiro, porque a folha dele continua no checkpoint;
- folha trocada (raiz), checkpoint refeito com o carimbo original (resumo do carimbo), checkpoint do meio apagado (id que falta), encadeamento quebrado e folha a menos com provas válidas (contagem e raiz);
- folha de um ambiente dentro de um checkpoint do outro e checkpoint de um ambiente com o `environment` trocado;
- `genTime` fora de ordem, longe do `created_at` ou diferente da coluna `tsa_gen_time`.

O modo só com o banco não cobre:

| Limite | Por quê |
|---|---|
| `RESTAMPED_CHECKPOINT` | Quem tem o banco e acesso à mesma TSA refaz o checkpoint e pede um carimbo novo. Com o instante trocado pelo `genTime` novo, passa e deixa só uma lacuna como sinal; com o carimbo pedido 4 minutos depois e o instante mantido, cabe na tolerância e não deixa nem lacuna |
| `DELETED_LAST_CHECKPOINTS` | Apagados os últimos checkpoints, os eventos que só eles cobriam voltam a sair sem âncora, e a verificação passa |
| `STAMP_FROM_ANOTHER_KEY` | Quem tem o banco reescreve a cadeia e refaz os checkpoints com o carimbo de uma TSA própria, com outra chave, mantendo o `created_at` e o `genTime`. Não precisa de acesso à TSA da plataforma e não deixa nem lacuna, porque este modo não valida a assinatura do carimbo |

Esses três ataques são reprovados só no modo com a WORM: os dois primeiros pela comparação com a WORM, e o carimbo de outra chave também pela validação do token contra o TrustStore. Os testes `restampedCheckpointThreeDaysLaterPassesInThisMode`, `fourMinuteRestampFitsTheToleranceLeavesNoGapAndIsDeclaredNotCovered`, `deletedLastCheckpointPassesInThisModeWithItsEventsUnanchored` e `checkpointsRedoneWithAStampFromAnotherKeyPassInThisMode` mostram os três passando neste modo.

## Conferências

Cadeia de cada escopo, em páginas por `seq`, com o hash recalculado pelo `EventHash`, o mesmo cálculo do `append`:

- `seq` contíguo a partir de 1;
- `prev_hash` igual ao hash recalculado do anterior, nulo só no primeiro;
- hash gravado igual ao recalculado;
- cabeça (`last_seq` e `last_hash`) igual ao último evento.

Cadeia de checkpoints de cada ambiente, em páginas por id:

- ids contíguos a partir de 1 no ambiente;
- `checkpoint_hash` igual a `SHA-256(JCS(cabeçalho))`, com o cabeçalho `{created_at, environment, id, leaf_count, merkle_root, prev_checkpoint_hash}` e o `created_at` em ISO-8601 UTC até microssegundos (`2026-12-19T10:00:00Z`, `2026-12-19T10:00:00.500Z`, `2026-12-19T10:00:00.123456Z`);
- `prev_checkpoint_hash` igual ao hash recalculado do anterior do mesmo ambiente;
- conjunto de folhas: contagem igual a `leaf_count` e índices de 0 a n-1 sem repetição;
- raiz recalculada com todas as folhas igual à gravada. A prova de inclusão sozinha não fixa o tamanho da árvore;
- carimbo legível, com resumo SHA-256 dos 32 bytes do `checkpoint_hash` recalculado, `tsa_gen_time` igual ao `genTime` do token e o `genTime` na janela;
- `genTime` crescente com o id e lacuna entre consecutivos.

Folhas de cada escopo: o checkpoint delas confere, a prova de inclusão leva à raiz gravada e a cabeça recalculada no `seq` da folha é o hash da folha.

Os escopos verificados são a união dos escopos pedidos com os escopos das folhas do ambiente. `ScopeSelection.all()` pede os escopos com cabeça e os escopos com eventos; `ScopeSelection.of(...)` pede os dados. Nos dois casos, o escopo apagado por inteiro é verificado pela folha.

A árvore de Merkle (`Merkle`) é a da RFC 9162, seção 2.1, com SHA-256, e tem os dois lados: montar a raiz e as provas, que o job de checkpoint usa, e verificar a prova. A folha (`AnchorLeaf`) é a JCS de `{"hash","scope","seq"}`, e as folhas ficam em ordem de escopo opaco pela comparação de unidades UTF-16.

## Situação de cada evento

| Situação | Quando |
|---|---|
| Aprovado (`APPROVED`) | Cadeia íntegra até ele e coberto por folha que confere |
| Sem âncora (`UNANCHORED`) | Cadeia íntegra até ele e posterior à última folha que confere |
| Reprovado (`FAILED`) | A cadeia quebra nele ou antes, ou a folha que o cobre (ou uma posterior) não confere |

Uma folha ancora a cadeia inteira até ela; por isso a folha que não confere reprova os eventos até o `seq` dela. O resultado de cada escopo guarda quatro números (`lastSeq`, `anchoredSeq`, `chainBrokenFrom`, `anchorFailedThrough`) e responde `statusOf(seq)` e `count(status)` sem guardar evento por evento.

## Motivos do relatório

Conjunto fechado, em `Reason`:

| Motivo | Onde |
|---|---|
| `SEQ_GAP` | `seq` fora da sequência, ou cabeça adiante do último evento (no `seq` seguinte ao último) |
| `PREV_HASH_MISMATCH` | `prev_hash` diferente do hash recalculado do anterior |
| `HASH_MISMATCH` | Hash gravado diferente do recalculado, ou linha que o `append` nunca gravaria |
| `HEAD_MISMATCH` | Cabeça diferente do último evento |
| `CHECKPOINT_MISSING` | Id que falta na sequência do ambiente |
| `CHECKPOINT_HASH_MISMATCH` | `checkpoint_hash` diferente do recalculado do cabeçalho |
| `PREV_CHECKPOINT_MISMATCH` | Encadeamento quebrado |
| `LEAF_SET_INVALID` | Contagem ou índices das folhas |
| `ROOT_MISMATCH` | Raiz recalculada com todas as folhas diferente da gravada |
| `STAMP_INVALID` | Bytes que não são um carimbo legível com resumo SHA-256 |
| `STAMP_DIGEST_MISMATCH` | Resumo carimbado de outro `checkpoint_hash` |
| `STAMP_TIME_MISMATCH` | `tsa_gen_time` diferente do token, ou `genTime` fora da janela |
| `GEN_TIME_OUT_OF_ORDER` | `genTime` anterior ao do checkpoint anterior |
| `INCLUSION_PROOF_INVALID` | Prova da folha que não leva à raiz |
| `ANCHORED_EVENT_MISSING` | Folha que ancora um `seq` que sumiu |
| `ANCHORED_HEAD_MISMATCH` | Cabeça recalculada no `seq` da folha diferente da folha |
| `LEAF_FROM_OTHER_ENVIRONMENT` | Folha com a cabeça do escopo no outro ambiente |
| `WORM_KEY_MISSING`, `CHECKPOINT_MISSING_IN_DATABASE`, `CHECKPOINT_DIFFERS_FROM_WORM`, `CHECKPOINT_MISSING_IN_WORM`, `WORM_EXTRA_VERSION`, `WORM_NOT_COMPLIANT` | Só na verificação completa, da comparação com a WORM (`docs/dev/anchor.md`) |
| `STAMP_UNTRUSTED_TSA`, `STAMP_INVALID_SIGNATURE`, `STAMP_INVALID_TSA_CERTIFICATE` | Só na verificação completa, do carimbo guardado conferido contra as âncoras do ambiente |

Sinais, que entram no relatório e não reprovam:

- `anchor_gap`: intervalo entre os `genTime` de dois checkpoints consecutivos acima de `gapLimit`, com os dois ids e o intervalo. Queda da TSA, da WORM ou do worker produz a mesma lacuna;
- `retroactive_event`: evento cujo `occurred_at` fica mais de `gapLimit` antes do `genTime` do primeiro checkpoint que o cobre, fora de uma lacuna.

O relatório (`VerificationReport`, com `toJson()` em JCS) traz só o ambiente, o escopo (tipo e id), o id do checkpoint, `seq`, motivos, intervalos e contagens. Não traz conteúdo do `payload`, tipo de evento, ator nem os campos `organization_id` e `account_id` dos eventos. O id do escopo de conta é o id da conta, e o do escopo de organização é o id da organização: nesses dois escopos, o relatório leva esse id, porque o perito precisa saber qual escopo reprovou e quem roda o verificador já conhece o escopo. As listas param no teto `maxListedFindings`; as contagens (`totals`) seguem até o fim, e o `ScopeListener` recebe todos os escopos. O log não leva id de escopo: uma linha por checkpoint reprovado (ambiente, id do checkpoint e motivos), uma por escopo reprovado (ambiente, tipo do escopo, `seq`, motivo e contagem), até o teto, e uma linha de resumo.

## Regras de tempo

- Janela: `|genTime - created_at| <= maxStampDelay`, a distância absoluta, nos dois sentidos. A TSA de teste trunca o `genTime` no segundo, e o relógio da TSA pode estar atrás do relógio do job: com o relógio em `10:00:00.500Z`, o `genTime` sai 0,5 s antes do `created_at` e a cadeia íntegra passa. Contar a janela só do `created_at` para frente reprovaria a cadeia íntegra.
- Ordem: `genTime` igual ao anterior é aceito; menor reprova.
- A resolução do `genTime` da TSA e a diferença de relógio entre o servidor e a TSA são parâmetros. A tolerância precisa cobrir a soma dos dois; com menos, o verificador recusa as opções.

## Parâmetros

Lidos de `okei.audit.verify.*` por `VerifierOptions.from(environment)`, com os padrões abaixo, ou montados em código.

| Propriedade | Padrão | O que é |
|---|---|---|
| `okei.audit.verify.max-stamp-delay` (`maxStampDelay`) | `5m` | Distância máxima entre o `genTime` e o `created_at` |
| `okei.audit.verify.gap-limit` (`gapLimit`) | `75m` | Intervalo acima do qual há lacuna; também a antecedência do evento retroativo |
| `okei.audit.verify.gen-time-resolution` | `1s` | Resolução do `genTime` da TSA |
| `okei.audit.verify.clock-skew` | `1s` | Diferença de relógio aceita entre o servidor e a TSA |
| `okei.audit.verify.page-size` | `500` | Linhas por consulta, de 1 a 50.000 |
| `okei.audit.verify.time-limit` | `1h` | Tempo máximo da verificação, pelo relógio injetado. Esgotado, o relatório sai com `complete: false` e não passa |
| `okei.audit.verify.query-timeout` | `60s` | Tempo máximo de cada consulta (`setQueryTimeout`) |
| `okei.audit.verify.max-listed-findings` | `1000` | Teto das listas do relatório e das linhas de log |

No `worker` fora do modo local, `max-stamp-delay` acima de 5 min e `gap-limit` acima de 1 h 15 min recusam a subida (`docs/dev/anchor.md`, seção "Limites dos agendamentos de segurança").

## Leitura e papel

O verificador não é bean do Spring e não abre conexão: lê pela conexão que o chamador entrega, só com `SELECT`. Antes de qualquer leitura da trilha, confere no servidor, por `current_setting('transaction_read_only')` e `current_setting('transaction_isolation')`, que a transação é somente leitura e tem um instantâneo só: autocommit desligado e isolamento `REPEATABLE READ` ou `SERIALIZABLE`. Recusa a que não é somente leitura (`CONNECTION_NOT_READ_ONLY`) e a que está em `READ COMMITTED` ou em autocommit (`CONNECTION_WITHOUT_SNAPSHOT`), inclusive com o padrão somente leitura da sessão. Sem o instantâneo, cada consulta veria um estado novo, e um `append` ou um checkpoint gravado durante a leitura faria uma trilha íntegra sair com `SEQ_GAP` ou `CHECKPOINT_MISSING`. Com ele, o que é gravado depois do começo da leitura fica de fora do relatório. A leitura é por páginas com chave (`seq`, id, índice ou escopo), nunca com cursor `WITH HOLD`, e cada consulta filtra pelo ambiente e começa pelo índice do escopo ou do checkpoint. Guarda só a página corrente e, de cada checkpoint, a contagem, a raiz, o `genTime` e os motivos. A verificação de um ambiente não lê checkpoint nem folha do outro; lê o hash de um evento do outro ambiente só para nomear a folha trocada de ambiente.

- Escopo sem eventos e sem cabeça, como o envelope de outra conta escondido pela RLS ou um escopo apagado por inteiro sem folha, passa no `ChainVerifier` com `lastSeq` 0. Quem chama confere o `lastSeq`.
- Um envelope, no contexto da conta: `ChainVerifier` com a conexão do papel de runtime e o contexto aberto pelo `TenantContext`, numa transação somente leitura em `REPEATABLE READ`. A RLS mostra só as cadeias da conta. Os papéis de runtime não têm grant nas tabelas da âncora, e o `AuditVerifier` com essa conexão falha com `READ_FAILED` e SQLSTATE `42501`.
- Todos os escopos de um ambiente: `AuditVerifier` com a conexão administrativa de uma ferramenta de operação ou de perícia. Verificar todos os escopos de todas as contas é trabalho de operação, fora do caminho de requisição.

Nenhum papel de runtime tem `BYPASSRLS`, e não existe papel de leitura de auditoria. O verificador está no módulo `audit`, sem rede: a regra transitiva do `validator` do `ArchitectureTest` vale também para `audit.verify` e recusa a porta do carimbo, a porta da WORM, os adaptadores da TSA e da WORM, segredos, storage e rede, alcançados direto ou por outras classes.

## Como o perito roda

1. Abre uma conexão administrativa com o banco, desliga o autocommit, põe o isolamento em `REPEATABLE READ` (ou `SERIALIZABLE`) e marca a conexão como somente leitura. O verificador recusa outra combinação.
2. Para cada ambiente (`production` e `sandbox`), roda:

   ```java
   VerificationReport report =
       AuditVerifier.over(connection, VerifierOptions.defaults(), clock)
           .verify("production", ScopeSelection.all());
   String json = report.toJson();
   ```

3. Lê `passed`, `complete`, `checkpoint_findings`, `scopes`, `signals` e `not_covered`. Uma lacuna ou um evento retroativo pedem a conferência contra a WORM.
4. O relatório deste modo não prova sozinho que um checkpoint não foi trocado. A comparação com o export da WORM, com as versões de cada chave, e a validação do carimbo contra o TrustStore do ambiente são da verificação completa (`WormVerifier`), que roda sobre a mesma conexão e está em `docs/dev/anchor.md`.

## Verificação

- `MerkleTest`: vetores do Certificate Transparency de 1 a 8 folhas, provas de 1 a 33 folhas, recusas, prefixos, nó ímpar, folha, ordem e cabeçalho com o `created_at` fixado.
- `ChainVerifierTest` e `ChainVerifierIT`: os ataques à cadeia, sem e com o banco, os números lidos do `jsonb`, Unicode, 20.000 eventos em páginas de 500, o contexto de conta, a transação somente leitura e o limite de tempo.
- `CheckpointVerifierTest` e `CheckpointVerifierIT`: cada regra do checkpoint numa fixture própria, as reescritas consistentes com o controle negativo, a união de escopos, a âncora por ambiente, o `genTime`, a lacuna, o evento retroativo e os dois limites do modo.
- `GenTimeRulesTest` e `GenTimePrecisionIT`: as regras de tempo e o relógio em segundo inteiro, em `.500` e em microssegundos.
- `VerifierReportTest`, `LogPiiScanTest`, `ArchitectureTest`, `ProfilesHealthTest` e `AuditVerifyDocsTest`.
