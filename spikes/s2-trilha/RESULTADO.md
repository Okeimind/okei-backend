# Resultado do spike S2, parte 1

Escopo desta parte: trilha encadeada com apêndices concorrentes sob a RLS de tenant, hash do evento por JCS e SHA-256, checkpoint Merkle das cabeças carimbado pela TSA local e verificação contra a âncora, com a latência de append medida. Keystore, chaves de signatário, crypto-shredding e restaurações ficam para a parte 2, que completa este arquivo.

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

## Decisões tomadas no spike

- Regra da árvore de Merkle da seção 7.
- JCS própria, com as regras da seção 6, em vez de biblioteca.
- Formato do evento sem o hash, `prev_hash` nulo no primeiro evento e `occurred_at` com milissegundos.
- Tolerância de 5 minutos entre o `genTime` e o instante do checkpoint, valor escolhido para o spike.
- Ids de checkpoint contíguos, atribuídos sob trava consultiva.
- O pedido do carimbo acontece dentro da transação do checkpoint, com a trava consultiva segura; em produção o tempo de resposta da ACT entra nessa transação.
- O achado da seção 9 sobre o novo carimbo com instante forjado.
