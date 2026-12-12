# Resultado do spike S2

O arquivo tem três partes: a parte 1 (OKEI-2.3), a parte 2a (OKEI-2.4a), que começa na seção 13, e a parte 2b (OKEI-2.4b), que completa o arquivo.

## Parte 1: trilha concorrente, JCS e âncora carimbada

OKEI-2.3, escrita pelo @dev em 2026-12-12.

Escopo desta parte: trilha encadeada com apêndices concorrentes sob a RLS de tenant, hash do evento por JCS e SHA-256, checkpoint Merkle das cabeças carimbado pela TSA local e verificação contra a âncora, com a latência de append medida. Keystore, chaves de signatário, crypto-shredding e restaurações ficam para a parte 2.

Os testes citados estão em `src/test/java/io/github/okeimind/spikes/s2/` e rodam com `./mvnw -B -f spikes/s2-trilha/pom.xml verify` (ver o [README](README.md)).

## Ambiente

| Item | Versão ou valor |
|---|---|
| JDK | 25.0.5.1 |
| Maven | 3.9.16, pelo wrapper |
| PostgreSQL | 18.7, imagem `postgres:18`, pelo Testcontainers 2.0.5 |
| Parâmetros do PostgreSQL | `max_connections=200`; os demais no padrão da imagem |
| Driver JDBC | `org.postgresql:postgresql` 42.7.14 |
| EU DSS | 6.5.1 (`dss-service`, `dss-validation`, `dss-policy-jaxb`, `dss-crl-parser-x509crl`, `dss-utils-apache-commons`) |
| Bouncy Castle | 1.87 |
| Jackson | 3.1.8 (`tools.jackson.core:jackson-databind`) |
| AC e TSA de teste | `okei-devtools`: raiz, intermediária e TSA RSA 3072 com SHA-256, "TESTE" no titular, em memória |
| Máquina | Apple M5, 10 núcleos, 16 GB; Docker Desktop 29.7.2 com 10 CPUs e 7,7 GB para a VM |

A máquina rodava outras cargas durante as medições: a carga média ficou entre 11 e 26 nos 10 núcleos. Os números de latência abaixo valem com essa ressalva.

## Respostas

### 1. Forma do módulo e banco

O spike é um módulo Maven fora do reactor, que herda o pom pai por `relativePath`, com `okei.devtools-ban.skip` em `false` e o `okei-devtools` só em `test`, como o S1. `./mvnw -q verify` na raiz não o compila.

A V1 (`okei-platform/src/main/resources/db/migration/V1__baseline_roles.sql`) é lida da árvore do repositório pelo caminho que o Failsafe recebe em `okei.v1.migration`, montado a partir de `okei.root`. Não há cópia. O superusuário da imagem aplica a V1 e, em seguida, `src/main/resources/s2/trail-schema.sql` e `src/main/resources/s2/anchor-schema.sql`. Os testes da âncora criam um banco novo no mesmo cluster para cada teste, porque as tabelas de checkpoint não têm tenant; a V1 rodou sem ajuste em mais de um banco do cluster.

### 2. RLS nas tabelas da trilha

`audit_chain` (cabeça de cada escopo) e `audit_event` têm `ENABLE` e `FORCE ROW LEVEL SECURITY`, dono `app_migrator` e uma única política `tenant_isolation`, permissiva, com a expressão do guia `docs/dev/tenant-isolation.md`, inclusive a condição de `app.xact_id`. O `app_api` e o `app_worker` têm `SELECT` e `INSERT` nas duas tabelas e `UPDATE` só em `last_seq` e `last_hash` da cabeça. `SELECT ... FOR UPDATE` exige `UPDATE` em pelo menos uma coluna, e o grant por coluna basta.

Testes em `trail/TrailAppendIT`:

- o catálogo confere `relrowsecurity`, `relforcerowsecurity`, o dono e a política com `app.xact_id` em `USING` e em `WITH CHECK`;
- sem contexto, `count(*)` devolve zero nas duas tabelas, e o administrador, que ignora a RLS, vê as linhas;
- com o contexto de outra conta da mesma organização, a leitura do escopo devolve zero linhas e o append falha por não achar a cabeça;
- criar a cabeça de outra conta falha com `42501`;
- as cinco variáveis copiadas para a sessão (`set_config(..., false)`) não abrem a transação seguinte: zero linhas e append recusado.

Controle negativo: sem a condição de `app.xact_id` nas políticas, o teste do catálogo e o do contexto que sobra na sessão falham.

### 3. Apêndices concorrentes no mesmo escopo

O append roda na transação de negócio do chamador: `SELECT last_seq, last_hash FROM audit_chain WHERE scope = ? FOR UPDATE`, monta o evento com `seq = último + 1` e `prev_hash = último hash`, grava o evento e atualiza a cabeça. O instante do evento é lido do `Clock` depois da trava.

`fiftyConcurrentAppendsInTheSameScopeProduceAContiguousChain`: 50 threads, cada uma com a própria conexão do `app_api`, aberta antes e liberada junto por um latch. Cada transação abre o contexto, registra `pg_backend_pid()` e `pg_current_xact_id()`, acrescenta e faz `COMMIT`. Resultado: 50 conexões distintas, 50 transações distintas, `seq` de 1 a 50 sem lacuna nem repetição, cada `prev_hash` igual ao hash do anterior, cada hash recalculado igual ao gravado e a cabeça em 50 com o hash do último evento.

Controle negativo: sem o `FOR UPDATE`, o mesmo teste falha com `duplicate key value violates unique constraint "audit_event_pkey"`. A chave primária `(scope, seq)` é uma segunda barreira: sem a trava, escritores simultâneos colidem em vez de bifurcar a cadeia.

A serialização por `SELECT ... FOR UPDATE` sob a RLS manteve a sequência contígua. O spike não encontrou nada que contrarie esse desenho.

### 4. Rollback

`rolledBackAppendLeavesNoGapNoEventAndNoHeadChange`: depois de 3 eventos, uma transação acrescenta (recebe `seq` 4) e faz `ROLLBACK`. A cabeça continua em 3 com o mesmo hash, há 3 eventos, e o append seguinte recebe `seq` 4 com `prev_hash` igual ao hash do evento 3.

### 5. Escopos independentes

`appendsInDifferentScopesDoNotBlockEachOther`: a primeira transação acrescenta no escopo A e fica aberta, segurando a trava da cabeça de A. A segunda, com `lock_timeout` de 5 s, acrescenta no escopo B e faz `COMMIT`; nesse momento o `pg_stat_activity` mostra a primeira em `idle in transaction`. Controle: uma terceira transação no escopo A, com `lock_timeout` de 200 ms, falha com `55P03` (`lock_not_available`), o que mostra que a trava de A estava de fato segura. Depois do `COMMIT` da primeira, A recebe o `seq` 2.

### 6. Hash do evento e JCS

O hash é `SHA-256(JCS(evento sem o campo hash))`, em hexadecimal minúsculo. O evento sem o hash é:

```json
{"data":{...},"occurred_at":"2026-12-07T17:03:22.418Z","prev_hash":"<hex>","scope":"envelope:<id>","seq":7,"type":"signer.signed"}
```

`prev_hash` é `null` no primeiro evento do escopo. `occurred_at` sai em UTC com milissegundos, e o instante é truncado em milissegundos na criação, para o texto ser função do valor gravado em `timestamptz`. `data` é gravado em `jsonb` e lido de volta para recalcular o hash; os testes de concorrência e de ataque recalculam todos os hashes a partir do `jsonb` e conferem com os gravados.

Escolha da implementação (consulta ao Maven Central em 2026-12-12):

| Candidata | Licença | Resultado |
|---|---|---|
| `com.apicatalog:titanium-jcs` 3.0.0 | Apache-2.0, sem dependência de runtime | Falha o vetor do menor número positivo do Apêndice B: escreve `4.9e-324` em vez de `5e-324`. Usa o `Double.toString` do JDK, que escreve pelo menos dois dígitos. |
| `io.github.erdtman:java-json-canonicalization` 1.1, a implementação Java citada no Apêndice G da RFC | Apache-2.0 | Passa os números do Apêndice B. Não recusa surrogate isolado: a string `"\udead"` sai como `"?"`, então duas entradas diferentes têm a mesma forma canônica. A RFC exige erro nesse caso. Última versão de 2018. |

Nenhuma das duas atende a RFC inteira, e o spike usa uma implementação própria (`jcs/Jcs.java`), sem dependência nova de runtime. Regras:

- objetos com as propriedades ordenadas por `String.compareTo`, que compara unidades UTF-16 como inteiros sem sinal, como pede a seção 3.2.3;
- strings com os escapes da seção 3.2.2.2 e erro em surrogate isolado;
- números pelo `Number::toString` do ECMAScript. Os dígitos vêm do `Double.toString` do JDK, que desde o JDK 19 escolhe o decimal mais curto que volta ao mesmo double. Quando o JDK escreve dois dígitos, o código procura um decimal de um dígito que também volte ao mesmo double e, se houver, usa o mais próximo do valor exato (empate para o dígito par). Isso corrige o caso `5e-324`;
- `NaN` e infinito são recusados. Inteiros Java precisam estar entre -(2^53 - 1) e 2^53 - 1; fora disso o double perde precisão e dois `seq` diferentes teriam a mesma forma canônica. `Double` e `BigDecimal` viram o double mais próximo, como faria um parser JSON.

Testes em `jcs/JcsTest`:

- os 24 valores do Apêndice B, e `NaN` e infinito recusados;
- o exemplo da seção 3.2.2 dá a forma ordenada da seção 3.2.3 e os bytes UTF-8 da seção 3.2.4;
- os dados de ordenação da seção 3.2.3 saem na ordem esperada;
- os 32 caracteres de controle, `\u007f`, `/`, aspas e barra invertida;
- surrogate isolado recusado, direto e vindo de texto JSON; propriedade repetida recusada na leitura;
- o mesmo evento com as propriedades em ordem diferente, e com `7.0` no lugar de `7`, dá o mesmo hash; outro `seq` dá outro hash;
- conferência diferencial dos números contra a implementação do Apêndice G (usada só em teste, como oráculo): 300 mil doubles sorteados com semente fixa, entre normais, subnormais e inteiros, com resultado igual em todos.

Controle negativo: sem a correção de um dígito, os dois vetores de `5e-324` falham. A conferência diferencial com números sorteados não pegou essa mutação, porque subnormais com um só dígito significativo quase não aparecem no sorteio; quem pega é o vetor da RFC.

Conferência cruzada com uma segunda implementação, em outra linguagem: o `JcsTest` grava em `target/s2-output/event-sample.json` um evento com as chaves fora de ordem, números (`1234.5`, `1.0E21`, `1.0E-6`), texto com acento, símbolo do euro, emoji, quebra de linha e aspas, e grava o hash calculado pelo spike. O pacote Python `rfc8785` 0.1.4, lendo o arquivo com `json.load`, produziu a mesma forma canônica e o mesmo SHA-256, `afd1b68897f65364f6d4890b4e4564bbd2199f8257b907778dff92798d3858af`.

Licença: a implementação é código do próprio repositório. A biblioteca do Apêndice G entra só em escopo `test`, com Apache-2.0, e passa pela checagem de licença.

### 7. Árvore de Merkle: regra de folha e de nó ímpar

Decisão do spike: a árvore da RFC 9162 (Certificate Transparency 2.0), seção 2.1, com SHA-256.

- Dados da folha: a forma JCS, em UTF-8, de `{"hash":"<hex>","scope":"<escopo>","seq":<n>}`, a cabeça do escopo.
- Hash da folha: `SHA-256(0x00 || dados da folha)`.
- Nó interno: `SHA-256(0x01 || esquerda || direita)`.
- Com `n > 1` folhas, a subárvore da esquerda tem as primeiras `k` folhas, com `k` a maior potência de 2 menor que `n`, e a da direita tem as demais. Nó ímpar não é duplicado: sobe sozinho até encontrar par.
- Ordem das folhas: pelo escopo, com a mesma comparação de unidades UTF-16 da JCS. Cada escopo aparece uma vez por checkpoint.
- Prova de inclusão: os hashes irmãos, da folha para a raiz, gravados por folha; a verificação é o algoritmo da seção 2.1.3.2 da RFC 9162.

Os prefixos distintos impedem que uma folha seja tomada por um nó interno (`leafAndNodeUseDistinctPrefixes`). A ausência de duplicação impede que duas listas de folhas diferentes tenham a mesma raiz (`oddLeafIsNotDuplicated`). A raiz confere com os oito vetores de teste do Certificate Transparency (`rootMatchesTheCertificateTransparencyVectors`), e todas as provas de árvores de 1 a 33 folhas verificam.

Achado: a prova de inclusão sozinha não fixa o tamanho da árvore. A prova da folha 4 de uma árvore de 7 folhas também verifica com tamanho 8, porque o caminho tem o mesmo formato. Por isso o verificador recalcula a raiz com todas as folhas gravadas e confere a contagem e os índices.

### 8. Checkpoint e carimbo da raiz

> Nota (parte 2b): o carimbo passou a ser do `checkpoint_hash` do cabeçalho encadeado, e não da raiz; o job grava um checkpoint de batimento, sem folhas, quando o último tem 1 h e nenhuma cabeça avançou; o objeto vai primeiro à WORM do spike. Ver as seções 25 e 26. O texto abaixo é o registro da parte 1.

O checkpoint roda com o `app_worker`, sem contexto de tenant. As cabeças que avançaram desde o último checkpoint vêm de `list_advanced_heads()`, `SECURITY DEFINER` com dono `app_bootstrap` e `search_path` fixo, que devolve só escopo, `seq` e hash. O `app_worker` não lê `audit_event` nem `audit_chain` diretamente (zero linhas sem contexto), e o `app_api` não executa a função (`42501`). Sem cabeça que avançou, nenhum checkpoint é gravado.

O checkpoint monta a árvore, pede o carimbo da raiz pelo `OnlineTSPSource` do DSS à TSA local (`DevTsa` do `okei-devtools` em loopback, com relógio simulado) e grava, numa transação, o checkpoint (raiz, carimbo, `genTime`, instante do checkpoint, número de folhas) e as folhas com as provas. O message imprint do pedido é `SHA-256(raiz)`: os dados carimbados são os 32 bytes da raiz. O id do checkpoint é o último id + 1, atribuído sob uma trava consultiva, e os ids ficam contíguos.

Validação do carimbo (`verify/DssRootTimestampValidator`): o message imprint precisa conferir com a raiz, e o `DetachedTimestampValidator` do DSS, com a política padrão, o TrustStore só com a raiz de teste, a intermediária como certificado auxiliar, a LCR buscada no loopback e o instante de validação do relógio simulado, precisa dar `PASSED`. Resultados (`timestampValidatorAcceptsOnlyTheTrustedTsaOverTheSameRoot`):

| Caso | Resultado |
|---|---|
| Carimbo da TSA de teste sobre a mesma raiz | válido |
| Carimbo de uma TSA de outra AC, fora do TrustStore | `INDETERMINATE/NO_CERTIFICATE_CHAIN_FOUND` |
| Carimbo válido conferido com outra raiz | message imprint não confere |
| Bytes que não são carimbo | token ilegível |

Conferência com ferramenta comum: o `AnchorIT` grava em `target/s2-output/` a raiz de um checkpoint, o carimbo e os certificados públicos da raiz e da intermediária de teste. Com o OpenSSL 4.1.1, `openssl ts -verify -data checkpoint-root.bin -in checkpoint-token.der -token_in -CAfile ca-root.pem -untrusted ca-intermediate.pem` respondeu `Verification: OK`; com outro arquivo em `-data`, `message imprint mismatch` e `Verification: FAILED`.

### 9. Verificação e ataques

> Nota (parte 2b): os limites medidos abaixo viraram testes que reprovam na verificação completa, que parte da WORM (seções 27 e 28). Os dois testes que mostram os ataques passando continuam, como controle negativo do modo só com o banco. O texto abaixo é o registro da parte 1.

O verificador (`verify/TrailVerifier`) tem duas etapas.

- Cadeia: recalcula o hash de cada evento a partir dos campos gravados e confere `seq` contíguo a partir de 1, `prev_hash` igual ao hash recalculado do anterior e hash gravado igual ao recalculado. Aponta o primeiro registro inválido.
- Âncora: para cada checkpoint, confere ids contíguos, o conjunto de folhas, a raiz recalculada com todas as folhas, o carimbo e a distância entre o `genTime` lido do carimbo e o instante do checkpoint (até 5 minutos no spike). Para cada folha do escopo, confere a prova de inclusão e compara a cabeça recalculada no `seq` ancorado com a folha.

Situação de cada evento: aprovado (cadeia íntegra até ele e coberto por checkpoint que confere), sem âncora (cadeia íntegra até ele e posterior ao último checkpoint do escopo) ou reprovado (a cadeia quebra nele ou antes, ou o checkpoint que o cobre não confere).

Eventos sem âncora (`eventsAfterTheLastCheckpointAreUnanchoredUntilTheNextCheckpoint`): com 4 eventos ancorados e 3 acrescentados depois, os eventos 5 a 7 saem sem âncora e a verificação passa; o checkpoint seguinte tem a folha com `seq` 7, e os 7 eventos saem aprovados.

Ataques de quem tem escrita no banco. O atacante é o administrador, que ignora a RLS (`DatabaseAttacker`). O spike não tem o gatilho contra `UPDATE` e `DELETE` nem os papéis só-INSERT da tabela de eventos; o código registra que isso é só o modelo do atacante. Cadeia de 8 eventos ancorada; o alvo é o evento 4.

| Ataque | Quem pega | Resultado |
|---|---|---|
| Apagar o evento, sem recalcular | cadeia | primeiro inválido: 4 (lacuna de `seq`) |
| Alterar o conteúdo, sem recalcular | cadeia | primeiro inválido: 4 (hash não confere) |
| Inserir um evento forjado que aponta certo para o anterior | cadeia | primeiro inválido: 5 (o seguinte não aponta para o forjado) |
| Trocar a ordem de 4 e 5 | cadeia | primeiro inválido: 4 |
| Reescrita completa e consistente apagando o evento | âncora | o evento ancorado 8 sumiu; eventos 1 a 7 reprovados |
| Reescrita consistente alterando o conteúdo | âncora | cabeça recalculada no `seq` 8 diferente da folha |
| Reescrita consistente inserindo um evento | âncora | cabeça no `seq` 8 diferente da folha |
| Reescrita consistente trocando a ordem | âncora | cabeça no `seq` 8 diferente da folha |
| Reescrita consistente e troca do hash na folha | raiz | raiz recalculada não confere |
| Reescrita consistente e checkpoint refeito (folhas, provas e raiz), com o carimbo original | carimbo | message imprint não confere |
| Idem, com carimbo novo de uma TSA de outra AC | carimbo | cadeia de certificados não encontrada |
| Idem, com carimbo novo da mesma TSA três dias depois, mantendo o instante do checkpoint | instante | `genTime` a mais de 5 minutos do instante do checkpoint |
| Apagar um checkpoint do meio | ids | id faltando |

Nos ataques sem recálculo, a verificação só da cadeia, sem a comparação com a âncora, também reprova. Na reescrita consistente, a cadeia sozinha passa, e só a âncora reprova; o outro escopo do mesmo checkpoint continua aprovado. O controle com a cadeia intacta passa antes de cada ataque.

Controle negativo da âncora (`consistentRewriteOfTheWholeChainIsCaughtOnlyByTheStampedCheckpoint`): com a comparação entre a cabeça recalculada e a folha desligada (`compareAnchoredHeads = false`), as quatro reescritas consistentes passam e os eventos saem aprovados. O teste falharia se essa verificação fosse removida.

Mutações usadas como controle negativo, todas feitas à mão e revertidas: correção de um dígito da JCS removida; `FOR UPDATE` removido; condição de `app.xact_id` removida das políticas; comparação com a âncora desligada; TSA de outra AC no lugar da TSA de teste.

Limites medidos, com testes que mostram que o ataque passa:

- Novo carimbo com instante forjado (`restampWithForgedCheckpointTimeIsNotCaughtFromTheDatabaseAlone`). Quem tem escrita no banco e acesso à mesma TSA reescreve a cadeia, refaz o checkpoint, pede um carimbo novo da raiz e grava como instante do checkpoint o `genTime` desse carimbo. A verificação feita só com o banco passa. A raiz original guardada fora do banco denuncia a troca.
- Último checkpoint apagado (`deletedCheckpointInTheMiddleIsCaughtAndTheLastOneLeavesEventsUnanchored`). Os eventos que só ele cobria voltam a sair sem âncora, e a verificação passa.
- Janela sem âncora. Eventos posteriores ao último checkpoint podem ser reescritos, truncados ou acrescentados por quem tem escrita no banco, e o checkpoint seguinte ancora o que estiver gravado. A âncora prova o estado da cadeia no `genTime`, sem atestar a origem de cada evento.

Achado: o carimbo impede reescrever a cadeia só para quem não consegue carimbos da mesma TSA. Com acesso a ela, basta pedir um carimbo novo e trocar o instante do checkpoint. A detecção nesse caso depende de uma cópia do checkpoint fora do banco, como um objeto com retenção imutável, ou de conferir o `genTime` contra a periodicidade esperada dos checkpoints.

### 10. Relógio

`occurred_at` vem do `Clock` injetado no `AuditTrail`, lido depois da trava da cabeça. O instante do checkpoint vem do `Clock` injetado no `Checkpointer`. A TSA e a LCR de teste usam o mesmo relógio simulado, e a validação do carimbo usa o instante desse relógio. `occurredAtComesFromTheInjectedClockTruncatedToMilliseconds` confere o instante gravado com o relógio simulado, inclusive depois de avançar 90 segundos. Nenhum teste asserta tempo com o relógio real; a latência é medida com `System.nanoTime()` e não é asserida.

O verificador compara o `genTime` do carimbo com o instante do checkpoint. A diferença entre os dois serve também de sinal independente do relógio local.

### 11. Latência de append

Método (`trail/AppendLatencyIT`): cada amostra é uma transação inteira do `app_api`, abrir o contexto de tenant, acrescentar um evento e fazer o `COMMIT`, medida com `System.nanoTime()`. Os escritores usam conexões próprias, abertas antes da medição, e começam cada rodada juntos numa barreira. Cenários:

- 50 escritores no mesmo escopo, 10 rodadas;
- 50 escritores, cada apêndice num escopo diferente, 10 rodadas;
- 1 escritor no mesmo escopo, 500 apêndices em sequência;
- o mesmo, com a conexão do administrador, que ignora a RLS, para comparação.

Cada cenário tem 500 amostras; a primeira rodada (50 apêndices) aquece a JVM e o banco e fica fora. Percentis pelo método do posto mais próximo. Resultado das três últimas execuções, em milissegundos (mediana / p95 / p99):

| Cenário | Execução 1 | Execução 2 | Execução 3 |
|---|---|---|---|
| 50 escritores, mesmo escopo | 111,17 / 271,02 / 333,01 | 66,48 / 154,73 / 215,08 | 83,23 / 187,15 / 246,90 |
| 50 escritores, um escopo por apêndice | 19,47 / 32,58 / 35,07 | 19,14 / 38,20 / 40,42 | 11,09 / 13,47 / 15,14 |
| 1 escritor, em sequência, `app_api` com RLS | 2,00 / 5,75 / 11,46 | 1,69 / 3,24 / 4,10 | 1,70 / 2,30 / 2,65 |
| 1 escritor, em sequência, administrador sem RLS | 2,01 / 2,74 / 3,19 | 1,44 / 2,04 / 2,30 | 2,50 / 5,17 / 10,86 |

Em oito execuções ao todo (as cinco primeiras sem o cenário do administrador), as medianas ficaram entre 66 e 226 ms no mesmo escopo, entre 11 e 38 ms com um escopo por apêndice e entre 1,7 e 3,7 ms em sequência. O maior p99 no mesmo escopo foi 1108 ms, na execução com a carga mais alta da máquina.

Leitura:

- No mesmo escopo, cada transação segura a trava da cabeça até o `COMMIT`, e os 50 apêndices da rodada entram em fila. A mediana é a espera de metade da fila. O tempo da rodada inteira dividido por 50 ficou entre 4,6 e 7,1 ms por apêndice nas três últimas execuções.
- Com um escopo por apêndice não há espera pela trava; o custo vem de 50 transações com `COMMIT` simultâneo no mesmo PostgreSQL, numa VM com a máquina carregada.
- A diferença entre o `app_api` com RLS e o administrador sem RLS ficou dentro da variação entre execuções. Dos custos da marca de transação do guia, o id de transação já é consumido pelo append, que escreve, e a falta de plano paralelo não pesa em consultas pela chave primária.

### 12. Licenças e chaves

`./mvnw -B -f spikes/s2-trilha/pom.xml -Plicense-check verify` passa. A AC e as TSAs de teste são geradas em memória a cada execução; nenhuma chave nem `.p12` é gravado em disco. Os arquivos de `target/s2-output/` têm só certificados públicos, a raiz e o carimbo. O `PrivateKeyFilesTest` roda no `./mvnw -B -Plicense-check verify` da raiz.

## Decisões tomadas na parte 1

- Regra da árvore de Merkle da seção 7.
- JCS própria, com as regras da seção 6, em vez de biblioteca.
- Formato do evento sem o hash, `prev_hash` nulo no primeiro evento e `occurred_at` com milissegundos.
- Tolerância de 5 minutos entre o `genTime` e o instante do checkpoint, valor escolhido para o spike.
- Ids de checkpoint contíguos, atribuídos sob trava consultiva.
- O pedido do carimbo acontece dentro da transação do checkpoint, com a trava consultiva segura; em produção o tempo de resposta da ACT entra nessa transação.
- O achado da seção 9 sobre o novo carimbo com instante forjado.

## Parte 2a: keystore separado, crypto-shredding e restaurações

OKEI-2.4a, escrita pelo @dev em 2026-12-12. A parte 2b (âncora conferida contra a WORM) completa este arquivo.

Escopo: keystore PostgreSQL numa segunda instância, com chaves de signatário embrulhadas; subchaves por HKDF; destruição da chave com lápides em três fontes; força bruta sem a chave; restauração do banco principal depois da destruição; restauração combinada com a união das lápides; queda no meio da destruição; latência de unwrap.

Os testes desta parte estão em `src/test/java/io/github/okeimind/spikes/s2/keystore/`, `.../worm/` e `.../shred/` e rodam no mesmo `./mvnw -B -f spikes/s2-trilha/pom.xml verify`. O ambiente é o da parte 1, com uma segunda instância `postgres:18` pelo Testcontainers para o keystore e, nos testes de restauração, um par novo de instâncias com arquivamento de WAL.

### 13. Keystore numa segunda instância

O keystore roda noutro contêiner `postgres:18`, com administrador próprio (`okei_keystore_admin`), banco `okei_keystore` e dois papéis do próprio cluster: `ks_migrator`, dono das tabelas, e `ks_app`, o runtime. As senhas são geradas a cada execução. O esquema fica em `src/main/resources/s2/keystore/keystore-schema.sql`, diretório próprio, fora das migrações do banco principal.

| Tabela | Colunas |
|---|---|
| `kek` | `version`, `wrapped_data_key`, `created_at`, `retired_at` |
| `signer_key` | `key_ref` (UUID aleatório, chave primária), `account_id`, `environment`, `wrapped_key`, `kek_version`, `created_at` |
| `tombstone_log` | `key_ref`, `destroyed_at` |

O `ks_app` tem `SELECT` e `INSERT` em `kek` e `tombstone_log` e `SELECT`, `INSERT` e `DELETE` em `signer_key`. Um gatilho recusa `UPDATE`, `DELETE` e `TRUNCATE` em `tombstone_log`, inclusive para o administrador.

Testes em `keystore/KeystoreIT`:

- os dois contêineres são diferentes, com administradores diferentes; os papéis `app_*` não existem no cluster do keystore e os `ks_*` não existem no cluster do principal; a credencial do `ks_app` não abre o banco principal;
- as colunas das três tabelas são exatamente as da tabela acima: `signer_key` não tem dado pessoal;
- `tombstone_log` aceita `INSERT` e recusa `UPDATE`, `DELETE` e `TRUNCATE`, do `ks_app` e do administrador.

### 14. Embrulho, subchaves e KMS

A chave do signatário tem 32 bytes de `SecureRandom`. O embrulho é AES-256-GCM com nonce aleatório de 12 bytes e tag de 16 bytes; a coluna `wrapped_key` guarda `nonce || cifrado || tag`, 60 bytes. A AAD é `key_ref || account_id`, os 16 bytes de cada UUID, sem separador, porque os dois têm tamanho fixo. Ao desembrulhar, a AAD sai do `key_ref` pedido e do `account_id` da linha.

A KEK de dados (versão 1) é gerada pelo "KMS" do spike e guardada em `kek` embrulhada por ele. O KMS é uma chave mestra AES-256 gerada na construção do objeto, só em memória: nenhum método a devolve, nada a grava, e cada execução gera outra. Ele embrulha a KEK de dados com AES-256-GCM e AAD `okei-s2-kek-v<versão>`.

Subchaves: HKDF-SHA256 (RFC 5869) sem sal, com o rótulo como `info` e 32 bytes de saída: `trail-hmac-v1`, `field-enc-v1` e `image-enc-v1`. A implementação é do próprio spike, sobre o `HmacSHA256` do JDK.

Testes:

- `KeyMaterialTest`: os casos 1 e 3 da RFC 5869; as três subchaves são diferentes entre si e da chave, iguais em duas derivações e diferentes para outra chave; o embrulho volta à chave só com a mesma AAD (`key_ref` trocado, conta trocada, os dois trocados de lugar e outra KEK falham); a KEK de dados só abre com a mesma versão e a mesma chave mestra; nenhum dos objetos de chave mostra bytes no `toString`;
- `KeystoreIT`: o ciclo pelo banco, inclusive por outra instância; a coluna não contém a chave em claro; a linha copiada para outro `key_ref` da mesma conta, para outra conta, ou a própria linha com a conta trocada, falham ao desembrulhar; com outro KMS, a KEK de dados não abre.

### 15. Caches de 60 segundos

Há dois caches em memória, com validade de 60 s contada da gravação pelo `Clock` injetado: a chave do signatário desembrulhada, por `key_ref`, e a KEK de dados, por versão. A leitura não renova a validade. Com o relógio em gravação + 60 s, a entrada já não vale.

- `TtlCacheTest`: a entrada vale em 59,999 s e some em 60 s; leituras a cada 11 s não estendem a validade.
- `KeystoreIT.cachedKeyIsServedForSixtySecondsAndThenUnwrappedAgain`: em 59,999 s a chave vem do cache, sem leitura no keystore e sem ida ao KMS; em 60 s, a chave e a KEK de dados são desembrulhadas de novo.
- `ShreddingIT.anotherInstanceKeepsTheDestroyedKeyInCacheForAtMostSixtySeconds`: outra instância que tinha a chave em cache ainda a serve 59,999 s depois de ter lido, mesmo depois da destruição, e deixa de servir em 60 s. A instância que destrói tira a chave do próprio cache na hora.

### 16. Destruição e ordem dos passos

A destruição (`shred/KeyShredder`) tem três passos, nesta ordem:

1. objeto de lápide no WORM, `tombstones/<key_ref>.json`, com o JSON canônico (JCS) de `key_ref`, `destroyed_at` e `reason`;
2. linha em `signer_key_tombstone` no banco principal (`key_ref`, `destroyed_at`, `reason`), gravada pelo `app_worker`;
3. no keystore, numa transação: `DELETE` da linha de `signer_key` e `INSERT` em `tombstone_log`.

As duas lápides fora do keystore vêm antes da destruição. Entre elas, o WORM vem primeiro: é a única fonte que nenhuma restauração dos dois bancos desfaz, então a intenção de destruir fica registrada nela antes de qualquer outro efeito. Com o principal primeiro, uma queda depois desse passo seguida de uma restauração combinada perderia a única lápide, e o expurgo seria esquecido.

Cada passo é idempotente: o objeto do WORM só é gravado se a chave ainda não existe (a WORM recusa a sobrescrita), e as duas tabelas usam `ON CONFLICT (key_ref) DO NOTHING`. Repetir a destruição completa o que falta e mantém a primeira lápide de cada fonte. O `signer_key_tombstone` não tem tenant nem RLS; só guarda o identificador opaco.

Testes em `shred/ShreddingIT`:

- depois da destruição, as três lápides existem, a linha de `signer_key` não, o objeto do WORM tem só `key_ref`, `destroyed_at` e `reason`, a chave não abre nem na instância que a tinha em cache nem numa nova, e as outras duas chaves da conta continuam abrindo;
- os campos cifrados do signatário abrem com a subchave de campo antes da destruição, e a chave não existe depois;
- repetir a destruição com outro motivo e uma hora depois, e reaplicar a primeira lápide, não muda nada: as três fontes têm a lápide original, o objeto do WORM tem os mesmos bytes, e aplicar a união depois não apaga nada;
- destruir um `key_ref` que não existe só grava as lápides.

O spike não grava o evento de destruição na trilha.

### 17. Força bruta sem a chave

O signatário de teste tem o telefone cifrado em `signer.phone_enc` e o HMAC dele, com a subchave `trail-hmac-v1`, no evento `signer.created` da trilha. Os telefones de teste são gerados por código com o DDD 00, que não existe: o espaço da busca são os 10 mil números de `+5500900000000` a `+5500900009999`, e o telefone verdadeiro está nele.

O atacante tem o banco principal (lê o HMAC do evento), o keystore inteiro e o KMS: para cada chave da conta que ele consegue desembrulhar, calcula o HMAC de cada telefone do espaço e compara.

`ShreddingIT.bruteForceOverTheSmallPhoneSpaceFindsTheValueOnlyWhileTheKeyExists`: antes da destruição, a busca acha o telefone verdadeiro (controle positivo). Depois, com as duas chaves que restam na conta, nenhum dos 10 mil telefones confere. Sem o controle positivo, o teste não distinguiria a chave destruída de uma busca errada; a mutação da busca errada, na seção 23, mostra que ele pega esse caso.

### 18. Restaurações

Método: PITR de verdade, com backup-base e WAL arquivado, para os dois bancos. Cada instância sobe com `archive_mode=on` e copia cada segmento de WAL completo para um diretório do contêiner. O teste tira o backup-base com `pg_basebackup`, grava mais dados, marca o ponto `before_purge` com `pg_create_restore_point`, destrói a chave e arquiva o WAL corrente. "Restaurar para antes do expurgo" sobe um segundo servidor no mesmo contêiner, noutra porta, a partir de uma cópia do backup-base, com `restore_command` lendo o arquivo de WAL e `recovery_target_name = 'before_purge'`, e espera a promoção. O servidor original continua no ar com o estado atual. Um signatário criado depois do backup-base e antes do ponto aparece no servidor restaurado, o que mostra que o WAL foi reaplicado até o ponto (`test/.../Pitr.java`, `shred/RestoreIT`).

O WORM fica num diretório fora dos dois bancos, e nenhuma restauração o toca. Cada caso usa um par novo de contêineres.

| Caso | Teste | Resultado |
|---|---|---|
| Principal restaurado para antes da destruição, keystore intacto | `mainRestoredToBeforeThePurgeBringsCiphertextAndHmacButNotTheKey` | O principal restaurado não tem a lápide dele e traz o `key_ref`, o HMAC e as colunas cifradas com os mesmos bytes de antes. A chave não existe no keystore; a subchave de outra chave não decifra o telefone; a força bruta com as chaves que restam não acha nada. A verificação nomeada (`destroyedKeysStillInKeystore`, vazia) passa, com a lápide vinda do `tombstone_log` e do WORM. Reaplicar a lápide do WORM devolve a lápide ao principal restaurado. |
| Restauração combinada: principal e keystore para antes da destruição | `combinedRestoreBringsTheKeyBackAndOnlyTheWormTombstoneRemovesItAgain` | A chave volta ao keystore, decifra o telefone, e a força bruta volta a achá-lo. Só o WORM tem a lápide. Sem aplicar a união, a verificação de invariante falha e aponta a chave (controle negativo). Com a união aplicada, a chave é apagada, o `tombstone_log` ganha a lápide, a verificação passa, a força bruta não acha mais nada e as outras chaves continuam iguais. |
| Só o principal sobrevive com a lápide | `onlyTheMainTombstoneSurvivesAndTheUnionStillRemovesTheKey` | Keystore restaurado para antes, principal atual, WORM sem as lápides. A união, só com a lápide do principal, apaga a chave. |
| Só o `tombstone_log` do keystore sobrevive com a lápide | `onlyTheKeystoreTombstoneLogSurvivesAndTheUnionStillRemovesTheKey` | Principal restaurado para antes, WORM sem as lápides, e no keystore só a linha de `signer_key` volta de uma cópia lógica tirada antes da destruição (restauração parcial de tabela). A união, só com o `tombstone_log`, apaga a chave. |
| Só o WORM sobrevive com a lápide | o caso combinado acima | As duas bases voltam para antes da destruição; a lápide vem só do WORM, e a união apaga a chave. |

Nos dois casos de fonte única com o WORM vazio, o WORM do teste é outro diretório: a estrutura do spike não perde objetos, e o caso serve para mostrar que cada fonte basta sozinha. O caso do `tombstone_log` sozinho não acontece com PITR do keystore inteiro, porque a linha da chave e a lápide estão na mesma transação; por isso ele usa a restauração parcial de tabela.

A união (`shred/TombstoneUnion`) lê as três fontes, calcula a verificação de invariante (os `key_ref` de qualquer lápide que ainda estão em `signer_key`) e, ao ser aplicada, apaga de novo essas chaves e grava no `tombstone_log` as lápides que faltam, com o instante mais antigo entre as fontes, numa transação. Ela não grava no principal nem no WORM; repetir a destruição a partir da lápide faz isso (seção 19).

### 19. Queda no meio da destruição

`shred/ShredCrashIT` injeta uma falha logo depois de cada passo, em dois signatários por caso. Estado final de cada caso, gerado pelo teste em `target/s2-output/shred-crash.md`:

| Queda depois de | Lápide no WORM | Lápide no principal | tombstone_log | Chave no keystore | Invariante aponta | Repetir a destruição | Aplicar a união |
|---|---|---|---|---|---|---|---|
| lápide no WORM (`WORM_TOMBSTONE_WRITTEN`) | sim | não | não | sim | sim | apaga; as três lápides ficam completas | apaga e grava o tombstone_log; a lápide do principal continua faltando |
| lápide no principal (`MAIN_TOMBSTONE_WRITTEN`) | sim | sim | não | sim | sim | apaga; as três lápides ficam completas | apaga e grava o tombstone_log |
| `DELETE` e `tombstone_log`, antes do `COMMIT` (`KEYSTORE_BEFORE_COMMIT`) | sim | sim | não | sim | sim | apaga; as três lápides ficam completas | apaga e grava o tombstone_log |
| `COMMIT` do keystore (`KEYSTORE_COMMITTED`) | sim | sim | sim | não | não (nada pendente) | nada a fazer | nada a fazer |

Em nenhum caso há chave apagada sem a lápide no WORM. O estado intermediário é sempre o admitido: lápide gravada com a chave ainda no keystore. A queda antes do `COMMIT` do keystore desfaz o `DELETE` e a lápide do `tombstone_log` juntos. Nos casos intermediários, a verificação de invariante aponta as duas chaves; repetir a destruição apaga uma e completa as três lápides; aplicar a união apaga a outra. A outra chave da conta continua abrindo em todos os casos.

Uma falha ao gravar no WORM, antes do primeiro passo, não muda nada: a destruição não começa e precisa ser repetida.

A ordem fixada satisfaz o critério. A queda depois do primeiro passo, seguida da união, deixa a chave apagada e o `tombstone_log` gravado, mas o principal sem a lápide até a destruição ser repetida (seção "Achados").

### 20. O que a simulação prova e o que só o ambiente real prova

A simulação prova, com PostgreSQL 18 de verdade e o mecanismo de PITR do próprio PostgreSQL:

- que um backup do principal anterior à destruição traz os dados cifrados e o HMAC, sem a chave, e que eles ficam ilegíveis com o keystore atual;
- que uma restauração combinada dos dois bancos traz a chave de volta, que a chave volta a abrir os dados até a união ser aplicada, e que a união das três fontes a apaga de novo;
- que cada fonte de lápide basta sozinha para a união;
- que a ordem dos passos e a transação do keystore deixam um estado seguro numa queda depois de qualquer um dos passos.

Só o ambiente real prova a retenção de 7 dias de WAL, backups-base e snapshots do keystore; o bloqueio de snapshot manual e de cópia entre regiões por IAM; o PITR gerenciado do provedor; a imutabilidade do WORM (Object Lock em modo compliance); a alta disponibilidade do keystore. O WORM do spike é um diretório com a regra no código, e quem tem acesso ao sistema de arquivos apaga os objetos. O backup-base e o arquivo de WAL do spike ficam no mesmo contêiner do servidor.

Até a retenção vencer (até 8 dias depois da destruição), a chave destruída é recuperável por quem tem o WAL arquivado, o backup ou os arquivos do keystore e o `Decrypt` no KMS; a união das lápides não protege desse caso.

### 21. Latência de unwrap

Método (`keystore/UnwrapLatencyIT`): o mesmo da seção 11. Massa de 10 mil chaves de contas diferentes num banco novo do keystore, depois de `VACUUM ANALYZE`. Cada amostra é uma chamada do unwrap por uma conexão do `ks_app` aberta antes, medida com `System.nanoTime()`. Cada cenário tem 500 amostras, depois de 50 chamadas de aquecimento fora da conta. Percentis pelo posto mais próximo. Cenários:

- cache frio da chave e da KEK: caches esvaziados antes de cada chamada; inclui a leitura da linha, a leitura da KEK, o KMS e o AES-GCM;
- cache frio da chave, KEK em cache: uma chave diferente por chamada; inclui a leitura da linha e o AES-GCM;
- cache quente: 100 chaves já desembrulhadas, lidas em rodízio, sem ida ao keystore.

Resultado de três execuções, em microssegundos (mediana / p95 / p99):

| Cenário | Execução 1 | Execução 2 | Execução 3 |
|---|---|---|---|
| Cache frio da chave e da KEK | 465,3 / 767,0 / 1635,0 | 357,0 / 529,6 / 589,1 | 530,3 / 665,0 / 701,6 |
| Cache frio da chave, KEK em cache | 217,1 / 256,9 / 297,8 | 175,2 / 220,6 / 254,6 | 260,6 / 331,0 / 358,3 |
| Cache quente da chave | 0,1 / 0,3 / 0,4 | 0,1 / 0,1 / 0,2 | 0,1 / 0,2 / 0,3 |

A carga média da máquina ficou entre 7 e 14 nos 10 núcleos durante as execuções.

Leitura: com a KEK em cache, o custo da chave fria é a ida ao keystore, uma consulta pela chave primária numa conexão aberta, no mesmo computador. Em produção entra a latência de rede até a instância do keystore. A ida ao KMS do spike é local; um KMS gerenciado custa uma chamada de rede a cada 60 s por versão de KEK e por instância. O cache quente fica abaixo de 1 µs.

Tamanho: com 10 mil chaves, `signer_key` com o índice da chave primária ocupa cerca de 195 bytes por chave (193 a 195 nas três execuções), acima da estimativa de cerca de 120 bytes por chave usada no dimensionamento do keystore. Para 10 milhões de chaves, a mesma proporção dá cerca de 1,9 GB.

### 22. Estrutura WORM do spike

`worm/WormStore`: um diretório local; a regra fica no código. `put` grava um arquivo temporário e cria a chave com link físico, que falha se a chave existe: a sobrescrita é recusada e uma queda no meio não deixa objeto parcial na chave. `delete` sempre recusa. Os arquivos ficam só para leitura. A chave é validada (segmentos com letras minúsculas, dígitos, `.`, `_` e `-`, sem sair do diretório). A classe não conhece lápides; `shred/WormTombstones` a usa com o prefixo `tombstones/`. A parte 2b reusa a mesma classe para os checkpoints e acrescenta o que falta (gravação condicional e versões). Forma escolhida: diretório, sem o SeaweedFS.

`WormStoreTest`: grava e lê; recusa sobrescrita e mantém o primeiro conteúdo; recusa remoção; outra instância sobre o mesmo diretório vê os objetos e também recusa sobrescrita; a listagem por prefixo não mostra temporários; chaves que saem do diretório são recusadas.

### 23. Controles negativos por mutação

Cada controle foi desligado à mão, um de cada vez, e os testes do controle rodaram contra a mutação. Todas as mutações foram revertidas.

| Mutação | Testes que reprovam |
|---|---|
| Embrulho e desembrulho sem AAD | `KeystoreIT.wrappedKeyCopiedToAnotherKeyRefOrAccountIsRefused` |
| Cache sem validade (a entrada nunca vence) | `TtlCacheTest` (2 testes); `KeystoreIT.cachedKeyIsServedForSixtySecondsAndThenUnwrappedAgain`; `ShreddingIT.anotherInstanceKeepsTheDestroyedKeyInCacheForAtMostSixtySeconds` |
| Destruição sem tirar a chave do cache da instância | `ShreddingIT.destructionWritesTheThreeTombstonesAndOnlyThatKeyStopsUnwrapping` |
| Ordem invertida: keystore primeiro, WORM por último | `ShredCrashIT.crashAfterEachStepNeverLeavesAKeyDestroyedWithoutTheWormTombstone` |
| `DELETE` e `tombstone_log` fora da mesma transação (autocommit) | `ShredCrashIT.crashAfterEachStepNeverLeavesAKeyDestroyedWithoutTheWormTombstone` |
| União sem a fonte WORM | `RestoreIT.combinedRestoreBringsTheKeyBackAndOnlyTheWormTombstoneRemovesItAgain` |
| União lida, mas não aplicada no keystore | `RestoreIT` (3 testes); `ShredCrashIT.crashAfterEachStepNeverLeavesAKeyDestroyedWithoutTheWormTombstone` |
| HMAC da trilha com a subchave de campo (busca errada) | `ShreddingIT.bruteForceOverTheSmallPhoneSpaceFindsTheValueOnlyWhileTheKeyExists` |
| Destruição sem o `DELETE` da chave | `ShreddingIT` (5 testes) |
| WORM aceita sobrescrita | `WormStoreTest` (2 testes) |
| WORM aceita remoção | `WormStoreTest.refusesDelete` |
| Lápide do principal sem `ON CONFLICT` (repetição não idempotente) | `ShredCrashIT.crashAfterEachStepNeverLeavesAKeyDestroyedWithoutTheWormTombstone`; `ShreddingIT.repeatingTheDestructionCompletesNothingNewAndKeepsTheFirstTombstones` |
| Mesmo rótulo de HKDF para HMAC e campo | `KeyMaterialTest.subkeysAreDistinctPerLabelAndReproducible` |
| `tombstone_log` sem o gatilho de só inserção | `KeystoreIT.tombstoneLogOnlyAcceptsInserts` |
| Destruição sem a lápide no WORM | `RestoreIT` (2 testes); `ShredCrashIT.crashAfterEachStepNeverLeavesAKeyDestroyedWithoutTheWormTombstone` |

Na primeira rodada, a mutação de tirar o evict da destruição passou: o teste avançava o relógio depois de pôr a chave em cache, e a validade já tinha acabado na destruição. O teste foi corrigido para ler a chave logo antes, e a mutação passou a reprovar. A mutação do cache sem validade foi rodada duas vezes: na primeira, o `TtlCacheTest` reprovou antes dos testes de integração; na segunda, só com eles.

### 24. Licenças, chaves e logs

Nenhuma dependência nova: o embrulho, o HKDF e o HMAC usam o JCE do JDK; os testes usam o Testcontainers já declarado. `./mvnw -B -f spikes/s2-trilha/pom.xml -Plicense-check verify` passa. Nenhuma chave, senha ou `.p12` é gravado ou versionado: a chave mestra do KMS, as chaves de signatário e as senhas dos bancos são geradas em memória a cada execução, e o WORM do teste fica em `target/`. Os objetos de chave (`SignerSubkeys`, `InMemoryKms`, `DataKey`) não mostram bytes no `toString`, as falhas de AES-GCM não levam bytes de entrada, e as asserções sobre chaves e HMAC comparam por igualdade sem imprimir os valores. Os arquivos de `target/s2-output/` desta parte têm só latências e o estado das quedas. Os testes da parte 1 continuam verdes no mesmo `verify`.

## Decisões tomadas na parte 2a

- Ordem da destruição: WORM, principal, keystore (seção 16).
- AAD do embrulho com os 16 bytes de cada UUID, sem separador.
- HKDF sem sal, com o rótulo como `info`.
- Validade dos caches contada da gravação, sem renovação na leitura.
- WORM do spike em diretório local, numa classe própria.
- Restauração por PITR real com backup-base e WAL, em vez de cópia lógica ou clone de banco.

## Achados da parte 2a

- A ordem fixada (lápides antes, keystore por último) satisfaz o critério nas quatro quedas testadas, sem passo de reconciliação na subida. A queda logo depois da lápide do WORM deixa o principal sem a lápide até a destruição ser repetida; a união sozinha apaga a chave e completa só o `tombstone_log`. Repetir a destruição a partir das lápides do WORM completa o principal, como o caso do principal restaurado mostra.
- O `tombstone_log` não tem coluna de motivo. Uma lápide que sobrevive só no `tombstone_log` apaga a chave, mas não reconstrói o motivo no principal nem no WORM.
- Na restauração combinada, a chave restaurada abre os dados até a união ser aplicada. Reabrir o serviço só depois de aplicar a união é o que impede o uso nesse intervalo.
- A destruição depende do WORM disponível: sem ele, nada é gravado e a destruição não começa.
- Outra instância serve uma chave destruída por até 60 s a partir da leitura que a pôs em cache.
- Tamanho medido de cerca de 195 bytes por chave com o índice, acima da estimativa de cerca de 120 bytes usada no dimensionamento.

## Parte 2b: âncora conferida contra a WORM

OKEI-2.4b, escrita pelo @dev em 2026-12-12.

Escopo: checkpoints encadeados com o carimbo sobre o cabeçalho, objeto gravado primeiro na WORM do spike, anterior lido da WORM antes de montar o próximo, checkpoint de batimento sem folhas, verificação completa que parte da listagem da WORM, segunda versão numa chave, os ataques à âncora que a parte 1 deixou passar e o sinal do `genTime` sem a WORM.

Todos os testes desta parte usam o relógio simulado, o PostgreSQL 18 da parte 1, um banco novo por teste e um diretório da WORM por teste. Rodam no mesmo `./mvnw -B -f spikes/s2-trilha/pom.xml -Plicense-check verify`.

### 25. O que mudou em relação à parte 1

Carimbo sobre o cabeçalho. O cabeçalho do checkpoint N é `{"created_at", "id", "leaf_count", "merkle_root", "prev_checkpoint_hash"}`, com `created_at` em ISO-8601 UTC até microssegundos. `checkpoint_hash = SHA-256(JCS(cabeçalho))`, com a JCS da seção 6, e a TSA carimba esses 32 bytes: o message imprint do pedido é `SHA-256(checkpoint_hash)`. `prev_checkpoint_hash` é o `checkpoint_hash` do N-1, nulo só no primeiro. Na parte 1, o carimbo era da raiz.

Conferência com ferramenta comum: o `AnchorIT` grava agora `checkpoint-hash.bin` no lugar de `checkpoint-root.bin`. Com o OpenSSL 4.1.1, `openssl ts -verify -data checkpoint-hash.bin -in checkpoint-token.der -token_in -CAfile ca-root.pem -untrusted ca-intermediate.pem` respondeu `Verification: OK`; com outro arquivo em `-data`, `message imprint mismatch` e `Verification: FAILED`.

Checkpoint de batimento. Sem cabeça que avançou, o job grava um checkpoint com zero folhas e a raiz da lista vazia da RFC 9162, `SHA-256("")` = `e3b0c442...b855`, quando o último checkpoint tem 1 h ou mais pelo relógio simulado. Antes de 1 h, não grava. Sem nenhum checkpoint, não há batimento. `leaf_count` aceita zero, e `Merkle.root` da lista vazia devolve essa raiz.

Esquema (`anchor-schema.sql`): `audit_checkpoint` ganhou `prev_checkpoint_hash`, `checkpoint_hash`, `worm_key` e `worm_version_id`, e `leaf_count >= 0`. A função `event_hash_at(scope, seq)`, `SECURITY DEFINER` com dono `app_bootstrap`, devolve só o hash gravado do evento; o `app_worker` a executa e o `app_api` não (`42501`). O job a usa para conferir as folhas de um checkpoint regravado da WORM.

Ordem WORM antes do banco. O job da parte 1 pede o carimbo dentro da transação do checkpoint, com a trava consultiva. A gravação na WORM entrou no mesmo lugar: o job monta o checkpoint, carimba, grava o objeto na WORM e só então insere a linha e faz o `COMMIT`. Uma falha na gravação da WORM desfaz a transação sem deixar nada. Uma queda depois da WORM e antes do `COMMIT` deixa o objeto sem a linha, o estado que a rodada seguinte trata (seção 26). A regravação a partir da WORM faz o próprio `COMMIT` antes de o job montar o checkpoint seguinte, para que uma queda depois dela não deixe dois checkpoints faltando no banco. A transação aberta durante a TSA e a WORM continua sendo uma simplificação do spike.

### 26. Estrutura WORM com versões e o job diante da WORM

Como a WORM foi simulada. A mesma `worm/WormStore` da parte 2a, um diretório local com a regra no código, ganhou:

- `putIfAbsent`: grava só se a chave não existir (link físico, que falha se a chave existe) e devolve o identificador da versão;
- `versions`: lista as versões da chave, da mais antiga para a mais nova, cada uma com identificador;
- `appendVersionWithoutCondition`, visível só no pacote e chamado pelos testes por `WormTestAccess`: acrescenta uma versão a uma chave que existe, como uma gravação sem a condição num bucket versionado.

A primeira versão é o arquivo da chave, com identificador `"1"`; as seguintes ficam em `.versions/<chave>/<n>`, com identificador `"<n>"`. Nenhuma chave válida começa por ponto, e a listagem por prefixo não mostra as versões. No provedor, o identificador é opaco. `WormStoreTest`: a segunda escrita condicional é recusada e a listagem devolve uma versão; a remoção continua recusada; o caminho de teste acrescenta versões em ordem e a chave continua lendo a primeira. Os testes das lápides da parte 2a continuam verdes sobre a mesma classe.

Objeto do checkpoint (`anchor/CheckpointWorm`): chave `checkpoints/{ambiente}/{id com 20 dígitos}`, com o ambiente fixo `test` nos testes. O conteúdo é a forma JCS de `{"checkpoint_hash", "header", "leaves", "tsa_gen_time", "tsa_token"}`, com o carimbo em Base64 e, em cada folha, índice, escopo, `seq`, cabeça e prova. Não há dado de tenant: o escopo é um id opaco. A linha do banco é igual ao objeto quando a forma JCS dela é igual aos bytes da versão e ela aponta a chave e a versão.

Antes de montar o N, o job lê a última chave da WORM e a compara com o último checkpoint do banco (`ChainedCheckpointIT`):

| Estado | Rodada | Teste |
|---|---|---|
| Último do banco igual à última chave | segue | todos os testes que gravam |
| Queda simulada entre a WORM e o banco (objeto do N gravado, linha não) | grava a linha a partir do objeto, registra `anchor_restored_from_worm`, confere as folhas e grava o seguinte | `crashBetweenTheWormAndTheDatabaseIsRestoredFromTheWormAndTheJobGoesOn` |
| Cauda de dois checkpoints apagada do banco, e também todos, com um evento coberto alterado | não grava; `anchor_divergence`; a escrita condicional recusa reusar o id que sobrou livre | `deletedTailStopsWithDivergenceAndTheConditionalWriteRefusesToReuseAnId` (2 casos) |
| Último do banco diferente do objeto da mesma chave (carimbo novo 4 minutos depois) | não grava; `anchor_divergence` | `lastCheckpointDifferentFromItsWormObjectStopsWithDivergence` |
| Só o último apagado, com um evento coberto alterado | regrava a linha, registra `anchor_restored_from_worm`; a folha não confere com o hash gravado do evento; `anchor_divergence`; não grava o seguinte | `onlyTheLastDeletedWithACoveredEventAlteredIsRestoredThenStopsWithDivergence` |
| Só o último apagado, com os eventos intactos | regrava a linha, registra `anchor_restored_from_worm` e grava o seguinte na mesma rodada | `onlyTheLastDeletedWithTheEventsIntactIsRestoredAndTheNextIsWritten` |

Nos dois casos do último apagado, a verificação completa feita antes da rodada reprova (seção 27). Com o evento alterado, a verificação só com o banco feita depois da rodada reprova, porque a linha regravada volta a cobrir os eventos. Em toda rodada que grava depois de regravar, o resultado traz o registro da restauração antes do checkpoint seguinte.

Os nomes `anchor_restored_from_worm` e `anchor_divergence` são valores do resultado da rodada (`Checkpointer.Signal`), com o motivo da divergência em `Checkpointer.Divergence`. Métrica, log e alerta não fazem parte do spike.

### 27. Verificação completa

`TrailVerifier.verifyAgainstWorm` parte da listagem de `checkpoints/{ambiente}/` e, antes das conferências da parte 1:

- confere que os ids das chaves são contíguos de 1 até a última (`WORM_KEY_MISSING`);
- reprova chave com mais de uma versão (`WORM_EXTRA_VERSION`) e compara cada linha com a versão mais antiga;
- reprova chave sem linha no banco (`CHECKPOINT_MISSING_IN_DATABASE`), linha diferente da versão mais antiga (`CHECKPOINT_DIFFERS_FROM_WORM`) e linha sem chave na WORM (`CHECKPOINT_MISSING_IN_WORM`).

Depois valem as conferências da parte 1 sobre o cabeçalho encadeado: ids contíguos no banco, `checkpoint_hash` recalculado do cabeçalho, encadeamento, conjunto de folhas, raiz recalculada com todas as folhas, carimbo do `checkpoint_hash` recalculado contra o TrustStore, janela do `genTime`, ordem do `genTime`, cabeças contra as folhas e provas de inclusão.

O modo só com o banco (`verify`) continua para diagnóstico. O relatório traz o modo e, nele, `notCovered` com `RESTAMPED_CHECKPOINT` e `DELETED_LAST_CHECKPOINTS`: esse modo não cobre a troca do checkpoint por um carimbado de novo nem os checkpoints apagados do fim.

Testes (`WormVerificationIT`, sobre três checkpoints com eventos e um de batimento):

| Caso | Resultado |
|---|---|
| Trilha e checkpoints intactos | passa nos dois modos; só o modo do banco declara o que não cobre |
| Linha do último apagada; depois, também a do 2 | `CHECKPOINT_MISSING_IN_DATABASE` em cada id; o modo do banco passa com o último apagado |
| Linha gravada sem a WORM, pelo checkpointer de controle | `CHECKPOINT_MISSING_IN_WORM` |
| Chave fora da sequência gravada sem passar pelo job | `WORM_KEY_MISSING` e `CHECKPOINT_MISSING_IN_DATABASE` |
| Segunda versão numa chave, linha igual à primeira | `WORM_EXTRA_VERSION` |
| Cadeia reescrita, checkpoints refeitos e carimbados de novo, cada objeto refeito como segunda versão e a linha apontando para ela | `WORM_EXTRA_VERSION` e `CHECKPOINT_DIFFERS_FROM_WORM` em cada id; o modo do banco passa |

### 28. Ataques à âncora

Mesmo atacante da parte 1: o administrador do banco, que ignora a RLS (`DatabaseAttacker`), com acesso à mesma TSA e sem acesso de remoção à WORM; ele nunca chama a WORM. `forgeCheckpoints` refaz um intervalo de checkpoints para a cadeia como está gravada (cabeças, provas, raiz, encadeamento e `checkpoint_hash`) e pede um carimbo novo de cada um com o relógio simulado no instante escolhido. Cadeia com três checkpoints; o evento 5 é coberto só pelo 3. Antes de cada ataque, a cadeia intacta passa nos dois modos.

| Ataque | Verificação completa | Modo só com o banco | Teste |
|---|---|---|---|
| (a) Evento alterado, checkpoint 3 refeito com carimbo novo da mesma TSA três dias depois, instante do checkpoint trocado pelo `genTime` novo | reprova: `CHECKPOINT_DIFFERS_FROM_WORM` no 3 | passa; lacuna entre 2 e 3 como sinal | `AnchorAttackIT.rewriteWithANewStampFromTheSameTsaFailsTheFullVerification` |
| (a) Idem, 4 minutos depois, instante mantido, dentro da tolerância | reprova: `CHECKPOINT_DIFFERS_FROM_WORM` no 3 | passa, sem lacuna | idem |
| (b) Evento alterado e último checkpoint apagado | reprova: `CHECKPOINT_MISSING_IN_DATABASE` no 3 | passa; eventos 5 e 6 sem âncora | `deletedLastCheckpointFailsTheFullVerification` |
| (c) Cauda apagada (2 e 3) e evento alterado; o job rodado em seguida | o job para com divergência; reprova: chaves 2 e 3 sem linha | passa | `deletedTailReanchoredByTheJobFailsTheFullVerification` |
| (c) Idem, com todos os checkpoints apagados | o job para com divergência; reprova: chaves 1 a 3 sem linha | passa | idem |
| (c) Depois da divergência, a cadeia reescrita reancorada pelo job sem a WORM, com carimbos legítimos | reprova: linha do id reusado diferente da WORM e as demais chaves sem linha | passa, com todos os eventos aprovados | idem |
| Segunda versão na chave | reprova (seção 27) | não se aplica | `WormVerificationIT` |
| `genTime` fora de ordem | reprova | reprova | `GenTimeSignalIT.genTimeOutOfOrderFails` |
| Checkpoint do meio trocado e os seguintes carimbados de novo | reprova | lacuna, sem reprovar | `GenTimeSignalIT.middleCheckpointReplacedAndRestampedToTheEndShowsAGapWithoutFailing` |

O job normal, que lê o anterior da WORM, não reancora a cauda apagada: ele para com `anchor_divergence`. A reancoragem do ataque (c), como o gate da parte 1 a descreveu, só acontece com o job sem a WORM (`Checkpointer.withoutWorm`, o comportamento da parte 1 com o encadeamento), que existe só como controle dos testes. Mesmo nesse caso a verificação completa reprova, porque o id reusado já está na WORM com outro conteúdo.

Os dois testes da parte 1 que mostram os ataques passando (`restampWithForgedCheckpointTimeIsNotCaughtFromTheDatabaseAlone` e `deletedCheckpointInTheMiddleIsCaughtAndTheLastOneLeavesEventsUnanchored`) continuam no `AnchorIT` como controle negativo do modo só com o banco; o primeiro confere também que o objeto da WORM ainda tem a raiz original.

### 29. Sinal do `genTime` sem a WORM

O verificador confere, em cada checkpoint, nos dois modos:

- distância entre o `genTime` e o `created_at` até 5 minutos, para antes ou para depois; fora disso, `STAMP_TIME_MISMATCH`. É a regra da parte 1. O `genTime` pode sair antes do `created_at`, mesmo com o `created_at` lido antes do pedido: a TSA de teste devolve o `genTime` truncado no segundo, o `created_at` guarda microssegundos, e o relógio da TSA pode estar atrás do relógio do job;
- `genTime` crescente com o id; fora de ordem, `GEN_TIME_OUT_OF_ORDER`;
- intervalo entre `genTime` consecutivos acima de 1 h + 15 min: lacuna (`anchor_gap`), no relatório com os dois ids e o intervalo, sem reprovar.

A tolerância e o limite da lacuna ficam em `TrailVerifier.Options` (padrão 5 min e 75 min).

Testes (`GenTimeSignalIT`, cinco checkpoints com 1 h entre um e outro, dois com eventos e três de batimento, no modo só com o banco):

| Cenário | Resultado |
|---|---|
| Cadeia intacta com batimento | intervalos de exatamente 1 h; sem lacuna; passa |
| Último checkpoint refeito com instante e carimbo 10 minutos antes do `genTime` do anterior | reprova: `GEN_TIME_OUT_OF_ORDER` no 5 |
| Evento coberto pelo 3 alterado, 3 a 5 refeitos e carimbados 10 minutos depois do último | passa; lacuna entre 2 e 3 com o intervalo; a verificação completa reprova |
| Tolerância de 3 minutos e carimbos novos 4 minutos depois | reprova com `STAMP_TIME_MISMATCH` nos três; com a tolerância padrão, passa |

Relógio com fração de segundo (`GenTimePrecisionIT`, relógio simulado em `10:00:00.500Z`): os outros testes usam segundos inteiros, e por isso não pegavam o caso. Com dois checkpoints com eventos e um de batimento, o `genTime` sai 0,5 s antes do `created_at`, e a cadeia intacta passa nos dois modos, sem nenhum problema de checkpoint. Um cabeçalho com instante 6 minutos depois do `genTime` reprova com `STAMP_TIME_MISMATCH`.

Correção depois do gate: a primeira versão desta parte contava a janela só do `created_at` para frente. Com o relógio em fração de segundo, essa regra reprovava a cadeia intacta. A distância absoluta da parte 1 voltou.

Esse sinal sozinho não basta. A variante de 4 minutos do ataque (a) cabe na tolerância e não deixa lacuna. Uma queda da TSA, da WORM ou do job produz a mesma lacuna que a troca de um checkpoint do meio. A lacuna é sinal para conferir contra a WORM, que decide.

### 30. Controles negativos por mutação

Cada controle foi desligado, um de cada vez, por um script local que troca o trecho, roda os testes das classes do controle e devolve o arquivo original. Todas compilaram, todas foram revertidas e todas fizeram pelo menos um teste reprovar. Na mutação da comparação com a WORM, os cinco testes de ataque reprovam na asserção de que a verificação completa não passa.

| Mutação | Testes que reprovam |
|---|---|
| Comparação com a WORM desligada na verificação completa (a verificação completa passa a deixar os três ataques passarem) | `AnchorAttackIT.deletedLastCheckpointFailsTheFullVerification`; `AnchorAttackIT.deletedTailReanchoredByTheJobFailsTheFullVerification` (2 casos); `AnchorAttackIT.rewriteWithANewStampFromTheSameTsaFailsTheFullVerification` (2 casos); `WormVerificationIT.keysThatAreNotContiguousFail`; `WormVerificationIT.rowEqualToTheSecondVersionAndDifferentFromTheFirstFails`; `WormVerificationIT.rowMissingInTheDatabaseFails`; `WormVerificationIT.rowWithoutAKeyInTheWormFails`; `WormVerificationIT.secondVersionInACheckpointKeyFailsEvenWithTheRowEqualToTheOldest` |
| Sem o sentido "banco contido na WORM" (linha sem chave aceita) | `WormVerificationIT.rowWithoutAKeyInTheWormFails` |
| Sem o sentido "WORM contida no banco" (chave sem linha aceita) | `AnchorAttackIT.deletedLastCheckpointFailsTheFullVerification`; `AnchorAttackIT.deletedTailReanchoredByTheJobFailsTheFullVerification` (2 casos); `WormVerificationIT.keysThatAreNotContiguousFail`; `WormVerificationIT.rowMissingInTheDatabaseFails` |
| Linha comparada com a versão mais nova da chave | `WormVerificationIT.rowEqualToTheSecondVersionAndDifferentFromTheFirstFails`; `WormVerificationIT.secondVersionInACheckpointKeyFailsEvenWithTheRowEqualToTheOldest` |
| Segunda versão aceita | `WormVerificationIT.rowEqualToTheSecondVersionAndDifferentFromTheFirstFails`; `WormVerificationIT.secondVersionInACheckpointKeyFailsEvenWithTheRowEqualToTheOldest` |
| Ids das chaves sem a conferência de contiguidade | `WormVerificationIT.keysThatAreNotContiguousFail` |
| Encadeamento não conferido no verificador | `ChainedCheckpointIT.checkpointsAreChainedAndAlteringThePreviousAfterTheNextIsStampedFailsTheNext` |
| `genTime` fora de ordem aceito | `GenTimeSignalIT.genTimeOutOfOrderFails` |
| Lacuna não apontada | `AnchorAttackIT.rewriteWithANewStampFromTheSameTsaFailsTheFullVerification`; `GenTimeSignalIT.middleCheckpointReplacedAndRestampedToTheEndShowsAGapWithoutFailing` |
| Tolerância fixa em 5 minutos, sem ler a opção | `GenTimeSignalIT.stampToleranceIsConfigurable` |
| Job sem ler o anterior da WORM | `AnchorAttackIT.deletedTailReanchoredByTheJobFailsTheFullVerification` (2 casos); `ChainedCheckpointIT.crashBetweenTheWormAndTheDatabaseIsRestoredFromTheWormAndTheJobGoesOn`; `ChainedCheckpointIT.deletedTailStopsWithDivergenceAndTheConditionalWriteRefusesToReuseAnId` (2 casos); `ChainedCheckpointIT.lastCheckpointDifferentFromItsWormObjectStopsWithDivergence`; `ChainedCheckpointIT.onlyTheLastDeletedWithACoveredEventAlteredIsRestoredThenStopsWithDivergence`; `ChainedCheckpointIT.onlyTheLastDeletedWithTheEventsIntactIsRestoredAndTheNextIsWritten` |
| Job sem conferir as folhas regravadas contra os eventos | `ChainedCheckpointIT.onlyTheLastDeletedWithACoveredEventAlteredIsRestoredThenStopsWithDivergence` |
| Regravação da WORM sem o registro da restauração | `ChainedCheckpointIT.crashBetweenTheWormAndTheDatabaseIsRestoredFromTheWormAndTheJobGoesOn`; `ChainedCheckpointIT.onlyTheLastDeletedWithACoveredEventAlteredIsRestoredThenStopsWithDivergence`; `ChainedCheckpointIT.onlyTheLastDeletedWithTheEventsIntactIsRestoredAndTheNextIsWritten` |
| Linha gravada e confirmada no banco antes do objeto na WORM | `ChainedCheckpointIT.crashBetweenTheWormAndTheDatabaseIsRestoredFromTheWormAndTheJobGoesOn` |
| Sem checkpoint de batimento | `ChainedCheckpointIT.heartbeatWritesAnEmptyCheckpointWhenTheLastIsOneHourOldAndNothingAdvanced`; `GenTimeSignalIT.genTimeOutOfOrderFails`; `GenTimeSignalIT.intactChainWithHeartbeatHasNoGap`; `GenTimeSignalIT.middleCheckpointReplacedAndRestampedToTheEndShowsAGapWithoutFailing`; `GenTimeSignalIT.stampToleranceIsConfigurable` |
| Carimbo sobre a raiz em vez do `checkpoint_hash` | `AnchorIT.checkpointStampsTheAdvancedHeadsAndAnIntactTrailVerifies`; `AnchorIT.consistentRewriteOfTheWholeChainIsCaughtOnlyByTheStampedCheckpoint` (4 casos); `AnchorIT.deletedCheckpointInTheMiddleIsCaughtAndTheLastOneLeavesEventsUnanchored`; `AnchorIT.eventsAfterTheLastCheckpointAreUnanchoredUntilTheNextCheckpoint`; `AnchorIT.forgingTheCheckpointForTheRewrittenChainIsCaught`; `ChainedCheckpointIT.checkpointsAreChainedAndAlteringThePreviousAfterTheNextIsStampedFailsTheNext`; `ChainedCheckpointIT.crashBetweenTheWormAndTheDatabaseIsRestoredFromTheWormAndTheJobGoesOn`; `ChainedCheckpointIT.heartbeatWritesAnEmptyCheckpointWhenTheLastIsOneHourOldAndNothingAdvanced`; `ChainedCheckpointIT.lastCheckpointDifferentFromItsWormObjectStopsWithDivergence`; `ChainedCheckpointIT.onlyTheLastDeletedWithACoveredEventAlteredIsRestoredThenStopsWithDivergence`; `ChainedCheckpointIT.onlyTheLastDeletedWithTheEventsIntactIsRestoredAndTheNextIsWritten` |
| Escrita da WORM sem a condição (a chave existente ganha versão) | `WormStoreTest` (3 testes, numa primeira rodada); `ChainedCheckpointIT.deletedTailStopsWithDivergenceAndTheConditionalWriteRefusesToReuseAnId` (2 casos) |
| Janela do `genTime` só do `created_at` para frente (a regra da primeira versão desta parte) | `GenTimePrecisionIT.intactChainTakenAtAFractionOfASecondPassesInBothModes` |
| Janela do `genTime` sem limite para antes do `created_at` | `GenTimePrecisionIT.genTimeMoreThanTheToleranceBeforeTheCheckpointTimeFails` |

### 31. O que só o provedor real prova

A simulação prova a lógica de quem usa a WORM: a ordem WORM antes do banco, a comparação nos dois sentidos, a versão mais antiga como referência, a escrita condicional como guarda do id e os casos do job. Ela não prova a imutabilidade: quem tem acesso ao sistema de arquivos apaga ou troca os arquivos do diretório, e o identificador de versão é um número sequencial.

Só o provedor real prova (OKEI-12.8): o modo compliance do Object Lock; que apagar uma versão e encurtar a retenção são recusados, inclusive para a administração da conta; a escrita condicional (gravar só se a chave não existir) e a listagem de versões pela API; as permissões da identidade que grava em `checkpoints/`, sem apagar objeto ou versão, sem mudar retenção e sem configurar o bucket; e que a credencial de administração do banco não escreve nesse prefixo. No spike, a separação é só de modelo: o atacante não chama a WORM.

### 32. Licenças, chaves e logs

Nenhuma dependência nova. `./mvnw -B -f spikes/s2-trilha/pom.xml -Plicense-check verify` passa. Nenhuma chave, senha ou `.p12` é gravado ou versionado; a WORM dos testes fica em `target/s2-worm/`. Os objetos de checkpoint têm o carimbo, que é público, e nenhum dado de tenant. As comparações entre linha e objeto são de bytes e devolvem só verdadeiro ou falso; nenhum teste escreve o carimbo inteiro em log ou relatório, e as asserções sobre objetos e carimbos comparam por igualdade de bytes sem imprimir os valores. Os testes da parte 1 e da parte 2a continuam verdes no mesmo `verify`.

## Decisões tomadas na parte 2b

- Versões da WORM do spike no mesmo diretório, com a primeira versão no arquivo da chave e as seguintes em `.versions/`.
- Objeto do checkpoint como JCS, com a comparação entre linha e objeto feita pela forma JCS da linha.
- Gravação na WORM dentro da transação do checkpoint, antes do `INSERT`, e regravação a partir da WORM em transação própria.
- Janela do `genTime` com a distância absoluta da parte 1, até 5 minutos para antes ou para depois do `created_at`, configurável. A primeira versão contava só para frente e reprovava cadeias intactas com relógio em fração de segundo; foi corrigida depois do gate.
- Leitura do hash gravado do evento pelo job por `event_hash_at(scope, seq)`, como a leitura das cabeças.
- Checkpointer sem a WORM mantido só como controle dos testes.

## Achados da parte 2b

- A parada do job vale para a rodada. Depois de regravar o último checkpoint da WORM e achar uma folha que não confere, a rodada para com `anchor_divergence`; a rodada seguinte já encontra o banco igual à WORM e grava o próximo checkpoint sobre a cadeia reescrita. A verificação continua reprovando no checkpoint regravado (`onlyTheLastDeletedWithACoveredEventAlteredIsRestoredThenStopsWithDivergence`). Se a parada precisar durar até alguém agir, o estado tem de ficar guardado fora da rodada, o que o spike não faz.
- O carimbo cobre o cabeçalho, sem o próprio carimbo. O mesmo cabeçalho pode receber outro carimbo mais tarde sem mudar o `checkpoint_hash` nem quebrar o encadeamento; a janela do `genTime` reprova se o carimbo novo passar de 5 minutos, e a WORM reprova porque o objeto tem o carimbo original.
- A leitura de JSON da parte 1 (`JsonText`) devolve número inteiro como `Double`, embora o comentário dela diga `Long`. O hash não muda, porque a JCS formata os dois do mesmo jeito; a leitura do objeto do checkpoint aceita número inteiro em qualquer dos dois.
- O job não reancora a cauda apagada; o ataque (c) com reancoragem só existe com o job sem a WORM. O que a WORM impede no job é reusar um id: a escrita condicional recusa a chave que já existe.
- Uma chave fora da sequência na WORM só aparece por gravação fora do job; a verificação aponta o id que falta e a chave sem linha.
