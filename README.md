# okei-backend

Serviço de assinatura eletrônica do Okeimind, escrito em Java com Spring Boot.

## Módulos

| Módulo | Conteúdo |
|---|---|
| `okei-signer-protocol` | Pedido de tamanho fixo e resposta trocados entre o papel `seal` e o `seal-signer`, e o OID que marca certificado de teste. Sem dependências. |
| `okei-platform` | Monólito modular. O mesmo binário roda os papéis `api`, `worker`, `seal` e `validator`. |
| `okei-seal-signer` | Processo `seal-signer`, que guarda a chave de selo e assina digests. Artefato próprio, depende só do `okei-signer-protocol`. |
| `okei-devtools` | AC, TSA e LCR de teste para o ambiente local. Não vai para produção. |

Os spikes ficam em `spikes/`, fora do reactor: cada um tem pom próprio, herda o pom pai por `relativePath` e roda com `./mvnw -f spikes/<nome>/pom.xml verify`. O `spikes/s1-pades` prova o pré-selo, o manifesto e o selo PAdES por assinatura externa; o resultado está em `spikes/s1-pades/RESULTADO.md`.

## Pacotes do okei-platform

O código fica em `io.github.okeimind.<módulo>`, um pacote por módulo lógico: `shared`, `tenancy`, `iam`, `idempotency`, `files`, `envelopes`, `signing`, `notifications`, `privacy`, `audit`, `sealing`, `webhooks`, `validator`, `usage`, `api` e `ops`. Cada pacote tem um `package-info.java` anotado com `@NullMarked` (JSpecify).

Dentro de um módulo:

- a interface pública fica na raiz do pacote do módulo;
- repositórios e entidades ficam em `<módulo>.internal`;
- cada adaptador de uma dependência externa fica em `<módulo>.adapters.<nome>`, e a porta que ele implementa tem nome terminado em `Port`.

O `ArchitectureTest` confere as regras de fronteira a cada build. Nas regras, repositório é a classe anotada com `@Repository`, com nome terminado em `Repository` ou que usa um tipo atribuível a `JdbcOperations`, `NamedParameterJdbcOperations`, `JdbcClient` ou `EntityManager`, o que inclui o `JdbcTemplate` e o `NamedParameterJdbcTemplate`; entidade é a classe anotada com `@Entity` (Jakarta Persistence) ou `@Table` (Spring Data); adaptador é a classe em `adapters` ou a classe concreta que implementa um tipo com nome terminado em `Port`.

| Regra | O que o teste recusa |
|---|---|
| Fronteira entre módulos | Classe de um módulo que usa de outro módulo um tipo fora da raiz do pacote dele, ou um repositório, entidade ou adaptador dele, mesmo na raiz. Cinco subpacotes contam como interface pública, só o pacote exato: `tenancy.environment`, `privacy.crypto`, `api.paging`, `iam.operator` e `shared.outbound`. |
| Repositórios e entidades em `internal` | Repositório ou entidade fora de `<módulo>.internal`. |
| Controllers | `@Controller` ou `@RestController` fora de `api`, `signing..web` e `validator..web`. |
| Repositórios de tenant | Repositório que não implementa `TenantScoped`. Os repositórios de tabela sem tenant ficam numa lista no próprio teste, cada um com o motivo. |
| Transação | Chamada a `append` do módulo `audit` ou a `outbox` do módulo `webhooks` vinda de método ou classe sem `@Transactional`, ou com `@Transactional(propagation = NEVER)`, `NOT_SUPPORTED` ou `SUPPORTS` (que roda sem transação quando não há uma em curso). O `@Transactional` do método vale sobre o da classe. Também recusa a autochamada em qualquer profundidade: o método transacional que faz a chamada é alcançado, por chamadas da própria instância, a partir de um método da mesma classe que não roda em transação, mesmo passando por um método intermediário anotado. |
| Validator, lista branca | Classe do `validator` que depende de algo fora desta lista: o próprio `validator`, `shared`, o JDK, as anotações JSpecify, o DSS, o Spring web (`web`, `http`, `ui`, `stereotype`, `validation` e as anotações de configuração), o Thymeleaf e o Spring JDBC, este para ler a projeção mascarada, que é tabela do próprio `validator`. Itens da lista que estão entre os proibidos abaixo continuam recusados. |
| Validator, transitiva | Classe do `validator` que alcança, direto ou por outras classes do `okei-platform`, os módulos `privacy`, `files`, `sealing` ou `webhooks`, o job da âncora (`audit.anchor`), pacote `keystore`, `KmsPort`, `StoragePort`, a `TimestampPort` e o pacote `shared.adapters.tsa`, a `WormPort` e o pacote `shared.adapters.worm`, o SDK da AWS, `Socket`, `DatagramSocket`, `URLConnection`, canais de socket do NIO, `javax.net`, `java.net.http`, clientes HTTP (HttpClient 4 e 5, OkHttp, os clientes do Spring), as fontes online do DSS, ou que chama `URL.openStream` ou `URL.openConnection`. |
| Keystore só na `privacy` | Classe fora da `privacy` que depende de classe de um pacote `keystore`, do pacote `privacy.internal.keys` ou de tipo com `Keystore` no nome, ou que é ela mesma uma classe assim. |
| `privacy` sem `audit` | Classe da `privacy` que depende de classe da `audit`. A dependência vai da `audit` para a `privacy`, pelo gancho da destruição de chave. |
| Chave só na `privacy` | Classe fora da `privacy` que depende de `SignerSubkeys`, `GeneratedDataKey`, `KmsPort` ou do pacote `privacy.internal`, que chama `KeyService.subkeys` ou que constrói `TrailHmac`, `FieldCrypto` ou `ImageCrypto` (chamada ou referência ao construtor). Os três serviços chegam como beans montados pela `privacy`; `KeyService.create` continua livre. |
| WORM e JCS em `shared` | `WormPort` ou `Jcs` fora da raiz de `shared`, e implementação da `WormPort` fora de `shared.adapters.worm`. |
| Repositório de tenant sem transação por código | Repositório que implementa `TenantScoped`, fora do `tenancy`, que alcança `TransactionTemplate` (ou outro `TransactionOperations`) ou `PlatformTransactionManager` (ou outro `TransactionManager`), direto ou por outra classe do mesmo módulo, como uma classe aninhada ou um ajudante. A transação aberta assim dentro do método não passa pelo interceptor do contexto de tenant. |
| Tratador de job sem transação suspensa | Classe que implementa `TypedJobHandler` (`JobHandler` ou `PhasedJobHandler`) e que tem, ou alcança por outras classes e por interfaces injetadas, `@Transactional(propagation = NOT_SUPPORTED)` ou a propagação escolhida por código. A conexão do job continuaria emprestada durante a chamada externa. As iscas ficam no `JobHandlerRuleTest`. |
| Cursor que sobrevive ao commit | Chamada a `Connection.setHoldability`, às sobrecargas de `createStatement`, `prepareStatement` e `prepareCall` que recebem a holdability, ou acesso ao campo `ResultSet.HOLD_CURSORS_OVER_COMMIT`. |
| Relógio | Leitura da hora atual sem o `Clock` injetado: `now` de `java.time` e `dateNow` de qualquer cronologia (`IsoChronology`, `HijrahChronology`, `JapaneseChronology`, `MinguoChronology`, `ThaiBuddhistChronology`) sem um `Clock` nos argumentos (chamada ou referência de método), `System.currentTimeMillis`, `new Date()` sem argumentos, `Calendar.getInstance` (todas as sobrecargas, também chamado pela subclasse) e os construtores de `GregorianCalendar` sem data (sem argumentos, só com zona, só com idioma, ou com zona e idioma). O `GregorianCalendar` com ano, mês e dia continua aceito. Também recusa criar relógio do sistema (`Clock.systemUTC`, `systemDefaultZone`, `system`, `tickMillis`, `tickSeconds`, `tickMinutes` e `InstantSource.system`) fora do módulo `shared`. O `System.nanoTime` fica liberado, porque mede duração e não dá data. |
| Aleatório no `iam` | Classe do `iam` que depende de `Random`, `SplittableRandom`, `ThreadLocalRandom`, `RandomGenerator`, `RandomGeneratorFactory` ou do `UuidV7Generator`, ou que chama `Math.random`. O `key_id` e o segredo da chave de API saem só do `SecureRandom`. |
| `iam` sem web | Classe do `iam` que depende de `org.springframework.web`, `org.springframework.http`, `org.springframework.boot.web`, do Spring Security, de `jakarta.servlet`, do Tomcat, do módulo `api` ou do `okei-devtools`. |
| Comparação do segredo no `iam` | Classe do `iam` que compara bytes por `Arrays` (`equals`, `compare`, `compareUnsigned`, `mismatch`) ou `ByteBuffer`, inclusive o comparador; chamada a `MessageDigest.isEqual` fora do `SecretComparator`; comparação de texto (`String.equals` e afins, `Objects.equals`) na classe que recorta a chave com `Matcher.group`. |
| Escopo de API por método | Método de controller em `/v1/**` (caminho da classe somado ao do método) sem `@PreAuthorize("hasAuthority('SCOPE_<escopo>')")`. |
| Máquinas de estado puras | Classe de `envelopes.state` que alcança, direto ou por outras classes do `okei-platform`, o Spring, `java.sql`, `javax.sql`, a JPA ou o módulo `tenancy`. |
| Outbox sem endpoint | Tipo `Outbox*` da raiz de `webhooks` ou classe de `webhooks.internal.outbox` que alcança, direto ou por outras classes, tipo de `webhooks` com `Endpoint` ou `Subscription` no nome ou num pacote `endpoints` ou `subscriptions`. O escritor grava todo tipo de webhook do catálogo, sem olhar inscrição. |
| Payload do outbox | As mesmas classes alcançando, direto ou por outras classes, os módulos `envelopes`, `signing`, `notifications`, `privacy`, `iam` ou `files`. O payload é montado só com ids, valores já mascarados e as referências do integrador como texto, nunca com entidade ou repositório do envelope nem do signatário. |
| Repositório do outbox | Classe que alcança o `OutboxRepository`, direto ou por outras classes, sem passar pelo `OutboxRows`; só o escritor e a configuração que o monta o usam. Um teste à parte procura o nome `outbox_event` nas constantes das classes compiladas e só o aceita no `OutboxRepository` e na lista dos gatilhos esperados (`MainTriggers`), que não chega ao JDBC; o nome montado em tempo de execução escapa e fica com os grants do banco. |
| Conferência dos gatilhos só no catálogo | Classe de `ops.internal.guard` que usa outra classe da aplicação além do próprio pacote, do gauge da última conclusão e da lista fixa dos papéis (`ExpectedRoleMemberships`). O `TenantSqlScanTest` confere que o SQL do pacote só cita tabela de `pg_catalog`. |

O `DataSource` fica fora dessa lista de propósito. A classe do `tenancy` que abre o contexto de tenant na conexão usa o `DataSource` e não é repositório; com ele na lista, ela passaria a precisar de `internal` e de `TenantScoped`. Um DAO que use só o `DataSource` escapa das regras de repositório e fica com a revisão de código.

Cada regra também roda contra classes-isca no pacote `archfixtures`, em `okei-platform/src/test/java/archfixtures/`, que precisam falhar. O pacote fica fora de `io.github.okeimind`, e assim nem a importação do código de produção nem a varredura de componentes do Spring alcançam as iscas.

O `CryptoBoundaryTest` confere o pacote `privacy.crypto`, também com iscas: ele chega às chaves só pela interface pública do `KeyService`, nunca pelo pacote `privacy.internal`, pela `KmsPort`, por um pacote `keystore` ou por JDBC; não compara bytes nem texto com `Arrays.equals`, `String.equals` ou semelhantes; e nenhum método público dele recebe ou devolve chave, subchave ou `byte[]` além do texto cifrado e da imagem.

O `OutboundClientRuleTest` recusa cliente HTTP e soquete fora do `shared.outbound`, direto ou por outra classe, com o adaptador S3 do storage e os clientes da WORM como exceções; o motivo e a lista estão em `docs/dev/outbound-http.md`.

As regras sobre os métodos de controller e os servlets ficam em testes próprios, cada uma com as suas iscas em `archfixtures`:

| Teste | O que o teste recusa |
|---|---|
| `ValidRequestBodyRuleTest` | Parâmetro `@RequestBody`, `@RequestPart` ou `@ModelAttribute` de método de controller, em qualquer caminho, sem `@Valid` ou `@Validated`, ou com `@Validated` de grupos que deixam o `Default` de fora; corpo lido por `HttpEntity` ou `RequestEntity`. Sem a validação, o Spring lê o corpo e não aplica as restrições do DTO. Sob a `/v1`, também o corpo que não é DTO (`InputStream`, `Reader`, `String`, `byte[]`, `Map`, `JsonNode`, `Object`), o multipart (`@RequestPart`, `MultipartFile`, `Part`), o `@ModelAttribute` explícito ou implícito, o `@RequestParam` de mapa, o `BinaryBody` fora da lista de operações binárias e o parâmetro da requisição declarado depois do corpo; em qualquer caminho, o corpo recebido por um método `@ModelAttribute` que roda antes da rota; em qualquer classe de produção, a leitura do corpo da requisição fora de uma lista fechada de classes. O `RequestBodyRoutesTest` cobra o mesmo das rotas registradas. |
| `StrictBodyAnnotationsRuleTest` | Tipo lido do corpo de uma operação da `/v1`, em qualquer profundidade, com `@JsonTypeInfo`, `@JsonSubTypes`, `@JsonUnwrapped`, `@JsonIgnoreType` ou, na classe, `@JsonIgnoreProperties`: o 422 daria o nome errado do campo, ou a leitura estrita recusaria o corpo. |
| `LiteralFirstSegmentRuleTest` | Rota de controller cujo caminho começa por variável, curinga ou expressão regular, que atenderia a `/v1` sem passar pelas regras dela; propriedade no primeiro segmento, fora da lista fixa do teste. O `IdempotentPostRoutesTest` cobra o mesmo das rotas registradas. |
| `ServletRegistrationRuleTest` | Servlet próprio da aplicação: `ServletRegistrationBean`, `@WebServlet`, `ServletContextInitializer`, classe que implementa `Servlet`, criação de qualquer `Servlet` ou registro pelo `ServletContext` ou pela API do Tomcat. Ele responderia antes do `DispatcherServlet`, sem as regras da `/v1`. O registro de filtro passa. |
| `IdempotentPostRuleTest` | Método de controller que aceita `POST` sob `/v1/**`, lido pela anotação mesclada como o Spring o lê (`@PostMapping`, `@PostExchange`, `@RequestMapping` ou `@HttpExchange` com `POST` ou sem método, no método ou na classe, anotação composta em qualquer profundidade e estereótipo de classe com o caminho), sem `@Idempotent`; `@IdempotencyExempt` com motivo em branco, fora da lista fixa do teste ou com motivo diferente do da lista; as duas anotações juntas. O `IdempotentPostRoutesTest` cobra o mesmo das rotas que a aplicação registrou. |

O `okei-seal-signer` tem um teste que procura classes do PDFBox, do DSS PAdES e do `okei-devtools` no classpath de runtime e falha se encontrar alguma, e outro que fixa a lista de dependências fora do escopo `test`. No `okei-platform` ele entra só em escopo `test`, e as regras do ArchUnit deixam as classes dele de fora.

### Limitações conhecidas do ArchitectureTest

- O ArchUnit lê bytecode e não vê SQL. Uma consulta que lê ou grava a tabela de outro módulo passa pelo teste. Essa parte da fronteira fica com os papéis do banco e com a revisão de código.
- A regra de transação segue a autochamada dentro da mesma classe, em qualquer profundidade. Não pega a cadeia que passa por várias classes, a chamada por uma referência a si mesmo obtida do contexto do Spring, o método privado anotado nem o código que roda em outra thread. A regra também só reconhece `append` e `outbox` chamados direto numa classe de `audit` ou `webhooks`; a chamada por uma interface declarada em outro módulo passa.
- O compilador copia o valor de `ResultSet.HOLD_CURSORS_OVER_COMMIT` como número, e a regra de cursor não vê o uso solto da constante. O `TenantSqlScanTest` cobre esse caso nas fontes e procura `WITH HOLD` nas classes, nas fontes e nos recursos SQL; ele também recusa `open_tenant_context`, `set_config(`, `SET LOCAL`, `SET SESSION`, `SET` ou `RESET` de variável `app.*` e `pg_settings` fora do pacote `tenancy`. Nas fontes, nas classes e nos recursos SQL, recusa trava consultiva que não seja `pg_try_advisory_xact_lock`: a de sessão, a que espera e a compartilhada.
- A regra de repositório de tenant sem transação por código segue só as classes do mesmo módulo do repositório. Não pega a transação aberta por uma classe de outro módulo, o gerenciador buscado por nome de bean ou por reflexão, nem a conexão crua de `DataSource.getConnection()`, que roda em autocommit sem contexto; esses casos ficam com a revisão de código, e o banco devolve zero linhas para eles.
- A regra transitiva do validator segue só as classes do `okei-platform`. O que acontece dentro de uma biblioteca permitida, como o DSS, fica com a lista de proibidos e com a configuração do perfil `validator`.

## Credenciais de API

O módulo `iam` gera a chave de API: `ak_live_<key_id>.<segredo>` em produção e `ak_test_<key_id>.<segredo>` no sandbox, com `key_id` de 128 bits e segredo de 256 bits, os dois do `SecureRandom`. O banco guarda só o `key_id` e o SHA-256 do segredo. O `toString()` dos tipos que carregam a chave ou o hash não mostra o conteúdo, e o gerador não escreve em log.

Toda rota em `/v1/**` exige `Authorization: Bearer <chave>`, e só esse cabeçalho: a chave em query string ou no corpo não vale. O Spring Security (7.2.0, pelo BOM do Spring Boot) roda com a configuração mínima: uma cadeia para `/v1/**` com o filtro de chave, sem sessão, CSRF, form login, HTTP Basic, logout, cache de requisição nem anônimo, e uma cadeia padrão que libera só a saúde do actuator e o despacho de erro do contêiner e responde 404 ao resto. Não há usuário em memória nem senha gerada.

| Caso | Resposta |
|---|---|
| Credencial ausente, malformada, desconhecida, com segredo errado, com o prefixo de outro ambiente, revogada ou expirada | 401 igual em todos os casos, com `WWW-Authenticate: Bearer` |
| Organização ou conta desativada | 403 |
| Escopo de API da rota ausente | 403, antes do corpo do método |
| Conta-alvo que a credencial não enxerga; recurso de outra conta ou do outro ambiente | 404 |
| Requisição recusada pelo firewall | 400 |

A ordem das checagens é: formato, comparação do hash (sempre uma, contra um resumo fixo quando o `key_id` não existe), prefixo, expiração pelo `Clock`, limite de requisições da credencial (429 com o balde esgotado), organização, conta, conta-alvo e escopo da rota. A linha da `resolve_credential` fica em cache por 15 segundos, sem o segredo nem o resultado da comparação: revogação e desativação valem em até 15 segundos, e a expiração vale na hora. A autenticação não escreve em `api_credential`. A conta-alvo vem só do parâmetro de consulta `account_id`: repetido, ele recebe 400 `bad_request` com o motivo `duplicate_parameter`; vazio ou fora do formato de identificador, 422 `validation_failed`, os dois nomeando `account_id` e depois do 401. Método de controller marcado com `@RequiresTargetAccount` é de negócio, e a credencial de organização sem `account_id` recebe ali 422 com o motivo `required`, antes de qualquer acesso a dado; as rotas da organização (contas, credenciais e uso) não têm a marca. As falhas de autenticação repetidas são limitadas por credencial e por endereço, como descrito em `docs/dev/rate-limit.md`. As rotas de credencial com o último uso ainda não existem.

O formato, as respostas, a ordem, o cache e as regras estão em `docs/dev/credenciais-de-api.md`.

## Contrato da API

O contrato da API de integração está em `docs/api/openapi.yaml`, em OpenAPI 3.1, escrito à mão, com o servidor `/v1`. Cada operação declara o escopo de API em `x-scopes`, e a operação documentada que ainda não tem rota leva `x-availability: planned`. Hoje todas as operações estão planejadas.

Toda mudança do contrato entra no `docs/api/CHANGELOG.md`, numa entrada nova com a data e o nome da operação ou do componente. O build compara os dois arquivos com os da `main` (`-Dokei.contract.baseline-ref`, outra branch, tag ou hash) e reprova a mudança sem entrada, a entrada antiga alterada e a mudança incompatível. Até a primeira publicação, a mudança incompatível passa com uma linha `Incompatível` e a data do aviso ao integrador, que é dada pelo responsável pelo produto; depois, só numa nova versão no caminho. O integrador deve tolerar campo novo na resposta e código novo de erro. As rotas, os campos, os tipos, os parâmetros e os escopos que já existem não mudam dentro da versão.

| Teste | O que confere |
|---|---|
| `OpenApiConformanceTest` | Meta-esquema do OpenAPI 3.1 (sem rede), referências só locais, servidor, respostas, `x-scopes`, `x-availability`, `Idempotency-Key` e `X-Request-Id` no contrato; rotas do Spring MVC contra as operações, nos dois sentidos, o escopo de cada método contra o `x-scopes`, o `@RequiresTargetAccount` contra o `x-target-account` e, nas listagens, os parâmetros de consulta do `@Listing` e de `@RequestParam` contra os da operação; os valores de paginação do contrato contra as constantes do código. |
| `OpenApiLintTest` | Nomes de identificador, `signing_url` só na criação do envelope e na reemissão do link, segredo em exemplo, corpo de requisição fechado, conteúdo público (sem identificador interno, host real nem dado pessoal) e as convenções: datas pelo `Timestamp`, paginação, marca de conta-alvo, respostas 409, 413 e 429 e o esquema `Error`. |
| `ContractCompatibilityTest` | O contrato contra o da versão de referência, com os `$ref` resolvidos: a tabela do que quebra e do que não quebra o integrador, e a linha `Incompatível` com o aviso. |
| `ContractBaselineTest` | A referência é um commit, e a que não existe reprova. |
| `ChangelogFormatTest`, `ChangelogRuleTest` | Formato e datas do changelog; entrada nova com o nome de tudo o que mudou; histórico só de acréscimo. |
| `PublicDocsHygieneTest` | Contrato e changelog sem identificador interno, chave, token, e-mail ou IP real, tag HTML, valor em moeda ou travessão. |
| `ContractErrorModelTest` | Respostas de erro reais (404, 405, 413 do filtro e do parser, 415, JSON malformado, tipo errado, 503 com `Retry-After`, 500, 422 cortado, recusa do Tomcat e `/error` direto) validam contra o esquema `Error`; o catálogo `x-error-codes` bate com os códigos do código nos dois sentidos. |
| `TomcatRefusalTest` | Requisição recusada pelo Tomcat antes dos filtros sai no modelo de erro, com `X-Request-Id` gerado, sem HTML; exceção de válvula do motor sai 500 no modelo, com o id do log. |
| `ErrorEndpointDirectCallTest` | `/error` chamado direto responde 404 em todo método; `sendError` abaixo de 400 também; 500 do `sendError` e da exceção em filtro continua 500. |
| `RequestBodyLimitTest` | Teto de 256 KiB na `/v1` por soquete cru: `Content-Length` acima do teto sem ler o corpo, corpo em pedaços, fronteira exata, `Content-Length` que mente, 413 antes da autenticação e igual para toda credencial, todo método que leva corpo, corpo comprimido, aninhamento profundo e a fronteira do teto de aninhamento (64 níveis lidos, 65 com 400). |
| `RequestContentTypeTest` | Tipo do corpo na `/v1` por soquete cru: só `application/json`, sem parâmetro ou em UTF-8, passa; outro tipo, outro `charset` ou a falta dele dá 415, corpo em `GET`, `HEAD`, `DELETE` ou em operação que não o declara dá 400, sem ler o corpo, antes da autenticação e com a conexão fechada. As formas de ler o corpo que a regra de build não alcança recebem o pedido que as faria funcionar. |
| `ControllerRoutesOnlyTest` | Subida do papel `api` recusada com rota funcional, em qualquer caminho, ou com outro mapeamento do Spring que possa atender a `/v1`; o contexto de hoje sobe. |
| `ApiServletMappingStartupTest` | Subida do papel `api` pelo Tomcat real recusada com outro servlet que alcance a `/v1`, inclusive um segundo `DispatcherServlet`; o contexto de hoje sobe só com o `dispatcherServlet`. |
| `JsonDocumentLimitTest` | Com o filtro desligado, o parser recusa o corpo acima do teto com o mesmo 413; o teto do parser e o do filtro vêm da mesma propriedade. |
| `ErrorFieldsLimitTest` | 5.000 erros em quatro formas dão 20 itens na ordem do corpo, com `fields_truncated`; fronteiras de 1, 20 e 21; o corpo de 51 MB com 4 milhões de campos responde depois de ler menos de 1 MiB. |
| `RequestIdContractTest` | O padrão do `X-Request-Id` no contrato e o filtro de request id dão o mesmo resultado num corpus fixo. |
| `StrictBodyTest` | Corpo estrito pela aplicação real. |
| `StrictJsonNestingTest` | O corpo no teto de 64 níveis de aninhamento é lido numa thread com 512 KiB de pilha, metade da pilha padrão do Linux x86_64; um nível acima é recusado pelo parser. |
| `NestingCeilingDocsTest` | O README, o `docs/dev/api.md` e o contrato (bloco de limites do `info` e resposta `BadRequest`) citam o mesmo teto de aninhamento do `StrictJson.MAX_NESTING_DEPTH`. |
| `BeanValidationContextTest` | Pela `/v1` real, o DTO com `@NotBlank` recebido por `@Valid` recusa o campo em branco ou ausente com 422 `validation_failed` e motivo `required`, lista os campos inválidos pelo nome do JSON e na ordem do esquema, com os parâmetros antes do corpo e o corte em 20, traz o `request_id` e não devolve valor enviado, nem a chave de mapa (o campo sai `attrs[]`), também pela validação de método; com `Idempotency-Key`, o corpo inválido recebe o mesmo 422 antes da idempotência. Falha quando o provedor de Bean Validation sai do classpath. |
| `FieldPathsTest` | O nome do campo da Bean Validation pelo Jackson (`@JsonProperty` ou regra de nomes), sem a chave de mapa, com o índice de lista e com o teto de 64 caracteres. |
| `FieldReasonsTest` | O motivo de cada restrição no 422, por lista fixa, e a restrição de um controller de produção que não está na tabela, com iscas; um item por campo com mais de uma violação. |
| `ValidationGuideTest` | O `docs/dev/api.md` descreve os motivos, o nome pelo `@JsonProperty` e a ordem do esquema. |

Como atualizar o contrato, a lista de exceções do teste de conformidade, as iscas, o corpo estrito e a validação de corpo estão em `docs/dev/api.md`.

## Idempotência

O módulo `idempotency` faz o `POST` anotado com `@Idempotent` produzir no máximo um efeito por `Idempotency-Key`, com o registro e o efeito na mesma transação e o escopo de tenant do ator. A chave é opcional: sem ela, o pedido roda sem registro e sem trava. A trava é `pg_try_advisory_xact_lock`, sem espera; a chave em processamento recebe 409 `idempotency_key_in_use` com `Retry-After: 1`, a chave com outro pedido recebe 422 `idempotency_key_reused`, e a repetição devolve o recurso lido de novo, sem segredo de exibição única. O registro vale 24 horas pelo `Clock`. Todo `POST` sob `/v1/**` declara se aceita a chave: `@Idempotent`, ou `@IdempotencyExempt` com o motivo quando o `POST` não tem efeito colateral; o `IdempotentPostRuleTest` recusa o build sem uma das duas. O guia está em `docs/dev/idempotencia.md`.

| Teste | O que confere |
|---|---|
| `IdempotencyKeyParsingTest` | Formato do cabeçalho: de 1 a 255 caracteres imprimíveis do ASCII, sem espaço na borda, um valor só, e o valor fora da mensagem e do `toString()`. |
| `RequestFingerprintTest` | Hash do pedido em forma canônica e chave da trava. |
| `IdempotentPostRuleTest` | Todo `POST` sob `/v1/**` declara `@Idempotent` ou `@IdempotencyExempt` com motivo e entrada na lista fixa do teste, com iscas. |
| `IdempotentPostRoutesTest` | No papel `api`, as rotas registradas pela aplicação que aceitam `POST` sob `/v1/**` declaram a idempotência, e a rota de controle do papel está na lista; as iscas registradas como controllers dão as mesmas violações da regra. Toda rota registrada começa por um segmento de texto fixo. |
| `IdempotencyConcurrencyIT` | Quatro `POST` simultâneos e 20 rodadas de 16 criam um recurso por chave; a mesma chave em outra conta, organização, ambiente, rota ou método não espera nem colide; a colisão da trava só dá 409; sem a trava, o índice único responde 409 ou 422 e não deixa um segundo recurso. |
| `IdempotencyAttackIT` | Corpo, caminho e consulta diferentes; segredo de exibição única e dado pessoal fora do registro; recurso apagado ou invisível; falha depois da gravação e no commit; validade de 24 horas; cabeçalho malformado antes do banco; `GET`, `PUT` e `DELETE` sem registro; dono só do ator; escopo de API antes da repetição; `POST` sem chave sem registro e sem trava; nenhuma trava na conexão do pool de uma conexão; chave e corpo fora do log; ataques por SQL direto. |

## Paginação

O pacote `api.paging` pagina as listagens da `/v1` por cursor estável sobre `(created_at, id)`, com `limit` de 1 a 100 (padrão 20) e a página seguinte pela comparação de linha no banco, sem `OFFSET`. O cursor é opaco, assinado por HMAC-SHA256 com a chave de `okei.api.paging.cursor-key` (obrigatória fora do modo local, com pelo menos 32 bytes; só o papel `api` a lê) e ligado ao ambiente, ao dono, à listagem, aos filtros, à direção e às variáveis de caminho; todo cursor inválido recebe o mesmo 400 `invalid_cursor`, e duas listagens com o mesmo recurso não sobem. Cada listagem declara com `@Listing` os parâmetros que aceita: nome desconhecido recebe 400 `unknown_parameter`, parâmetro de valor único repetido recebe 400 com o motivo `duplicate_parameter`, e o filtro de texto é igualdade exata com o valor ligado. O guia está em `docs/dev/paginacao.md`.

| Teste | O que confere |
|---|---|
| `PagingAndFiltersTest` | `limit` em todas as formas e fronteiras; travessia sem repetir nem pular item, com instantes iguais, páginas de vários tamanhos e inserções entre as páginas; última página sem cursor; o limite conhecido da estabilidade. |
| `CursorCodecTest` | Cursor adulterado bit a bit, truncado, acrescido, fora do base64url, com preenchimento, vazio, de versão desconhecida, longo, de outra chave e de outra ligação; comparação em tempo constante; pelo servidor, a mesma resposta byte a byte para todo cursor inválido, inclusive de outro dono, ambiente, listagem, filtro e direção, sem eco no log. |
| `StrictQueryParametersTest` | Pelo servidor, nome desconhecido, com outra caixa, sufixo, vazio, sem valor, codificado uma e duas vezes, fora do alfabeto ou longo, os 10 primeiros, repetido, a ordem das recusas e nenhum valor na resposta nem no log. |
| `PagingNoOffsetTest` | Sem `OFFSET` nem `skip` na paginação e nos repositórios que a usam, no fonte, nas classes e nas chamadas, com isca. |
| `ListingResourcesTest` | Duas listagens com o mesmo recurso recusam a subida; recursos distintos passam. |
| `CursorKeyConfigTest` | A subida sem a chave do cursor, em branco ou com 31 bytes é recusada no perfil `api` fora do modo local, sem o valor na mensagem; com 32 bytes sobe; o modo local gera a chave; duas chaves iguais são recusadas. |
| `HmacKeysTest` | `HmacKeys.PROPERTIES` igual à lista literal do teste (cursor e balde); propriedade fora da lista recusada; sem a chave fora do modo local, recusa em qualquer perfil. |
| `PagingKeysetIT` | No PostgreSQL 18, como `app_api`: microssegundo, ordem do banco para `uuid` nas fronteiras de sinal, filtro exato com curingas e injeção, tabela de tenant e o plano de uma página funda. |
| `PagingTenantIT` | Pelas credenciais reais, a conta e a organização percorrem só o que a RLS mostra; cursor de outro dono ou ambiente recebe o 400 do cursor adulterado; cursor válido na posição de outra conta não mostra linha dela. |

## Limite de requisições

O pacote `api.ratelimit` limita a `/v1` por credencial com o Bucket4j 8.23.0 e o estado na tabela `rate_limit_bucket` (V21), sem tenant, que só o `app_api` lê e grava. Cada credencial tem um balde de 100 fichas reabastecido a 600 por minuto, separado por ambiente e sem depender do endereço; o limite de uma conta nunca fica abaixo de 60 por minuto. O limitador é consultado logo depois de o segredo conferir e antes das checagens de estado e de conta-alvo: toda requisição com credencial resolvida consome uma ficha, inclusive o 403 de conta desativada e o 404 e o 422 de `account_id`, e leva `X-RateLimit-Limit`, `X-RateLimit-Remaining` e `X-RateLimit-Reset`; sem ficha, 429 `rate_limited` com `Retry-After`, sem consultar a conta-alvo. Cada instância tem no máximo um comando ao banco em voo por chave, e as requisições da mesma chave esperam juntas, até a rajada, e são decididas num comando só; a 101ª do grupo recebe 429 na hora. O limitador tem pool Hikari e executor próprios, com `lock_timeout` de 100 ms e `statement_timeout` de 150 ms na sessão. Na disputa da linha, com o armazenamento fora do ar ou lento e sem vaga no executor, decide o balde local da instância, com o último saldo visto; cada classe de balde tem o seu mapa local, e a credencial só segue sem limite com o mapa dela no teto. A chave do balde é HMAC-SHA256 com a chave de `okei.api.rate-limit.bucket-key`, diferente da do cursor. As rotas públicas dinâmicas são limitadas por endereço, com um balde por classe (`@PublicRouteLimit`): 30 por minuto na troca do token e do código e em assinar, 20 no validador por código e 5 no envio de arquivo. Toda falha de autenticação conta em dois baldes de 30 por minuto, o do endereço e o do `key_id` apresentado; com um deles esgotado, sai 429 no lugar do 401, e a credencial correta nunca é recusada por eles. O endereço é o da conexão, ou o do `X-Forwarded-For` vindo de um proxy de `okei.ratelimit.trusted-proxies`. Cada instância cria até 1.000 linhas novas por minuto em cada classe por endereço, com contas separadas para o IPv4 e o IPv6; acima disso, o IPv4 novo tem o destino da classe, e o IPv6 novo, um balde local com a cota da classe. Toda requisição IPv6 gasta também uma ficha do balde do bloco `/48` dela, em memória e com 64 vezes a cota da classe, com linha ou sem linha e também no modo degradado; muitas redes de um bloco não somam as cotas delas nem gastam o balde de outro bloco. O guia está em `docs/dev/rate-limit.md`.

| Propriedade | Padrão | Uso |
|---|---|---|
| `okei.api.rate-limit.bucket-key` | | Chave do HMAC do balde, texto com pelo menos 32 bytes em UTF-8; obrigatória no papel `api` fora do modo local, gerada a cada subida no modo local |
| `okei.api.rate-limit.store-timeout` | `200ms` | Prazo de cada requisição no limitador, contado da chegada; vencido, decide o balde local |
| `okei.api.rate-limit.pool-size` | `4` | Conexões do pool do limitador e vagas do executor dele, por instância |
| `okei.api.rate-limit.pool-minimum-idle` | `2` | Conexões que o pool do limitador mantém sem uso, por instância |
| `okei.api.rate-limit.lock-timeout` | `100ms` | `lock_timeout` da sessão das conexões do limitador |
| `okei.api.rate-limit.statement-timeout` | `150ms` | `statement_timeout` da sessão das conexões do limitador |
| `okei.ratelimit.trusted-proxies` | vazia | Faixas, em CIDR, dos proxies cujo `X-Forwarded-For` vale para o endereço do cliente |
| `okei.ratelimit.ipv6-prefix` | `64` | Bits do IPv6 que identificam o balde |
| `okei.ratelimit.prefix-bucket-factor` | `64` | Quantas vezes a cota da classe vale o balde de um bloco `/48` do IPv6, de 1 a 1000 |
| `okei.ratelimit.public-routes.<classe>.per-minute` | 30, 30, 20 e 5 | Requisições por minuto de um endereço nas classes `token-and-otp`, `sign`, `validate-by-code` e `validate-by-file` |
| `okei.ratelimit.public-routes.<classe>.local-max-keys` | `100000` | Teto de chaves do mapa de baldes locais da classe, por instância |
| `okei.ratelimit.public-routes.<classe>.max-new-buckets-per-minute.ipv4` e `.ipv6` | `1000` cada | Linhas novas da classe que a instância cria por minuto; acima disso, o endereço novo não cria linha; o IPv4 e o IPv6 têm contas separadas |
| `okei.ratelimit.public-routes.<classe>.prefix-bucket-max-keys` | `10000` | Teto de blocos `/48` do mapa da classe, por instância |
| `okei.ratelimit.auth-failures.per-ip.per-minute` | `30` | Falhas de autenticação por minuto de um endereço |
| `okei.ratelimit.auth-failures.per-ip.local-max-keys` | `100000` | Teto de chaves do mapa de baldes locais da classe, por instância |
| `okei.ratelimit.auth-failures.per-ip.max-new-buckets-per-minute.ipv4` e `.ipv6` | `1000` cada | Linhas novas da classe que a instância cria por minuto; acima disso, o IPv4 novo gasta de um balde de transbordo, e o IPv6 novo, de um balde local da rede e do balde do bloco `/48` dele; o IPv4 e o IPv6 têm contas separadas |
| `okei.ratelimit.auth-failures.per-ip.prefix-bucket-max-keys` | `10000` | Teto de blocos `/48` do mapa da classe, por instância |
| `okei.ratelimit.auth-failures.per-key-id.per-minute` | `30` | Falhas de autenticação por minuto de um `key_id` apresentado |
| `okei.ratelimit.auth-failures.per-key-id.local-max-keys` | `100000` | Teto de chaves do mapa de baldes locais da classe, por instância |
| `okei.ratelimit.auth-failures.per-key-id.max-buckets` | `100000` | Teto de baldes da classe na tabela; acima dele, um balde de transbordo |
| `okei.ratelimit.auth-failures.per-key-id.max-new-buckets-per-minute` | `1000` | Linhas novas da classe que a instância cria por minuto; acima disso, o mesmo balde de transbordo |
| `okei.api.rate-limit.local-max-keys` | `100000` | Teto de chaves do mapa de baldes locais das credenciais, por instância |

| Teste | O que confere |
|---|---|
| `RateLimitPolicyTest` | Padrão, piso de 60 e limites da rajada; fonte-isca com valor inválido vira o padrão e conta. |
| `ClientIpResolverTest` | Endereço do cliente pela conexão ou pelo `X-Forwarded-For` de um proxy confiável, lido da direita; porta, colchetes, entrada ilegível, IPv4 mapeado e prefixo de IPv6. |
| `AddressRateLimitPropertiesTest` | Valores padrão e propriedades de `okei.ratelimit`. |
| `PublicRouteLimitFilterTest` | Valor por minuto de cada classe de rota pública, `Retry-After`, e o que não consome: estático, isenta, sem rota. |
| `PublicRouteRateLimitRuleTest` | Rota da página de assinatura ou do validador sem a classe de limite recusa o build. |
| `RateLimitForwardedForIT` | `X-Forwarded-For` forjado, proxy confiável e rede de IPv6 de 64 bits, pelo servidor real. |
| `RemoteAddressConfigTest` | O servidor não troca o endereço da conexão pelo de um cabeçalho. |
| `RateLimitDecisionTest` | Grupo decidido num comando, balde local, grupo cheio, cabeçalhos e `Retry-After` com mínimo 1 e teto na janela completa; chave do balde por ambiente. |
| `KeyCoalescerTest` | Um comando em voo por chave, grupo decidido de uma vez, a 101ª do grupo sem SQL, executor sem passar das vagas, vaga devolvida entre grupos. |
| `LimiterDataSourceTest` | O pool do limitador parado abre só o mínimo dele. |
| `RateLimitPoolConfigTest` | O pool do limitador que a aplicação monta segue o tamanho e o mínimo das propriedades. |
| `LocalBucketsTest` | Balde local: a chave sai quando enche, e o saldo visto no banco não devolve ficha gasta só no local. |
| `RateLimitStoreFailureTest` | Armazenamento que lança, perde a tabela, devolve 55P03, demora ou fica sem vaga: o balde local decide, sem 500; mapa da classe no teto: sem limite ou balde de transbordo, conforme a classe. |
| `BucketCeilingTest` | Teto de baldes de `key_id` na tabela, com contagem uma vez por segundo e saída das linhas vencidas. |
| `NewKeyRateCeilingTest` | Teto de linhas novas por minuto e por classe, com janela de 60 segundos. |
| `AuthFailureLimiterTest` | Baldes das falhas por endereço e por `key_id`, com a maior espera e o transbordo. |
| `ApiKeyAuthenticationFilterTest` | 429 no lugar do 401 depois da autenticação; credencial correta sem consulta aos baldes das falhas. |
| `AuthFailureThrottleIT` | Falhas de autenticação limitadas por endereço e por `key_id`, com a mesma resposta para o que existe e o que não existe. |
| `AuthFailureCeilingIT` | `key_id` inventados não passam do teto da tabela. |
| `AddressLimiterTest` | O teto de linhas novas de uma família de endereço esgotado não muda a outra. |
| `PrefixBucketTest`, `PrefixBucketRaceTest`, `PrefixBucketReservationTest`, `PrefixBucketCeilingTest`, `PrefixBucketMemoryTest`, `PrefixBucketMetricsTest` e `PrefixNetworksTest` | O balde por bloco `/48` do IPv6: a cota de 64 vezes com linha, sem linha e com o banco fora do ar, a recusa de um balde que não gasta o outro, também em corrida, blocos e classes separados, o teto do mapa, a memória dele cheio e as métricas sem endereço. |
| `PrefixBucketAttackIT`, `PrefixBucketAggregateIT`, `PrefixBucketCarrierIT` e `PrefixBucketRolesIT` | O mesmo pelo servidor real e com o banco: o ataque de um bloco não fecha quem chega de outro, cem redes com linha dividem a cota do bloco, os aparelhos de uma operadora móvel também, e só as classes por endereço usam o balde do bloco. |
| `NewKeyRateCeilingIT` | Muitas redes de IPv6 e muitos `key_id` inventados não passam do teto de linhas novas, e quem já tem linha fica no seu balde. |
| `RateLimitKeyConfigTest` | Chave do balde ausente, curta ou igual à do cursor recusa a subida sem o valor; no modo local, as duas chaves geradas são diferentes. |
| `ApiRoleRegistrationTest` | A `/v1` e o que só serve a ela, inclusive o teto de corpo, existem só no papel `api`; nos outros, 404 no modelo de erro. |
| `RateLimitIT` | Rajada, reabastecimento, consumo em todo desfecho com credencial resolvida (403, 404 e 422 de conta-alvo), isolamento entre credenciais e ambientes e troca de endereço, pela cadeia real. |
| `RateLimitStoreIT` | Conteúdo da tabela, acesso dos papéis, linha travada e tabela ausente pelo balde local, 50 requisições com uma conexão no pool do negócio. |
| `RateLimitConcurrencyIT` | Com o banco são, 200 simultâneas da mesma credencial dão exatamente 100 aprovadas, numa instância ou em duas; com ele atrasado, no máximo (K + 1) × 100 com K instâncias; linha travada, vítima, armazenamento fora e grupo cheio. |
| `RateLimitIdempotencyIT` | O `POST` limitado não grava idempotência nem abre transação de negócio. |
| `RateLimitLogScanIT` | Credencial, segredo, `key_id`, endereço e chave do balde fora do log e das respostas, inclusive com o armazenamento fora do ar. |

## Kernel compartilhado

O módulo `shared` reúne o que os outros módulos usam para identificador, tempo e erro.

| Item | Classe | O que faz |
|---|---|---|
| Identificador | `UuidV7Generator` | Gera UUID versão 7 (RFC 9562) a partir do `Clock`: 48 bits de milissegundos, um contador de 42 bits e 32 bits aleatórios. Os ids de uma instância saem em ordem estrita, inclusive com vários threads, no mesmo milissegundo ou com o relógio voltando. |
| Relógio | `SharedConfiguration` | Declara o único `Clock` do servidor, `Clock.systemUTC()`. O resto do código recebe o `Clock` por injeção, e os testes trocam por um relógio simulado. |
| Datas | `UtcDateTimeModule` | `Instant`, `OffsetDateTime`, `ZonedDateTime` e `Date` saem em UTC no formato RFC 3339 com `Z`, por exemplo `2026-12-11T13:15:30Z`, qualquer que seja a zona do valor, do `Clock` ou da JVM. Os quatro usados como chave de mapa saem do mesmo jeito. `OffsetTime`, como valor ou chave, sai convertido para UTC com `Z`, por exemplo `13:15:30Z`. A fração de segundo aparece só quando não é zero, com 3, 6 ou 9 dígitos. `LocalDateTime` não tem offset, e a serialização dele falha, como valor e como chave de mapa. |
| Erros | `ErrorResponse`, `DomainException` | Modelo de erro da API, descrito abaixo. |
| Carimbo do tempo | `TimestampPort` | Pede o carimbo RFC 3161 de um resumo à TSA do ambiente e confere a resposta antes de entregá-la. Existe só nos perfis `worker` e `seal`. Descrita em "Carimbo do tempo" e em `docs/dev/tsa.md`. |
| Saída HTTP | `OutboundHttp`, `OutboundUrl`, `AddressPolicy` | Cliente HTTP único para URL de integrador e para a TSA, no pacote `shared.outbound`: leitura estrita da URL, recusa de endereço interno ou reservado a cada conexão, prazo total, tetos da resposta e nenhum redirecionamento seguido. O cliente existe só nos perfis `worker` e `seal`. Descrita em `docs/dev/outbound-http.md`. |
| PDF de terceiro | `PdfGate`, `PdfUse`, `CheckedPdf` | Porta única do PDF enviado por alguém de fora, no pacote `shared.pdf.gate`: uma abertura estrita, limites de memória e de estrutura que valem também na leitura tardia, vagas por processo, recusa por motivo fixo e limpeza da memória dos nomes. Fora do modo local, os papéis `api`, `seal` e `validator` só sobem com as propriedades `okei.pdf.*`. Guia em `docs/dev/pdf-de-terceiro.md` |
| WORM | `WormPort` | Grava um objeto só se a chave não existir, lê uma versão, lista por prefixo e lista as versões de uma chave. Consulta, só para ler, a retenção de uma versão e o bloqueio do bucket de cada ambiente. Não tem método de apagar, de mudar retenção nem de configurar. Fora do modo local, o `worker` não sobe sem ela nem com o bucket de um ambiente fora do modo compliance (`docs/dev/anchor.md`). O adaptador local, em `shared.adapters.worm`, grava num diretório e só existe no modo local; o do provedor, no mesmo pacote, fala a API S3 com Object Lock, com um bucket por ambiente, e só existe fora dele. Descrita em `docs/dev/keystore.md` e `docs/dev/anchor.md`. |
| JSON canônico | `Jcs` | Canonicalização JSON da RFC 8785 (JCS): propriedades ordenadas por unidades UTF-16, escapes da seção 3.2.2.2, números no formato do `Number::toString` do ECMAScript (com a correção do caso de um dígito, como `5e-324`). Recusa surrogate isolado, `NaN`, infinito, inteiro fora de ±(2^53 - 1) e, na leitura de texto (`Jcs.parse`), propriedade repetida. Na leitura, número sem fração nem expoente dentro de ±(2^53 - 1) vira `Long`; o resto vira `Double`. Implementação própria sobre o JDK; a biblioteca do Apêndice G da RFC entra só nos testes, como oráculo dos números. |
| Request id | `RequestIdFilter`, `RequestIdValve`, `RequestId` | Primeiro filtro de toda requisição. Usa o `X-Request-Id` recebido quando ele é um UUID no formato textual (`8-4-4-4-12` em hexadecimal, qualquer versão); senão, gera um UUIDv7. O formato fechado impede que um token, segredo ou código usado como id de correlação vá para o log. Devolve o id no cabeçalho `X-Request-Id` de toda resposta, inclusive de erro, e o põe no MDC com a chave `request_id` enquanto a requisição roda. No Tomcat, a `RequestIdValve`, no motor, escolhe o id antes da cadeia de filtros e o mantém no MDC até o Tomcat terminar a requisição; assim a linha que o Tomcat escreve sobre a exceção que sai de um filtro leva o mesmo id do cabeçalho. A exceção que sai de outra válvula do motor posta depois dela é registrada pela `RequestIdValve` no log do motor, com o `request_id` e sem a mensagem da exceção, e a resposta é 500 `internal_error` no modelo de erro, com o `X-Request-Id`. Um `Error` (como `AssertionError` ou `StackOverflowError`) que sai dessa válvula é registrado do mesmo jeito e relançado para o Tomcat, que envia o 500 com o `X-Request-Id` quando a resposta ainda não tinha sido confirmada; com a resposta já confirmada, só a linha de log leva o `request_id`. O Tomcat escreve depois a própria linha desse `Error`, pelo `Http11Processor`, também sem a mensagem e sem `request_id`, porque a válvula já limpou o MDC. Válvula nova no motor entra na lista fixa do `EngineValvesTest`. No fim, a válvula limpa o MDC da thread, e nenhuma chave passa para a requisição seguinte. |

Toda resposta de erro tem este corpo:

```json
{
  "error": {
    "code": "validation_failed",
    "message": "Um ou mais campos são inválidos.",
    "fields": [{ "field": "signers[1]", "reason": "email_or_phone_required" }]
  },
  "request_id": "0193b6a0-7c4e-7d2a-9f10-2b3c4d5e6f70"
}
```

O `code` e o `reason` são estáveis e escritos em snake_case; o `message` é texto para pessoas e pode mudar. O `request_id` é o mesmo do cabeçalho. O `ApiExceptionHandler`, em `api.error`, monta a resposta:

- Corpo ou parâmetro inválido sai com 422 e `validation_failed`, com um item em `fields` por campo, no máximo 20, na ordem do esquema da operação, com os parâmetros antes do corpo; acima disso a lista é cortada e sai `fields_truncated: true` (propriedade `okei.api.max-error-fields`). O `reason` das regras de campo sai de uma tabela fechada (`required`, `too_short`, `too_long`, `out_of_range`, `invalid_format`, mais os próprios de cada operação), descrita em `docs/dev/api.md`. O `field` é o caminho no JSON, com o nome que o Jackson dá a cada campo e o índice de lista; a chave de mapa, que vem do cliente, não volta (`attrs[]`), e o nome passa pelo teto de 64 caracteres. Parâmetro ausente tem `reason` igual a `required`, e parâmetro com tipo errado, `invalid_format`.
- O corpo JSON é lido com regras estritas: campo desconhecido (inclusive o que o servidor define, como `id` e `status`, e o nome com outra caixa), nome repetido no mesmo objeto e valor de tipo errado (inclusive número com fração em campo inteiro, sem truncar, e número fora da faixa do tipo) saem com 422 e `validation_failed`, um item por campo, até 20, na ordem do corpo, com `reason` `unknown_field`, `duplicate_field` ou `invalid_format`; a leitura para no 21º campo recusado. O nome do campo sai só com até 64 caracteres de `A-Za-z0-9_.[]-`; outro nome sai como `invalid_field_name`. O valor nunca volta. Corpo vazio sai 400, e JSON malformado também sai 400, a não ser que a leitura chegue antes ao 21º campo recusado, que sai 422. Corpo com mais de 64 níveis de objeto e lista aninhados sai 400 pelo teto de aninhamento do parser, abaixo do padrão de 500 níveis do Jackson 3, porque a leitura estrita desce uma chamada recursiva por nível e, com 500, a pilha de 1 MiB de uma thread no Linux x86_64 acabava antes do teto.
- Corpo acima de 256 KiB em qualquer rota da `/v1` sai com 413 e `payload_too_large`, sem `fields` (lista vazia), antes da autenticação: o `RequestBodyLimitFilter`, logo depois do filtro de request id, recusa o `Content-Length` acima do teto sem ler o corpo e lê o corpo em pedaços contando, até o primeiro pedaço além do teto. O parser JSON tem o mesmo teto (`maxDocumentLength`), com o mesmo 413. Os dois vêm de `okei.api.max-request-body`. Só o conversor das requisições HTTP é estrito; os outros leitores de JSON da aplicação não mudam.
- `DomainException` sai com o status, o código e os campos da exceção. Quando ela traz um tempo de espera, a resposta tem `Retry-After` em segundos, arredondado para cima.
- Valor que o firewall do Spring Security só recusa quando é lido, depois da cadeia de filtros, como um cabeçalho com controle C1 (o emoji e o euro em UTF-8 lidos como ISO-8859-1), sai com 400 e `bad_request`, a mesma resposta da recusa na entrada, sem registro no log. O cabeçalho `Idempotency-Key` é a exceção: sai com o 422 descrito em `docs/dev/idempotencia.md`.
- Parâmetro que o Tomcat não consegue ler, como percent-encoding inválido na query string, sai com o status 4xx que o Tomcat indica, em geral 400 e `bad_request`, sem registro no log.
- As demais exceções do Spring MVC saem com o status delas e o código da tabela fechada do `ErrorResponses` (`not_found`, `method_not_allowed` e os outros do catálogo do contrato); outro 4xx sai `bad_request`, e outro 5xx, `internal_error`.
- `AuthenticationException` sai com 401, `unauthorized` e `WWW-Authenticate: Bearer`; `AccessDeniedException`, inclusive a da segurança de método, com 403 e `forbidden`. Os dois sem registro no log, montados pelo `AccessErrorResponses`, o mesmo do ponto de entrada e do tratador de acesso negado do Spring Security.
- Exceção inesperada sai com 500 e `internal_error`, sem detalhe da exceção no corpo; o detalhe vai para o log.

O `ContainerErrorController` responde no caminho `/error` do container, no lugar do controller padrão do Spring Boot, e usa o mesmo modelo para o erro que não passa pelo Spring MVC, como o `sendError` e a exceção lançada num filtro. Nesse caminho, o 503 tem o código `service_unavailable` e os outros 5xx, `internal_error`. Chamado direto pelo cliente, sem o status do container, ou com `sendError` abaixo de 400, ele responde 404 `not_found`. A recusa que o Tomcat faz antes da cadeia de filtros (cabeçalho ou linha inválidos ou grandes demais, caminho inválido) sai pela `JsonErrorReportValve`, que troca a válvula de erro do host: JSON no modelo, com um `X-Request-Id` gerado, sem HTML nem nome do servidor.

## Log de aplicação

O `okei-platform` escreve o log na saída padrão em JSON, um objeto por linha. O `logback-spring.xml` usa o encoder de log estruturado do Spring Boot com o `AllowlistJsonFormatter`, do pacote `ops.logging`. O banner do Spring Boot e o log de acesso do Tomcat ficam desligados.

Só saem os campos da allowlist. A lista padrão fica em `LogFields`:

| Campo | Conteúdo |
|---|---|
| `timestamp` | Instante do evento em UTC, ISO-8601 com `Z`, em milissegundos. |
| `level` | Nível do evento. |
| `logger` | Nome do logger. |
| `thread` | Nome da thread. |
| `message` | Mensagem formatada, mascarada e sem a mensagem da exceção do evento. |
| `request_id` | Request id do MDC, gravado pela `RequestIdValve` e pelo `RequestIdFilter`. |
| `error_type` | Classe da exceção. |
| `error_stack` | Pilha da exceção, das causas e das suprimidas, sem as mensagens delas. |

A propriedade `okei.logging.allowed-fields` troca a lista inteira, por exemplo `okei.logging.allowed-fields=timestamp,level,logger,message,request_id,error_type,error_stack`. Um nome fora dos campos acima sai com o valor do par chave e valor do evento (`LOG.atInfo().addKeyValue(...)`) ou, sem ele, da chave do MDC. Chave do MDC e par chave e valor fora da lista não saem. Acrescentar um campo é mudança de configuração revisada. A propriedade presente e sem nenhum campo (por exemplo, variável de ambiente vazia) impede a aplicação de subir, porque toda linha sairia como `{}`.

O `PiiMasker` passa por todo valor de texto que sai, menos `timestamp`, `level` e `error_type`:

- E-mail vira `a***@***.com`, também com acento ou letra de outro alfabeto no usuário ou no domínio (`usuário.1@example.com` vira `u***@***.com`), com caractere invisível (`\p{Cf}`, como U+200B e U+00AD) ou hífen do Unicode no usuário ou no domínio, com o arroba pequeno U+FE6B e com o ponto de largura total (U+FF0E) ou ideográfico (U+3002 e U+FF61) antes do domínio de topo.
- Telefone, CPF ou qualquer número com 8 dígitos ou mais fica só com os dois últimos dígitos (`+***********21`, `***.***.***-09`). Entre os grupos podem vir espaço, qualquer outro separador de espaço do Unicode (`\p{Zs}`, como o espaço não separável U+00A0 e o espaço fino não separável U+202F), tabulação, ponto, hífen, qualquer hífen do Unicode (`\p{Pd}`, como U+2010 a U+2015 e os hífens de outros alfabetos) e o sinal de menos U+2212, sublinhado (`**_*****_**34`), parênteses, quebra de linha (LF, CR, U+000B, U+000C, U+0085, U+2028 e U+2029), a pontuação de largura total (ponto U+FF0E, parênteses U+FF08 e U+FF09, sublinhado U+FF3F), os separadores árabes U+066B e U+066C e os pontos médios U+00B7, U+2024, U+2027, U+30FB e U+FF65. Entre dois caracteres quaisquer do número pode vir um caractere invisível: de formatação (`\p{Cf}`, como o hífen condicional U+00AD, o espaço de largura zero U+200B e também U+200C, U+200D, U+2060 e U+FEFF) ou marca combinante (`\p{Mn}` e `\p{Me}`). Os dígitos podem ser de qualquer sistema numérico (`\p{Nd}`), como os árabes-índicos (U+0660 a U+0669), os árabes-índicos estendidos (U+06F0 a U+06F9) e os do devanágari. Os separadores e os invisíveis ficam no lugar, cada dígito escondido vira `*`, e o texto fora do número fica como está. A barra conta como separador só entre DDD de 2 dígitos e número de 8 ou 9 dígitos, com hífen opcional: `71/99999-1234` vira `**/*****-**34`, e datas como `12/12/2026` ficam intactas. A máscara pega o número também quando ele vem colado a letra, sublinhado ou outro número; nesse caso a sequência inteira é mascarada.
- O caminho `/s/<valor>`, e `s/<valor>` no começo de uma palavra, vira o template `/s/{token}`.
- `%40`, `%2F`, `%2B`, `%2E` e `%25` são decodificados antes, em até três passadas, para que e-mail, caminho e telefone codificados em URL também sejam mascarados (`a@example%2Ecom` vira `a***@***.com`).

A máscara erra para o lado de esconder. Também são mascarados epoch, id numérico de 8 dígitos ou mais, IPv4, tamanho em bytes e valor decimal longo, e um caminho de arquivo com `/s/` é reescrito. Ficam intactos UUIDs (inclusive o `request_id`), datas `yyyy-MM-dd`, com ou sem a hora, e datas `dd/MM/yyyy`, escritos em dígitos ASCII. Em texto árabe ou indiano, um número de 8 dígitos ou mais, ou uma data em dígitos desses alfabetos, também é mascarado. Os dígitos de largura total (U+FF10 a U+FF19) estão no `\p{Nd}` e são mascarados como os outros, também quando o número inteiro vem em largura total, com a pontuação de largura total entre os grupos (`１２３．４５６．７８９－０９` vira `***．***．***－０９`). O arroba de largura total (U+FF20) não é reconhecido: e-mail escrito com ele sai sem máscara. A barra de largura total (U+FF0F) não conta como a barra do DDD, e o DDD antes dela fica visível. Dígitos fora do `\p{Nd}`, como os sobrescritos e os circulados, e letras parecidas com dígitos também não são reconhecidos. Uma quebra de linha junta números de linhas vizinhas, que saem mascarados juntos.

A mensagem de exceção não sai. A pilha vai sem as mensagens, e quando o texto da mensagem de log traz a mensagem da exceção do evento, de uma causa ou de uma suprimida (como faz o Tomcat com a `ServletException` que sai de um filtro), ela é trocada pelo nome da classe. A troca vale para o campo `message` e para os campos de contexto (MDC e pares chave e valor); `logger`, `thread` e `error_stack` vêm do código e ficam como estão. Mensagem de exceção com menos de 4 caracteres não é trocada, para que uma letra ou uma sigla não embaralhe a linha; o código de uso único, com 6, continua trocado. O Tomcat registra essa `ServletException` só com a causa raiz; por isso, no texto `threw exception [...] with root cause` do Tomcat, o trecho entre colchetes vira sempre `jakarta.servlet.ServletException`. A troca só pega a mensagem da exceção anexada ao evento: `LOG.warn("falhou: " + e.getMessage())`, sem passar `e`, sai com a mensagem. Também escapa da troca a exceção com `toString()` próprio concatenada ao texto: em `LOG.error("falhou: " + e, e)`, a concatenação chama o `toString()`, e quando ele é diferente de `getMessage()` o valor sai no log mesmo com a exceção anexada. A regra é anexar a exceção ao evento (`LOG.error("falhou", e)`) e não concatenar nada dela ao texto: nem `e`, nem `e.getMessage()`, nem `e.toString()`.

Na subida, o `LoggingConfiguration` instala o `UncaughtExceptionLogger` como handler padrão de exceção não tratada. A exceção que termina uma thread sem handler próprio sai como uma linha JSON, com a exceção anexada e sem a mensagem dela, e nada vai para o stderr. Se outra biblioteca já tiver instalado um handler padrão, ele fica, e a aplicação registra um aviso com a classe dele.

Com um cookie inválido, o parser do Tomcat grava o cabeçalho Cookie em INFO. O `application.yml` põe o logger `org.apache.tomcat.util.http.parser.Cookie` em WARN, e essa linha não sai.

O `LogPiiScanTest` manda token de link, segredo de credencial, código de uso único, telefone, CPF e e-mail em requisições reais, por caminho, cabeçalho, cookie inválido, corpo, parâmetro, query string codificada e `X-Request-Id`, inclusive em requisições que terminam em 4xx e 5xx, em corpo recusado pela leitura estrita, em `ServletException` lançada por filtro e em exceção concatenada ao texto da mensagem, e numa thread solta que termina com exceção, e confere que nenhum deles aparece nas linhas de log, nem literal, nem codificado em URL, nem em base64. Não escreva token, código de uso único, segredo nem corpo de requisição em mensagem de log: a máscara cobre e-mail, números longos e o caminho `/s/`, e a varredura só cobre os caminhos que o teste exercita.

## Requisitos

- JDK 25. O enforcer recusa outra versão.
- Maven 3.9.16, baixado pelo Maven Wrapper (`./mvnw`). Use sempre o wrapper.
- Docker, para os testes `*IT`, que sobem o PostgreSQL 18 (imagem `postgres:18`) pelo Testcontainers, e para o ambiente local do `compose.yaml`.
- Python 3 (`python3` no `PATH`), para o `scripts/check-it-reports.sh` e o teste dele. Só usa a biblioteca padrão.

## Como compilar

```sh
export JAVA_HOME=/caminho/do/jdk-25
./mvnw -B verify
```

Testes com sufixo `*Test` rodam no Surefire e não usam banco nem Docker. Testes com sufixo `*IT` rodam no Failsafe. O prazo de subida dos contêineres dos `*IT` é de 5 minutos, trocado pela propriedade `okei.test.container-startup-timeout` ou pela variável `OKEI_TEST_CONTAINER_STARTUP_TIMEOUT`; o prazo, o diagnóstico de falha de subida e o procedimento com o Docker disputado estão em `docs/dev/ambiente-local.md`. No `okei-platform`, o Surefire e o Failsafe carregam o Mockito como agente da JVM (`-javaagent`), porque o JDK 25 avisa quando ele se anexa sozinho.

Para rodar um teste só:

```sh
./mvnw -pl okei-platform -am -Dtest=ProfilesHealthTest
./mvnw -pl okei-platform -am -Dit.test=NomeDoTesteIT
```

Os módulos que não têm o teste pedido não falham.

O `-DskipTests` pula os `*Test` e também os `*IT`: o pom pai deriva o `skipITs` do Failsafe do `skipTests`. Para rodar só os `*IT`, use `-DskipTests -DskipITs=false`. Detalhes em `docs/dev/ambiente-local.md`, seção "Pular os testes".

Para conferir que o build recusa o JDK 21 (usa `JAVA21_HOME` ou, sem a variável, o `java_home` do macOS; com `JAVA21_HOME` apontando para um caminho sem JDK, o script falha):

```sh
./scripts/check-jdk21-rejected.sh
```

## Checagens de qualidade

```sh
./mvnw -B -Plicense-check verify
```

O `verify` roda os testes, confere a formatação (Spotless com google-java-format), gera o relatório de cobertura do JaCoCo em `<módulo>/target/site/jacoco/` e o SBOM CycloneDX em `target/bom.json` e `target/bom.xml`. O enforcer recusa a dependência declarada duas vezes no mesmo pom, recusa iText em qualquer groupId, `com.lowagie` e `dss-pades-openpdf`, recusa o `okei-devtools` fora do escopo `test` no `okei-platform` e no `okei-seal-signer`, e recusa `jackson-dataformat-*` (YAML, XML, CBOR, Smile) fora do escopo `test` no `okei-platform`, porque o Spring registraria um leitor de corpo sem as regras do corpo estrito.

O perfil `license-check` confere a licença de cada dependência pela política em `build/license-policy.xml` e roda os projetos-isca de `build/license-check-it/`, que precisam falhar nas regras de dependência e de licença. O CI usa esse mesmo comando, com o estresse do outbox num job à parte (seção "CI").

Dependência com mais de uma licença passa quando uma delas está em `allowed`, mesmo que outra esteja em `denied`. A isca `license-dual-one-denied` declara MIT ou GPL-2.0, nas duas ordens, e passa; o plugin registra que a GPL-2.0 fica aceita porque a dependência também tem a MIT. A isca `license-dual-both-denied`, com AGPL-3.0 ou GPL-3.0, falha.

Para corrigir a formatação:

```sh
./mvnw spotless:apply
```

## CI

Os workflows ficam em `.github/workflows/` e rodam em push e pull request para `main`.

| Workflow | O que faz |
|---|---|
| `ci.yml` | Build, testes, licenças, SBOM e a recusa do JDK 21, nos jobs da tabela abaixo. |
| `forbidden-terms.yml` | Roda `scripts/scan-forbidden-terms.sh` sobre a árvore, o histórico, os metadados dos commits e os nomes de branch e de tag. A lista vem do segredo `OKEI_FORBIDDEN_TERMS`, um termo por linha. A saída mostra o commit ou o arquivo e o campo, nunca o termo. O segredo é obrigatório no repositório original: no push para a `main` e no pull request de um ramo do próprio repositório, o job falha se ele estiver ausente, vazio ou só com comentários. No pull request que vem de um fork, e dentro de um fork, o GitHub não entrega o segredo; ali o job avisa, pula essa varredura e termina verde. Outro job, que não depende do segredo e tem limite de 5 minutos, roda `scripts/check-ai-attribution.sh --history`: aplica as regras de atribuição a IA do hook de commit-msg à mensagem, ao autor e ao committer de cada commit de todos os refs e à mensagem e ao tagger de cada tag anotada, e mostra só o commit ou a tag, o campo e a regra. |

Jobs do `ci.yml`:

| Job | O que faz |
|---|---|
| `contract-baseline` | Aparece como `Referência do contrato`. Escolhe, com `scripts/contract-baseline.sh`, o commit com que o `build` compara o contrato: a branch de destino no pull request e, no push, o último commit da `main` que o CI comparou e deixou verde (`docs/dev/api.md`). É o único job com token, que só lê e só vai no push. Limite de 5 minutos. |
| `build` | Depois do `contract-baseline`, roda o gitleaks sobre o histórico, com os commits de merge, depois `./mvnw -B -Plicense-check verify` no Temurin 25, sem o `OutboxConcurrencyIT` e sem as classes do `local-environment`, e com o contrato da API comparado com o do commit que o `contract-baseline` escolheu, confere com `scripts/check-it-reports.sh` que cada classe `*IT` deixou o relatório dela, que houve caso executado em cada módulo e que nenhum caso foi pulado fora da lista abaixo, e publica o SBOM e o relatório do JaCoCo como artefatos. Limite de 60 minutos. |
| `outbox-stress` | Roda só o `OutboxConcurrencyIT`, em paralelo ao `build`: 200.000 transações por rodada no push para a `main` e 5.000 no pull request (`docs/dev/outbox.md`). Confere com o mesmo script que a classe rodou. Limite de 30 minutos. |
| `local-environment` | Aparece como `Testes com o Compose`. Em paralelo ao `build`, gera as credenciais, as portas e a PKI de teste, sobe o Compose e roda, com `-Dokei.local.required=true`, os cinco testes que falam com ele: `LocalEnvironmentIT`, `TsaOutboundIT`, `NotificationIT`, `SinkEnvironmentIT` e `EnvironmentStorageIT`. Confere com o mesmo script que as cinco classes rodaram e que rodou o caso que prova que a URL pré-assinada do sandbox é recusada no bucket de produção. No fim, derruba o Compose (`docs/dev/ambiente-local.md`). Limite de 20 minutos. |
| `jdk21-rejected` | Depois do `build` e com o cache do Maven que ele salvou, instala o Temurin 21 e roda `scripts/check-jdk21-rejected.sh`. Limite de 15 minutos. |
| `result` | Aparece como `Resultado do CI`. Roda sempre, depois dos outros, e falha se algum deles não terminou em `success`. Limite de 5 minutos. |

O `build`, o `outbox-stress`, o `local-environment` e o `jdk21-rejected` usam mais tentativas quando o repositório do Maven responde 429 ou 503. As classes que rodam em outro job são excluídas só na linha de comando do `build`: o `verify` local roda todas, e o `CiTestClassesTest` falha se alguma classe de teste ficar fora de todos os jobs ou rodar em mais de um. No push, cada commit tem a execução dele, que o push seguinte não cancela.

### Casos que podem ser pulados

O Maven termina em sucesso mesmo quando um teste é pulado. No CI, um caso de integração pulado reprova o job, a não ser que esteja em `scripts/ci-allowed-skips.txt`, uma lista fechada com um caso por linha: a classe com o pacote, `#`, o caso, um espaço e o motivo. A permissão é do caso, e outro caso pulado da mesma classe reprova. O `scripts/check-it-reports.sh` também reprova a linha sem motivo, a repetida, a de classe ou caso que não existe nos fontes e a de caso que não foi pulado quando a classe rodou.

Para acrescentar um caso, escreva a linha com o motivo e mude no mesmo commit o `CiTestClassesTest`, que repete a lista. A mudança precisa de aprovação na revisão. Os cinco testes que falam com o Compose não entram nela.

A regra é do CI. No `verify` local sem `-Dokei.local.required=true`, os testes que falam com o Compose continuam sendo pulados, com aviso, quando ele está fora do ar.

### Quando a `main` está verde

A `main` recebe push direto depois do `verify` local, então o resultado do CI sai depois do push, e nenhuma verificação bloqueia antes dele. Um commit está verde quando o `ci.yml` e o `forbidden-terms.yml` do push terminaram e todos os jobs, inclusive o `Resultado do CI`, estão em `success` na última tentativa. Job com falha, cancelado, pulado ou ausente não conta como verde. Quem confere é o script, que precisa do `gh` com login e do `jq`. O `<commit>` é o SHA completo, como o de `git rev-parse main`, e o repositório consultado é sempre `Okeimind/okei-backend`, que aparece na última linha da saída:

```sh
./scripts/ci-main-green.sh <commit>
```

| Saída | Significado |
|---|---|
| 0 | Verde. |
| 1 | Vermelho. A mensagem diz o job e a conclusão. |
| 2 | Sem resultado: execução em andamento, ou execução ou job ausente. |
| 3 | Erro de consulta: sem login, commit inexistente, resposta que não dá para ler ou que é de outro commit. |

Só a saída 0 permite registrar a `main` como verde. Com a `main` vermelha, quem fez a última mudança corrige, e o merge seguinte espera a saída 0. A execução de um pull request pode dar a saída 1, nunca a 0, porque ela roda o estresse com o volume comum. Commit anterior ao job `local-environment` sai com 2.

## Hooks de pre-commit e commit-msg

O `scripts/install-hooks.sh` instala os dois hooks; num worktree, eles vão para o diretório de hooks comum do repositório.

O hook de pre-commit roda o gitleaks sobre o que está no stage e procura os termos proibidos nos arquivos do stage, nos nomes desses arquivos e no autor do commit. O hook de commit-msg procura os mesmos termos na mensagem do commit, antes de o commit existir, e mostra só o campo e o número de linhas com ocorrência, nunca o termo nem a linha. O diff do `git commit -v`, abaixo da linha de corte, fica de fora da varredura da mensagem.

Antes da lista de termos, o hook de commit-msg recusa atribuição a IA na mensagem, no autor e no committer. As regras ficam em `scripts/check-ai-attribution.sh`. As ferramentas são Claude, Anthropic, ChatGPT, GPT com versão (GPT-4, GPT-5), OpenAI, Copilot, Gemini, Cursor AI, Cursor IDE, `cursor.com`, `cursor.sh`, OpenAI Codex, Devin AI e `devin.ai`. O nome conta no começo de uma palavra, colado em camelCase antes ou depois de outra palavra ("ClaudeCode", "GitHubCopilot") e com 1 e 0 no lugar de l e o ("C1aude"). "Claudette" passa. GPT, Cursor, Codex e Devin sozinhos não contam: "partição GPT", "Paginação: usar cursor opaco" e um coautor Devin Souza passam.

| Regra | O que pega |
|---|---|
| trailer de IA | linha `Chave: valor` ou `Chave Qualquer: valor`, talvez depois de um marcador de Markdown (`-`, `*`, `>`, negrito). Recusa quando a chave cita uma ferramenta (o trailer de sessão do Claude); quando o valor é `Nome <e-mail>` e cai na regra de nome ou e-mail; quando o valor sem e-mail cita uma ferramenta (`Signed-off-by: Claude`); e, se a chave termina em by ou por ou é de coautoria, quando o valor traz IA ou AI em maiúsculas (`Co-authored-by: AI <...>`) |
| frase de autoria de IA | gerado, escrito, feito, criado, desenvolvido ou implementado (no masculino ou no feminino), generated, written, created, made, assisted, authored, implemented ou pair-programmed, seguido de por, pelo, pela, com, by, with, using, via ou usando; ou "com ajuda de", "com auxílio de" e "with help of". A ferramenta, ou IA ou AI em maiúsculas, precisa vir até duas palavras depois, sem contar artigos nem de, do, da e of ("Gerado por um modelo de IA"). Também "Claude escreveu" e "Claude gerou" |
| link de IA | endereço em claude.ai, claude.com, anthropic.com, openai.com ou chatgpt.com |
| emoji de robô | o emoji de robô dos rodapés de geração |
| nome ou e-mail de IA | autor e committer lidos com `git var`, ou coautor de trailer: e-mail com `[bot]` ou de domínio de IA (anthropic.com, openai.com, chatgpt.com, claude.ai, claude.com, cursor.com, cursor.sh, devin.ai e subdomínios); nome com `[bot]` ou com o emoji de robô; nome IA ou AI; ou nome que é só o da ferramenta, com palavras de produto e versão ("Claude Opus 4.5", "GitHub Copilot") |

Antes das regras, a mensagem passa por uma normalização: CR vira quebra de linha, aplica-se o NFKC, caem os caracteres de largura zero e os de controle, e os homóglifos cirílicos e gregos comuns viram a letra latina. Assim "Có-authored-by" e um "Claude" com letra cirílica, grega ou de largura total também são recusados. Para comparar nomes, os acentos caem e tudo vai para minúsculas. Para IA e AI vale o texto original, em maiúsculas e com acento, então "feito por aí" passa. Também passam "feito com o worker que ia falhar" (a ferramenta fica longe da preposição), "IAM", "mídia", `ia.silva@example.com`, e os coautores Jean-Claude Silva e Ana Gemini, que têm e-mail fora dos domínios de IA e nome que não é só o da ferramenta.

Há limites de tamanho: uma mensagem com mais de 64 KiB é recusada pelo hook, com o motivo na saída, e um nome ou e-mail de autor ou committer com mais de 256 caracteres também. No CI, um commit acima desses limites é acusado como achado, sem análise do conteúdo. Nenhuma mensagem real chega perto deles. No hook, o limite vale para o texto antes da linha de corte do `git commit -v`; depois dela, só os primeiros 64 KiB são lidos, porque com `-m`, `-F` ou `--cleanup=whitespace` o git grava esse trecho, e o que passar disso deixa a mensagem gravada acima do limite, que o CI acusa. Dentro dos limites, nenhuma expressão tem quantificador aninhado e as posições são contadas em texto ASCII: o tempo de CPU da checagem cresce em linha com o tamanho até o limite de 64 KiB, inclusive na forma do hook, com 64 KiB antes da linha de corte e 64 KiB depois. O teste compara, em cada forma de entrada, a CPU gasta com 8 KiB e com 64 KiB, e a carga da máquina não muda o resultado. Um nome ou e-mail de autor tem o tamanho conferido antes de qualquer outra operação, então um autor muito longo, até de espaços, é recusado sem análise, no hook e no CI. A regra de trailer lê a linha inteira, então enchimento antes do nome não esconde o coautor. A saída diz qual regra pegou e em quantas linhas, sem repetir a linha.

Falsos positivos aceitos: como a chave do trailer pode ser qualquer uma, um assunto como `docs: ...` que cite uma ferramenta é recusado, e um trailer sem e-mail que cite Jean-Claude também; IA em maiúsculas logo depois de "gerado por" e afins é recusada mesmo como sigla do domínio ("documento gerado pela IA do envelope"); com `git commit -v`, um diff que cite uma ferramenta nos primeiros 64 KiB barra o commit; um autor `[bot]`, como o do Dependabot, é recusado.

O hook e o job do CI são uma rede de segurança contra o rastro que as ferramentas de IA deixam por padrão ou por descuido, não uma garantia contra quem quer esconder a autoria. Passam de propósito, porque exigem ofuscação deliberada ou fogem da lista combinada:

- o nome ou o trailer em base64 ou noutra codificação;
- letras separadas ("C l a u d e", "C.l.a.u.d.e", "C-l-a-u-d-e") e trocas além de 1 e 0 ("Cl4ude");
- chave de trailer com sublinhado, ponto, U+2010, meia-risca ou "=" no lugar dos dois-pontos, e chave em alfabeto sem homóglifo latino (japonês, chinês, árabe);
- domínios parecidos fora da lista, como anthropicai.com;
- o emoji de robô sozinho como autor ou fora da mensagem;
- "ia" ou "ai" em minúsculas na frase, a frase quebrada em duas linhas e verbos fora da lista ("Feito em pareamento com o Claude");
- ferramentas fora da lista, como Llama, Grok, DeepSeek, Windsurf, Codeium e Amazon Q;
- uma mensagem com NUL montada por plumbing, que o git corta na leitura.

A lista de termos não fica no repositório: a variável `OKEI_FORBIDDEN_TERMS_FILE` aponta para ela, com um termo por linha. Sem a variável ou sem a lista, os dois hooks recusam o commit; sem o gitleaks no PATH, o pre-commit recusa.

```sh
export OKEI_FORBIDDEN_TERMS_FILE=/caminho/da/lista.txt
scripts/install-hooks.sh
```

O gitleaks usado é o 8.30.1, o mesmo do CI. Sem ele, os testes dos hooks que fazem commit são pulados; com `CI=true`, reprovam.

## Perfis

O `okei-platform` escolhe o papel pelo perfil do Spring:

```sh
OKEI_ENVIRONMENT=production java -jar okei-platform/target/okei-platform-0.1.0-SNAPSHOT.jar \
  --spring.profiles.active=api
```

Toda subida precisa de `okei.environment` (variável `OKEI_ENVIRONMENT`), que diz onde a aplicação roda: `local`, `test`, `integration`, `staging` ou `production`, exatamente assim. Sem ela, ou com outro nome, a aplicação não sobe em nenhum perfil. Nenhum `application*.yml` do artefato define a propriedade: o valor vem do comando de execução ou da implantação.

| Perfil | Papel |
|---|---|
| `api` | API HTTP; o único papel que registra a `/v1`. Nos outros papéis, a `/v1` responde 404 |
| `worker` | Processamento de filas, como entrega de webhooks e notificações |
| `seal` | Montagem do selo PAdES nos PDFs, sem acesso à chave de selo |
| `validator` | Validador público de documentos assinados |
| `local` | Dependências do `compose.yaml`, com a aplicação no host (ver "Ambiente local") |
| `ops` | Ferramenta de operação em linha de comando, sem servidor web, com o papel `app_ops` do banco; sobe só pela classe `io.github.okeimind.ops.cli.OpsTool` e nunca junto de `api`, `worker`, `seal` ou `validator` (`docs/dev/operador.md`) |

Cada processo roda um papel: `api`, `worker`, `seal` e `validator` ativos dois a dois são recusados na subida, em qualquer ambiente. Os quatro expõem o health em `/actuator/health`. O `ops` não tem servidor web.

## Banco de dados

As migrações do Flyway ficam em `okei-platform/src/main/resources/db/migration/`. A `V1__baseline_roles.sql` cria os papéis do banco e a função `open_tenant_context`, que abre o contexto de tenant da transação. Ela roda com o administrador do banco, dono dele, com `CREATEROLE` e `BYPASSRLS` e sem precisar de `SUPERUSER`. As pré-condições dele, no banco principal e no keystore, e o que cada falha quer dizer estão em `docs/dev/implantacao-das-migracoes.md`. O guia de papéis, contexto, política de RLS e dono das tabelas está em `docs/dev/tenant-isolation.md`.

Um banco local criado antes da correção dos blocos de papel da V1, da V6 e da V22 do banco principal e da V1 e da V3 do keystore faz o Flyway falhar com `Migration checksum mismatch`. Ele precisa ser recriado com `docker compose --env-file .okei-local/ports.env down -v`, a WORM local em `.okei-local/worm` apagada junto e `docker compose --env-file .okei-local/ports.env up -d --wait` de novo (`docs/dev/ambiente-local.md`, "Checksum mismatch: recriar o banco local"). A exceção vale só para essas cinco migrações: nenhuma migração publicada muda, e o `MigrationChecksumTest` recusa a edição no build.

Na aplicação, o contexto é aberto pelo `TenantContext` do módulo `tenancy`, sempre com escopo `org` ou `account` declarado e dentro de transação. Os repositórios que implementam `TenantScoped` passam por um interceptor que recusa a chamada sem escopo declarado e sem o contexto aberto na transação física corrente, antes de qualquer SQL. O guia descreve as regras de reabertura, de `REQUIRES_NEW` e de threads.

Os perfis de papel ainda não têm configuração de banco: o `application.yml` desliga o DataSource e o Flyway, e os perfis `api`, `seal` e `validator` sobem sem banco. O `worker` fora do modo local não sobe sem ele, porque a âncora e a destruição de chaves não nasceriam (`docs/dev/anchor.md`). Fora do modo local ele também recusa um intervalo, uma trava ou um `cron` dos controles periódicos de segurança acima do teto ou abaixo do piso; a tabela está no mesmo guia. O perfil `local` liga os dois e aplica as migrações no PostgreSQL do `compose.yaml`.

Todo processo do `okei-platform`, inclusive a ferramenta de operação, confere na subida o papel de cada conexão de banco dele: recusa subir se o papel tem filiação ou atributo a mais do que a lista de `ExpectedRoleMemberships`, ou se um papel dono de tabelas ou funções tem outro membro além do administrador que aplica as migrações. O nome desse administrador vem de `okei.database.migration-role` e de `okei.keystore.migration-role`, obrigatórias fora do modo local para quem usa o banco. A regra e o que fazer em cada recusa estão em `docs/dev/implantacao-das-migracoes.md`, "Conferência na subida dos processos".

Todo pool do PostgreSQL tem prazo para abrir a conexão, para o login e para a resposta, e todo papel de runtime tem `statement_timeout` e `idle_in_transaction_session_timeout` no servidor. A subida recusa o pool sem prazo e o `socketTimeout` que não passa do `statement_timeout`. Com o banco sem responder, o `api` devolve 503 com `Retry-After`. A tabela, as propriedades e o `COMMIT` sem resposta estão em `docs/dev/prazos-do-banco.md`.

A `V5__tenancy.sql` cria as tabelas `organization` e `account`, com RLS forçada e só leitura para os papéis de runtime, e a chave estrangeira composta de `job` para `account`.

A `V6__bootstrap_and_queue_functions.sql` cria o papel `app_queue`, o token de lease de `job`, as funções de transição da fila e recria a `claim_jobs`. A lista das funções `SECURITY DEFINER` permitidas fica em `okei-platform/src/test/resources/db/security-definer-functions.txt`.

A `V7__api_credential.sql` cria a tabela `api_credential`, com RLS forçada, só o hash do segredo e leitura por coluna para o `app_api`, sem o hash, e a função de bootstrap `resolve_credential`, que localiza a credencial pelo `key_id` sem contexto de tenant e só o `app_api` executa.

A `V10__envelopes.sql` cria as tabelas do envelope (`file`, `envelope`, `document`, `signer`, `signature_field`, `signing_link` e `signing_session`), com RLS forçada, chave composta para `account`, grants por coluna, gatilhos que impõem as máquinas de estado de envelope, documento, signatário e link e a imutabilidade do conteúdo depois da criação. As máquinas ficam em `envelopes.state`, em tipos puros, com o mesmo vocabulário no banco e na API. O guia está em `docs/dev/envelopes.md`. As colunas `*_enc` do signatário guardam o texto cifrado no formato v1 de `docs/dev/crypto.md`.

A `V11__audit_trail.sql` cria a trilha encadeada do módulo `audit`: `audit_chain` e `audit_event`, tabelas de tenant com RLS forçada e cadeias chaveadas por ambiente, tipo de escopo (`envelope`, `account` ou `organization`) e id, e `audit_checkpoint` e `audit_checkpoint_leaf`, sem dado de tenant e, até a V15, sem grant para os papéis de runtime. Gatilhos recusam alterar, apagar ou esvaziar evento, avançar a cabeça sem evento e gravar evento que não encadeia. A mesma migração aplica a regra de estatísticas do planejador (`SET STATISTICS 0`) ao `payload` da trilha, ao hash do segredo da credencial e ao token de lease da fila. O `append`, o hash, o ator e os limites estão em `docs/dev/audit.md`; a regra de estatísticas, em `docs/dev/tenant-isolation.md`.

O verificador da trilha (`audit.verify`) recalcula a cadeia de cada escopo e confere a cadeia de checkpoints de cada ambiente, a árvore de Merkle da RFC 9162, as folhas contra as cabeças recalculadas e o `genTime` de cada carimbo, no modo só com o banco. Lê pela conexão de quem chama, numa transação somente leitura e em páginas, e o relatório traz só ids opacos, `seq`, motivos e contagens, com o que o modo não cobre. Os modos, os motivos, os parâmetros `okei.audit.verify.*` e como o perito roda estão em `docs/dev/audit-verify.md`.

A `V15__anchor_checkpoint_job.sql` prepara o job de checkpoint da âncora (`audit.anchor`, só no perfil `worker`): dá ao `app_worker` `SELECT` e `INSERT` em `audit_checkpoint` e `audit_checkpoint_leaf`, com um gatilho que recusa `UPDATE`, `DELETE` e `TRUNCATE` nelas para todo papel; cria `audit_anchor_halt` (parada persistente por ambiente) e `audit_anchor_halt_ack` (reconhecimento, que só a credencial administrativa insere); e cria as funções de bootstrap `list_advanced_heads` e `event_hash_at`, que só o `app_worker` executa. O job encadeia os checkpoints de cada ambiente, pede o carimbo sobre o cabeçalho, grava o objeto na WORM antes do banco, lê o anterior da WORM e para de forma persistente diante de divergência, até o reconhecimento. O guia é `docs/dev/anchor.md`.

A `V16__list_destroyed_key_events.sql` cria a função de bootstrap `list_destroyed_key_events`, que devolve só `key_ref` e a quantidade de eventos `signer.key_destroyed` de todos os tenants, em ordem de `key_ref`, para o item 3 do verificador de destruição, e o índice parcial que a sustenta; só o `app_worker` a executa. O catálogo de eventos, o evento de destruição de chave e o item 3 estão em `docs/dev/audit.md`.

A suíte de prova da trilha ataca a cadeia, a âncora e as chaves de ponta a ponta: trilha reescrita com carimbo novo, últimos checkpoints apagados, segunda versão na WORM, checkpoint do outro ambiente, dado pessoal em claro em todos os tipos do catálogo, força bruta sobre os HMACs antes e depois da destruição da chave, e restauração dos bancos depois do expurgo. A lista dos cenários e os limites que a suíte não cobre estão em `docs/dev/audit.md`. A restauração segue o runbook `docs/runbooks/restauracao-pos-expurgo.md`, que o `RunbookRestoreIT` executa sobre bancos restaurados para um ponto no tempo.

A `V19__outbox_event.sql` cria a tabela `outbox_event`, de tenant, com RLS forçada, `envelope_id` obrigatório, o trio de tenant preso ao do envelope por chave composta, os ids do `payload` iguais às colunas e um gatilho que recusa a linha sem o evento de trilha do mesmo `seq` e tipo. O `OutboxWriter` do módulo `webhooks` grava nela, na transação do negócio e logo depois da trilha, todo evento de tipo de webhook do catálogo, com o `seq` da trilha como `sequence`, um `event_id` UUIDv7 e o payload só com ids, status, canal, destino mascarado e as referências do integrador do envelope e do signatário. Os papéis de runtime só leem e inserem. O guia é `docs/dev/outbox.md`.

A `V22__operator_and_ops_role.sql` cria a tabela `operator`, dos operadores da plataforma, sem tenant e sem RLS, com o nome de exibição sem estatística do planejador, e o papel `app_ops` da ferramenta de operação, sem `BYPASSRLS` e com grant por coluna em `organization`, `api_credential`, `operator` e na trilha. Os papéis de runtime leem só `id` e `status` de `operator`. O cadastro, a identidade e a ferramenta estão em `docs/dev/operador.md`; a matriz do `app_ops`, em `docs/dev/tenant-isolation.md`.

A `V23__control_run.sql` cria a tabela `control_run`, sem tenant, com a última conclusão da conferência diária da âncora, por ambiente, e do verificador de destruição de chave. O instante é da hora do banco, posto por um gatilho que recusa o de quem grava; só o `app_worker` a lê e grava. Na subida, o `worker` tira dela a idade dos dois controles e agenda a primeira rodada pelo tempo que falta. O guia está em `docs/dev/anchor.md`.

A `V24__notification.sql` cria a tabela `notification`, de tenant, com RLS forçada, uma linha por envio de e-mail ou SMS com resultado do provedor, presa ao signatário por chave composta. O destino fica só mascarado, sem estatística do planejador, como o identificador da mensagem no provedor. O `app_worker` só insere; o `app_api` só lê, sem as colunas do provedor. O guia está em `docs/dev/notificacoes.md`.

O `worker` confere na subida e uma vez por dia se os 27 gatilhos de `public`, as funções deles e as que elas chamam ainda são os das migrações, contra uma lista fixa, só pelo catálogo. Confere também que nenhuma tabela de `public` tem regra e que nenhum papel da aplicação, nem quem migra, pode pôr a sessão em `replica`. Fora do modo local, ele não sobe sem essa conferência. O desvio sai no log e na métrica com a tabela e o item. A migração que cria ou muda um gatilho muda a lista no mesmo commit. O que é conferido, como mudar a lista e o que escapa estão em `docs/dev/gatilhos-do-banco.md`.

A `V13__idempotency.sql` cria a tabela `idempotency_record`, com RLS forçada, as colunas de tenant do escopo da requisição, só os hashes da chave e do pedido, sem estatística do planejador, e o índice único por ambiente, dono, método, rota e chave. O `app_api` lê, grava e apaga; o `app_worker` lê e apaga. O filtro que a usa está em "Idempotência".

A migração `api_credential_writes` acrescenta `created_by`, o id da credencial que criou ou rotacionou esta, e dá ao `app_api` a escrita de `api_credential` por coluna: `INSERT` sem `revoked_at` nem `last_used_at`, e `UPDATE` só nessas duas. Um gatilho recusa, para todo papel, a revogação que volta a nulo ou muda de instante. A matriz está em `docs/dev/tenant-isolation.md`.

Os testes com banco abaixo guardam o isolamento:

| Teste | O que confere |
|---|---|
| `RlsCatalogIT` | Toda tabela de tenant (com `organization_id` ou `account_id`, mais `organization` e `account`) tem RLS ligado e forçado e uma única política, `tenant_isolation`, com a expressão da variante dela; as tabelas com `account_id` têm a chave composta para `account`; nenhum papel de runtime altera coluna de tenant, e em `organization` e `account` eles só leem; nas tabelas da âncora, só o `app_worker` lê e insere checkpoints, folhas e paradas e só lê os reconhecimentos; nenhum papel de runtime contorna a RLS, é dono de objeto ou pode assumir `app_bootstrap`, `app_queue`, `app_migrator` ou o dono do banco; só o `app_bootstrap` tem `BYPASSRLS`, e ele e o `app_queue` não fazem login; as migrações rodam num segundo banco do mesmo cluster. |
| `BootstrapCatalogIT` | As funções `SECURITY DEFINER` são exatamente as da lista de bootstrap e da lista de transição, comparadas por schema, nome e argumentos de identidade em todos os schemas; cada uma tem o dono da lista, o `EXECUTE` listado e `search_path = pg_catalog, pg_temp`; a `claim_jobs` devolve só job, tenant, tentativa e token, a `resolve_credential` só credencial, tenant, hash, escopos, expiração e os estados da conta e da organização, e a `list_destroyed_key_events` só `key_ref` e quantidade; só o `app_api` executa a `resolve_credential`, e só o `app_worker` a `list_destroyed_key_events`; a `list_advanced_heads` e a `event_hash_at` devolvem só escopo, `seq` e hash, só o `app_worker` as executa, nunca misturam os ambientes, e a `event_hash_at` recusa mais de 10.000 posições e vetores de tamanhos diferentes; funções-isca e um operador-isca no `pg_temp` e no `public` não mudam o resultado de nenhuma função listada. |
| `ApiKeyAuthIT` | Pela cadeia real, os casos de 401 iguais byte a byte, a chave malformada sem ir ao banco, o 403 da conta e da organização desativadas em leitura e escrita, o 403 do escopo antes do corpo do método, a conta-alvo pelo `account_id` no escopo `account` dela, o 404 igual para conta de outra organização, de outro ambiente ou inexistente, o 422 da credencial de organização sem `account_id` em rota de negócio e do `account_id` repetido, vazio ou malformado, o 413 antes da autenticação sem consulta ao banco, produção e sandbox separados, valores forjados em cabeçalho, parâmetro e corpo ignorados e o contexto limpo entre requisições num Tomcat de uma thread. |
| `ApiKeyCacheIT` | Com relógio simulado: revogação, conta e organização desativadas valem em até 16 segundos; expiração a cada requisição; segredo errado recusado com a linha em cache; `key_id` desconhecido fora do cache e teto respeitado; nenhum `UPDATE` em `api_credential`. |
| `ApiKeyLogScanIT` | A chave em cabeçalho, query string, caminho, corpo e `X-Request-Id`, de 200 a 500 e numa exceção dentro do filtro, não aparece no log nem nas respostas de erro. |
| `ApiSecurityConfigIT` | Sem `UserDetailsService`, `PasswordEncoder` nem senha gerada; filtro de chave uma vez por requisição e fora do contêiner; sem `Set-Cookie`; `POST` sem token CSRF aceito; `Basic`, `/login` e `/logout` recusados; 404 fora de `/v1/**`; 400 do firewall; 401 e 403 no modelo de erro, nunca 500. |
| `CredentialSchemaIT` | `api_credential` tem as colunas fixas, o hash com 32 bytes e nenhuma coluna com o segredo ou a chave, conferido por varredura de todas as tabelas; como `app_api`, contas irmãs, organizações e ambientes não veem as credenciais umas das outras, o escopo `account` não vê nem grava credencial de organização, sem contexto nada aparece e o hash não é lido; a conta de outra organização é recusada com o mesmo erro da conta inexistente; a `resolve_credential` devolve as colunas fixas, nenhuma linha para credencial revogada ou `key_id` desconhecido, a expiração e os dois estados, e recusa os outros papéis. |
| `CredentialGrantsIT` | Como `app_api`, com SQL direto e nos escopos da conta e da organização: trocar segredo, escopo, prazo ou tenant, apagar, inserir fora do próprio escopo e desfazer uma revogação são recusados, e a credencial continua igual. |
| `QueueTransitionIT` | Matriz de grants de coluna de `job`; `app_worker` e `app_seal` não leem o token nem alteram `job`; um worker com SQL no contexto da conta não toma o job de outro; token errado, nulo ou anterior, contexto de outra conta, organização ou ambiente e escopo `org` não mudam nada; limites do atraso; só `app_worker` e `app_seal` executam as funções. |
| `TenantContextFunctionIT` | Sem contexto, ou com contexto incompleto, a consulta devolve zero linhas; contas irmãs, organizações e ambientes não se veem; a conexão reaproveitada do pool volta sem contexto; a função recusa combinações inválidas. |
| `TenantContextIT` | O banco devolve zero linhas sem contexto, e o repositório de tenant sem escopo falha antes do SQL; a conexão reaproveitada do pool não vê nada depois de commit, rollback, exceção ou `app.*` gravado na sessão; escopo incompleto e recusa do banco viram a exceção do contexto; contas irmãs, organizações e ambientes não se veem; o contexto não abre sem transação e abre em transação somente leitura; escopo diferente na mesma transação é recusado; `REQUIRES_NEW` só tem contexto aberta pelo `TenantContext`; o repositório com `@Transactional` próprio em `REQUIRES_NEW` ou `NOT_SUPPORTED` falha antes do SQL; o repositório chamado num gancho depois do commit ou do rollback falha, em vez de ler sem contexto; o escopo não passa para outra thread, tarefa assíncrona ou execução seguinte; mensagens e log sem identificador de tenant. |
| `StatisticsCatalogIT` | Cada coluna da lista fixa da regra de estatísticas tem estatística 0, a lista é exatamente o conjunto de colunas com estatística 0 e nenhuma coluna com nome da regra fica fora dela; depois de `ANALYZE`, `pg_stats` não tem amostra de nenhuma delas, a amostra que existia antes da regra some, e cada papel de runtime vê zero linhas das tabelas de tenant, com uma tabela sem RLS como controle. |
| `TenantJobIT` | O job roda no escopo `account` dele e não vê conta irmã nem outra organização; jobs em sequência na mesma conexão e thread não herdam contexto, nem depois de exceção do tratador; job com ambiente inválido não chega ao tratador; a reivindicação roda sem contexto. |
| `SchemaConstraintsIT` | Colunas, tipos, índices únicos e de consulta e `CHECK` das tabelas do envelope, de `idempotency_record` e de `outbox_event` contra listas fixas, com isca e controle; colunas de texto permitidas; nenhuma coluna de corpo nem de estado no registro; a mesma chave em produção e no sandbox; trio de tenant incoerente recusado pela chave; colunas sensíveis sem estatística; falha de gravação sem a linha na exceção nem no log. |
| `NotificationSchemaIT` | Colunas e grants de `notification` contra listas fixas; pelo papel real, a linha que não começa em `sent` ou `failed`, o destino sem máscara, o identificador do provedor repetido, o signatário de outra conta e a leitura, a mudança e a remoção pelos papéis que não as têm são recusados. |
| `IdempotencyAttackIT` | Como `app_api`, por SQL direto, o escopo `account` vê só os registros da conta, o `org` os da organização no ambiente, a gravação com outro dono ou tenant é recusada, o `UPDATE` é recusado e o `DELETE` de outro tenant não apaga nada; os ataques por HTTP estão em "Idempotência". |
| `EnvelopeTenantIsolationIT` | Linhas criadas pelos repositórios no `TenantContext`; `app_api` e `app_worker` na conta irmã, em outra organização e em `sandbox` não leem, não mudam, não apagam e não gravam as linhas da conta. |
| `EnvelopeTransitionIT` | Todos os pares das quatro máquinas por `UPDATE` direto; instantes incoerentes recusados; 16 transações concorrentes de cancelamento e conclusão por rodada, 200 rodadas, três execuções, com um vencedor por rodada. |
| `TransitionParityIT` | A tabela de transições do Java, a função do banco e o `UPDATE` direto dão o mesmo veredito em cada par. |
| `EnvelopeImmutabilityIT` | Matriz de grants por coluna; troca de documento, hash, signatário e campo recusada para `app_api`, `app_worker` e `app_seal`; contato do signatário congelado depois de `signed`; inserção tardia recusada. |
| `EnvironmentCatalogIT` | As tabelas com `environment` são as de uma lista fixa, cada uma com a condição de ambiente na política e a chave composta para `account`, com iscas; como `app_api` e `app_worker` com SQL direto, a mesma organização não vê o outro ambiente no escopo `org`, a conta do outro ambiente não vê nada no escopo `account`, o `WITH CHECK` recusa o ambiente diferente do contexto, o trio recusa a conta trocada, `file` não aceita a rota de storage do outro ambiente e o contexto montado com `set_config` não mostra outra organização. |
| `SandboxIsolationIT` | Pela cadeia real, o 404 igual ao do recurso inexistente entre produção e sandbox em leitura, escrita, listagem e remoção; a credencial de organização com a conta do outro ambiente; ambiente forjado em cabeçalho, consulta, corpo e `X-Request-Id`; prefixo trocado com o 401 da chave desconhecida; cache com as duas credenciais; troca de ambiente na transação recusada; job de cada ambiente no próprio escopo; log e métricas sem valor de tenant. |
| `TenancySchemaIT` | `organization` e `account` devolvem zero linhas sem contexto ou com contexto incompleto, e o `WITH CHECK` recusa o `INSERT`; contas irmãs, organizações e ambientes não se veem; o escopo `account` não vê `organization`; a organização de uma com a conta de outra não vê nada; padrões e valores aceitos das colunas; `job` com conta de outra organização é recusado pela chave com o mesmo erro da conta inexistente. |

Toda migração que cria tabela de tenant precisa manter o `RlsCatalogIT` verde.

## Fila de jobs

A `V2__jobs.sql` cria a tabela `job`, de tenant, a tabela `shedlock` e a função de bootstrap `claim_jobs`. Os módulos enfileiram pela interface `JobQueue` do módulo `ops`, na transação que o `TenantContext` abriu com o escopo que cobre a conta do job; o payload aceita só ids, inteiros, booleanos, instantes e constantes de enum. Cada tipo de job tem um bean `JobHandler` ou, quando chama serviço externo, `PhasedJobHandler`. A entrega é pelo menos uma vez: o tratador pode rodar mais de uma vez para o mesmo job (lease vencido, worker morto depois do efeito) e precisa ser idempotente no que faz fora da transação do job.

O laço de execução reivindica um lote por tipo com `claim_jobs` (`FOR UPDATE SKIP LOCKED`), sem contexto de tenant, e roda cada job no `TenantContext` com o escopo `account` do próprio job: chama o tratador e conclui o job na mesma transação. Um job cujo tenant não fecha não chega ao tratador. A reivindicação devolve um token de lease, que o worker passa às funções `complete_job`, `reschedule_job`, `fail_job` e `release_job`; os papéis de runtime não têm `UPDATE` em `job` nem leem a coluna do token. Cada reivindicação gera outro token: depois que outro worker reivindica o job de lease vencido, o worker anterior não o muda mais. O token não vai para log, `last_error` nem mensagem de exceção. A `V6__bootstrap_and_queue_functions.sql` se aplica com os workers e o selo parados e a fila drenada: ela devolve à fila o job em execução com lease vencido, recusa rodar com lease ainda válido e desiste em 5 segundos se outra sessão segura a tabela `job` (detalhes em `docs/dev/tenant-isolation.md`). Um job cujo worker morre volta à fila quando o lease vence. Na parada normal, o job do lote que não começou volta logo à fila, sem gastar a tentativa (`docs/dev/jobs.md`). O lease e o `run_at` seguem o relógio do banco: a `claim_jobs` lê o `clock_timestamp()` e não recebe o instante de quem chama, e o desvio de relógio entre instâncias não decide qual worker fica com o job. Em falha, o job é reagendado com backoff exponencial e jitter; esgotadas as tentativas, fica em `failed` com a classe do último erro. O tratador que lança `PermanentJobFailureException` leva o job a `failed` na hora, sem nova tentativa, com a classe da causa. As tarefas recorrentes usam `@Scheduled` com `@SchedulerLock` do ShedLock e rodam uma vez por janela no cluster. O laço da fila roda num agendador próprio, de um thread, e as tarefas recorrentes ficam no agendador do Spring; com a fila cheia, elas não esperam o laço. A trava do ShedLock usa a hora do banco: a tabela `shedlock` não recebe instante da aplicação, e um relógio adiantado não prende a trava.

O `PhasedJobHandler` roda em três fases, para a chamada externa não segurar conexão do banco: uma transação curta que grava o registro da tentativa, a chamada sem transação e sem conexão, e uma transação nova que conclui o job com o token de lease e grava o resultado. O valor gerado na primeira fase, como um código de uso único, só existe na memória da execução. Esse modo existe só no perfil `worker`, e a aplicação não sobe se `okei.jobs.lease` não for maior que a soma dos prazos do tratador. O guia é `docs/dev/jobs.md`.

A fila só liga quando a aplicação tem `DataSource`. O laço e as tarefas recorrentes rodam com `okei.jobs.enabled=true`, que o perfil `worker` define.

| Propriedade | Padrão | Uso |
|---|---|---|
| `okei.jobs.enabled` | `false` | Liga o laço e as tarefas recorrentes na instância |
| `okei.jobs.lease` | `5m` | Reserva de um job reivindicado; vencida, o job volta à fila |
| `okei.jobs.batch-size` | `10` | Jobs reivindicados por vez, por tipo; no modo de três fases, um por vez, até esse total por volta |
| `okei.jobs.poll-interval` | `1s` | Espera entre buscas quando a fila esvazia |
| `spring.lifecycle.timeout-per-shutdown-phase` | `60s` no `worker` | Prazo da parada: o laço não reivindica mais, termina o que já reivindicou e devolve à fila o que não começou |
| `okei.jobs.release-reserve` | `5s` | Fim do prazo da parada em que os jobs do lote que não começaram voltam à fila; o job em curso tem o prazo inteiro |
| `okei.jobs.backoff-base` | `10s` | Espera depois da primeira falha; dobra a cada nova falha |
| `okei.jobs.backoff-max` | `1h` | Teto da espera, de até 1 dia (o teto da `reschedule_job`) |
| `okei.jobs.backoff-jitter` | `0.2` | Fração da espera sorteada para baixo |
| `okei.jobs.max-attempts` | `8` | Tentativas antes do estado `failed` |

O `JobQueueIT` cria a organização e a conta de cada tenant antes dos jobs, porque `job` referencia `account`, e confere 4 workers concorrentes com 1.000 jobs sem duplicar nenhum, o retorno do job depois do lease, que o worker de lease vencido não conclui, não reagenda nem encerra como falha a tentativa seguinte (a cerca é o token de lease), que o token não aparece no log da fila, no `last_error` nem no payload, o backoff até o limite de tentativas, a tarefa recorrente com duas instâncias e as permissões da tabela e da função.

O laço percorre os tipos numa ordem fixa, com o envio do código de uso único em primeiro. A ordem não interrompe um job que já começou.

## Notificações

O módulo `notifications` manda o código de uso único por e-mail e SMS pela `NotificationPort`, num job de três fases do papel `worker`. Não há provedor real: no modo local, os sinks entregam ao Mailpit; com `okei.environment=integration` e `okei.notifications.integration-sink.enabled=true`, o sink entrega na caixa de teste do ambiente. O SMS não leva link, e nenhuma mensagem tem imagem remota nem rastreador. O destino e o código não vão para log, métrica nem exceção. Enquanto a porta ou a fonte de conteúdo não existe, o `worker` avisa na subida e o gauge `okei.notifications.handler.registered` fica em 0. O guia é `docs/dev/notificacoes.md`.

## Storage de objetos

A `V3__storage_location.sql` cria a tabela `storage_location`, sem tenant: cada linha diz o provedor, o endpoint, a região e o bucket de uma combinação de ambiente do tenant (`production`, `sandbox`) e classe de dado (`documents`, `manifests`, `evidence-images`, `anchors`). Há no máximo uma linha por combinação, e um bucket atende uma rota só. A `V14__file_storage_location_environment.sql` amarra a rota gravada em `file` ao ambiente da linha, com a chave composta `(storage_location_id, environment)` para `storage_location (id, environment)`. A `V4__storage_location_normalized_endpoint.sql` aceita o endpoint só na forma normalizada (host em minúsculas, sem usuário e senha, sem a porta padrão do esquema, sem barra no fim), para que duas grafias do mesmo endereço não dividam um bucket. A migração não grava rotas; cada ambiente grava as suas. No perfil `local`, o Flyway lê também `db/local`, cujo `afterMigrate.sql` grava depois de cada migrate as oito rotas para os buckets do SeaweedFS do Compose. Os buckets seguem o padrão `okei-<ambiente>-<classe>`, sem versionamento; os do sandbox são `okei-sandbox-documents`, `okei-sandbox-manifests`, `okei-sandbox-evidence-images` e `okei-sandbox-anchors`, e nenhuma configuração de perfil grava rota de uma classe do sandbox para um bucket de produção.

Os módulos gravam e leem objetos pelo `EnvironmentStorageAccess`, de `tenancy.environment`, que recebe o `TenantScope` da execução, a classe e a chave do objeto e é o único chamador da `StoragePort` do módulo `files` (regra do `ArchitectureTest`, que segue as dependências entre classes da aplicação). O ambiente vem só do escopo, e a chave começa por ele, com o próprio valor `production` ou `sandbox`: chave de outro ambiente, sem o segmento de ambiente ou com o segmento abreviado, em maiúsculas ou com sufixo é recusada com `ObjectKeyRefusedException`, sem chamada à porta e sem a chave na mensagem. Quem chama monta a chave só com identificadores opacos, sem dado pessoal; o formato da `ObjectKeys` recusa chave com espaço, `@`, acento ou segmento vazio. A gravação e a URL pré-assinada de PUT devolvem o id da rota usada, que o registro do arquivo guarda. Combinação sem rota lança `StorageRouteNotFoundException` e nada é gravado: não existe bucket padrão. Falha do provedor vira `StorageException`.

O adaptador S3 (`files.adapters.s3`) usa o AWS SDK v2 com um cliente por rota; quando a linha de uma rota muda, o cliente antigo é fechado e outro é criado. A URL pré-assinada de PUT é assinada com o `Clock` injetado. O `S3PutPresignerTest` compara essa URL com a do `S3Presigner` do SDK, assinada no mesmo instante, e falha se as duas divergirem depois de uma atualização do SDK. A porta só liga quando a aplicação tem `DataSource` e `okei.storage.s3.access-key`.

| Propriedade | Padrão | Uso |
|---|---|---|
| `okei.storage.s3.access-key` | | Chave de acesso do provedor |
| `okei.storage.s3.secret-key` | | Segredo da chave de acesso |
| `okei.storage.s3.path-style-access` | `false` | Bucket no caminho da URL; o SeaweedFS local usa `true` |
| `okei.storage.s3.presigned-put-ttl` | `15m` | Prazo da URL pré-assinada de PUT, de 1 segundo a 7 dias |

O `StorageRoutingIT` sobe o SeaweedFS 4.57 e confere que objetos de produção e de sandbox caem em buckets diferentes, que combinação sem rota não grava nada, que a URL de PUT vencida é recusada e, para cada perfil, aplicando as migrações com os locais do Flyway da configuração dele, que nenhuma classe do sandbox aponta para bucket de produção. O `EnvironmentStorageAccessTest` confere o componente com uma porta espiã e um corpus fixo de chaves, e o `EnvironmentStorageIT`, no SeaweedFS do Compose, o bucket de cada ambiente nas quatro classes, a ausência com o escopo do outro ambiente, a URL pré-assinada do sandbox e a falta de rota. O guia de produção e sandbox está em `docs/dev/tenant-isolation.md`.

## AC, TSA e LCR de teste

O `okei-devtools` gera por código uma AC de teste (raiz, intermediária, certificado de selo, certificado de selo revogado e certificado de TSA), serve a LCR por HTTP e responde como TSA RFC 3161. Todas as chaves são RSA 3072, todas as assinaturas são SHA-256 com RSA e todo titular tem "TESTE" no nome. Todo certificado leva uma extensão não crítica com o OID reservado do projeto para AC de teste e o valor `okei-devtools` (`TestCertificateMarker`, no `okei-signer-protocol`), pela qual o `seal-signer` recusa o certificado de teste em produção. O módulo entra só em escopo `test`: o enforcer recusa o `okei-devtools` em `compile` e `runtime` no `okei-platform` e no `okei-seal-signer`. No ambiente local, a aplicação fala com a TSA e com a LCR por HTTP e não precisa do módulo no classpath.

Para gerar o material:

```sh
scripts/dev-pki.sh
```

O script empacota o módulo se o jar ainda não existir e grava tudo em `.okei-local/pki/`, diretório ignorado pelo git:

| Arquivo | Conteúdo |
|---|---|
| `ca.p12` | Raiz e intermediária, com as chaves, para assinar as LCRs |
| `seal.p12`, `seal-revoked.p12`, `tsa.p12` | Certificado de selo, certificado de selo revogado e certificado de TSA, cada um com a cadeia |
| `pkcs12-password.txt` | Senha dos PKCS#12, gerada aleatoriamente a cada geração |
| `*.crt` | Certificados públicos em PEM |
| `root.crl`, `intermediate.crl` | LCRs do momento da geração, em DER |
| `pki.properties` | Endereço da LCR gravado nos certificados |

Sem `--force`, o script não refaz o material que já existe; se o material existente tiver outra URL de LCR, ele informa a URL atual. A URL da LCR gravada nos certificados é `http://<host>:<porta>`, com o host de `OKEI_DEVTOOLS_CRL_HOST` (padrão `localhost`) e a porta de `OKEI_DEVTOOLS_CRL_PORT`; sem ela, de `OKEI_PORT_CRL` do ambiente ou do `.okei-local/ports.env` (gerado por `scripts/dev-ports.sh`); sem nenhuma, 18319. Trocar o host ou a porta exige gerar o material de novo com `--force`.

O script e o Compose usam o jar que estiver em `okei-devtools/target/`. Se o jar for mais antigo que o `pom.xml` ou que algum arquivo de `src/main` do módulo, o script recusa e pede o `package`. Depois de mudar o módulo, rode `./mvnw -pl okei-devtools -am package` antes do `scripts/dev-pki.sh --force` e do `docker compose --env-file .okei-local/ports.env up`.

Para subir a TSA e a LCR no host, sem Docker (no Compose, o serviço `okei-devtools` faz o mesmo):

```sh
java -jar okei-devtools/target/okei-devtools-*.jar serve
```

Opções do jar:

| Comando | Opção | Padrão | Valor aceito |
|---|---|---|---|
| `generate` | `--crl-host` | `localhost` | Nome de host ou IP, sem esquema, porta nem caminho |
| `generate` | `--crl-port` | 18319 | Porta de 1 a 65535 |
| `generate` | `--force` | desligado | Refaz o material existente |
| `serve` | `--bind` | `127.0.0.1` | Só endereço IP literal; o Compose usa `0.0.0.0` dentro do contêiner |
| `serve` | `--tsa-port` | 18318 | Porta de 1 a 65535 |
| os dois | `--dir` | `.okei-local/pki` | Diretório do material |

Valor inválido sai com código diferente de zero e a mensagem de uso. O `serve` imprime o endereço e as portas em que escuta.

| Serviço | Porta padrão | Endereço |
|---|---|---|
| TSA | 18318 (`--tsa-port`) | `POST http://localhost:18318/tsa`, com `Content-Type: application/timestamp-query` |
| LCR da raiz | 18319 (a do material) | `GET http://localhost:18319/crl/root.crl` |
| LCR da intermediária | 18319 (a do material) | `GET http://localhost:18319/crl/intermediate.crl` |

A LCR da intermediária lista o certificado de selo revogado. Cada pedido recebe uma LCR nova, assinada na hora, com validade de sete dias. O número da LCR é por emissor: a raiz e a intermediária têm contadores próprios, que partem dos segundos desde a época e crescem a cada LCR, também entre reinícios do `serve`. A TSA aceita SHA-256, SHA-384 e SHA-512 e carimba com a política `2.999.1.1`.

Nos testes, as classes `TestPkiGenerator`, `CrlPublisher`, `DevTsa` e `DevPkiHttpServer` recebem um `Clock`: o relógio define o início da validade dos certificados, a data das LCRs e a hora do carimbo, e a validade dos certificados finais é configurável, o que permite simular vencimento. O `DevTsaIT` pede carimbos pelo `OnlineTSPSource` do DSS e o `DevCrlIT` valida o certificado de selo com a LCR servida, as duas em portas livres escolhidas no teste.

O `okei-platform` usa o `okei-devtools` nos testes da TSA, em escopo `test`. A importação do código de produção no `ArchitectureTest` e no `TimestampSourceRuleTest` deixa de fora as classes do `okei-devtools`.

O `DevPkiJarIT` roda o jar como processo e confere as opções `--bind` e `--crl-host`.

Os testes de integração do módulo rodam com `./mvnw -B -pl okei-devtools -am verify -Dit.test='Dev*IT'`. O `IntegrationTestNamesTest` falha se alguma classe `*IT` do módulo não casar com `Dev*IT` e ficar fora desse comando.

O `PrivateKeyFilesTest` falha se algum arquivo `.p12`, `.pfx` ou `.key`, ou `.pem` com chave privada, estiver versionado. A lista vem de `git ls-files`; fora de um checkout git, o teste percorre a árvore sem `.git/`, `.okei-local/` e `target/`.

## Carimbo do tempo

A `TimestampPort` (módulo `shared`, adaptador em `shared.adapters.tsa`) pede o carimbo de um resumo SHA-256, SHA-384 ou SHA-512 à TSA do ambiente (`production` ou `sandbox`) pelo `OnlineTSPSource` do DSS e, antes de entregar o carimbo, confere a assinatura, a cadeia até as âncoras do ambiente, o uso estendido `timeStamping` crítico e a validade do certificado da TSA no `genTime`, o algoritmo e o resumo, o nonce, a política aceita e o desvio do `genTime` (até 5 minutos). Toda falha é uma `TimestampException`: indisponível (com retry pela fila), recusada ou inválida. A porta não repete pedido, recusa a chamada com transação do banco ativa, resolve o nome da TSA a cada conexão e conecta só no IP aprovado pela guarda da saída HTTP (`docs/dev/outbound-http.md`), e publica o desvio em `okei.tsa.skew.seconds` e os pedidos em `okei.tsa.requests`. Revogação do certificado da TSA e mTLS ficam para depois. O guia, com a configuração `okei.tsa.*`, a guarda de URL e de credenciais e a classificação das falhas, está em `docs/dev/tsa.md`.

| Teste | O que confere |
|---|---|
| `TimestampPortIT` | Carimbo da TSA do `okei-devtools` no loopback, com relógio simulado, pela porta e pelo `TSPSource` do DSS |
| `TimestampAttackIT` | Carimbo de outra TSA, nonce e resumo diferentes, concorrência, isolamento entre ambientes, credenciais e redirecionamento |
| `TimestampFailureIT` | TSA fora do ar, lenta, com 5xx, 429, 4xx, resposta vazia, truncada, ilegível ou grande demais |
| `TimestampJobRetryIT` | Retry pela fila de jobs, carimbo inválido sem retry e conexão do banco livre durante a chamada, com o PostgreSQL do Testcontainers |
| `TimestampConfigTest`, `TimestampTransactionGuardTest`, `TimestampSkewMetricTest`, `TimestampSourceRuleTest`, `TimestampLogScanTest` | Configuração e perfis, guarda de transação, métricas, regra do ArchUnit e varredura de log com canário |

Os quatro `Timestamp*IT` rodam com `./mvnw -B -pl okei-platform -am verify -Dit.test='Timestamp*IT'`; só o `TimestampJobRetryIT` precisa de Docker.

## Processo seal-signer

O `seal-signer` recebe do papel `seal` um pedido de 67 bytes com um digest e devolve a assinatura. Há um processo por ambiente, e cada um aceita só o `seal` do mesmo ambiente, por TLS com certificado de cliente. A chave de selo fica num pacote cifrado, aberto uma vez na subida, e cada pedido é gravado num registro antes de ser assinado. Em produção, certificado de AC de teste é recusado. Por enquanto o processo só sobe no modo local, porque os adaptadores do provedor não existem. O formato das mensagens, a configuração `okei.signer.*` e os testes estão em `docs/dev/seal-signer.md`.

## Ambiente local

O `compose.yaml` sobe as dependências do perfil `local`. O guia completo, com credenciais, papéis do banco, buckets, TSA e LCR, está em `docs/dev/ambiente-local.md`.

```sh
scripts/dev-credentials.sh     # senhas e chaves em .okei-local/, um arquivo por serviço e por papel
scripts/dev-ports.sh           # nome do projeto e portas em .okei-local/ports.env
scripts/dev-pki.sh             # AC de teste em .okei-local/pki
docker compose --env-file .okei-local/ports.env up -d --wait
./mvnw -pl okei-platform -am package -DskipTests
OKEI_ENVIRONMENT=local java -jar okei-platform/target/okei-platform-0.1.0-SNAPSHOT.jar \
  --spring.profiles.active=local
# com a API em /v1, no papel api:
OKEI_ENVIRONMENT=local java -jar okei-platform/target/okei-platform-0.1.0-SNAPSHOT.jar \
  --spring.profiles.active=local,api
docker compose --env-file .okei-local/ports.env down -v   # derruba e apaga os volumes
```

Nenhuma credencial fica no repositório: o `.env.example` lista só os nomes das variáveis, e cada serviço do Compose recebe só as variáveis que usa. No perfil `local`, os papéis `api`, `worker`, `seal`, `validator` e `ops` leem cada um só as credenciais deles e conectam ao banco com o próprio usuário; `local` sem papel vale como `api`. A `OKEI_DB_OPS_PASSWORD` só chega ao `ops`. A lista por papel está no guia.

As senhas de administração, do `okei_admin` e do `okei_keystore_admin`, chegam a todo papel que aplica migrações na subida, que são todos menos o `ops`; o `validator` recebe só a do banco principal. Fora do modo local, as credenciais vêm do ambiente de cada processo.

Um clone ou worktree tem um projeto do Compose, com o nome em `COMPOSE_PROJECT_NAME` e as portas no `.okei-local/ports.env`, e dois clones sobem o Compose ao mesmo tempo, cada um com o seu bloco de portas. Todas as portas são publicadas só em `127.0.0.1`, na porta da variável; sem ela, vale o padrão:

| Serviço | Variável | Padrão |
|---|---|---|
| PostgreSQL principal (`okei`) | `OKEI_PORT_POSTGRES` | 15432 |
| PostgreSQL do keystore (`okei_keystore`) | `OKEI_PORT_KEYSTORE` | 15433 |
| S3 local (SeaweedFS 4.57) | `OKEI_PORT_S3` | 18333 |
| Mailpit, SMTP | `OKEI_PORT_SMTP` | 11025 |
| Mailpit, interface e API | `OKEI_PORT_MAILPIT` | 18025 |
| TSA do `okei-devtools` | `OKEI_PORT_TSA` | 18318 |
| LCR do `okei-devtools` | `OKEI_PORT_CRL` | 18319 |

O perfil `local` e os testes leem o mesmo `ports.env`. O guia traz os dois ambientes ao mesmo tempo, passo a passo.

Nos perfis `worker` e `seal`, a `TimestampPort` usa a TSA do Compose nos dois ambientes, com a raiz da AC de teste de `.okei-local/pki/` como âncora. Ela fica no loopback, e a subida desses perfis no modo local leva `--okei.outbound.allow-loopback=true`.

O `scripts/dev-credentials.sh` gera também a chave mestra do KMS local em `.okei-local/kms/master.key` (32 bytes, diretório 700 e arquivo 600), que nenhum contêiner usa e que o script nunca refaz. O keystore tem migrações e papéis próprios (`ks_migrator`, `ks_app` e `ks_maintainer`), criados na primeira subida do volume; o esquema, o KMS local, a WORM local, a destruição de chave e a reescrita diária estão em `docs/dev/keystore.md`. O HMAC da trilha e a cifra de campo e de imagem com as subchaves do signatário (`TrailHmac`, `FieldCrypto` e `ImageCrypto`, nos perfis `api`, `worker` e `seal`), com o formato v1, a AAD v1 e os limites, estão em `docs/dev/crypto.md`.

No perfil `worker`, a `KeyDestruction` destrói a chave do signatário em quatro passos (lápide na WORM, lápide no banco principal, lápide e `DELETE` no keystore, retirada do cache) e recusa ser chamada dentro de uma transação do banco principal; a `TombstoneUnion` une as lápides das três fontes depois de uma restauração; o `DestructionVerifier` roda uma vez por dia, e a reescrita da `signer_key`, particionada por hash de `key_ref` em 16 partições, reescreve uma partição por vez, cada uma uma vez por dia, com nova tentativa no mesmo dia e alerta por partição. Ao fim da rodada, o ciclo de WAL (batimento, `pg_switch_wal()` e `CHECKPOINT` até dar uma volta nos segmentos guardados) tira a chave destruída do `pg_wal` do primário em até 24 h e do standby em até 48 h, com o alerta `keystore_wal_cycle_overdue`. Depois da destruição, a chave ainda existe nas cópias de recuperação do keystore por até 8 dias; o guia descreve a janela e quem a controla.

O `LocalEnvironmentIT` confere o ambiente de ponta a ponta com o Compose de pé e é pulado sem ele; com `-Dokei.local.required=true`, falha. Antes de conectar, ele confere pelo Docker que cada porta pertence ao projeto do `ports.env` e que a porta da LCR do material da PKI é a do arquivo; com a porta de outro projeto ou o material de outra porta, falha com uma mensagem que diz qual.

Todos os direitos reservados.
