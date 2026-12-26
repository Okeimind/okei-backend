# Credenciais de API

A API autentica o integrador por chave de API. Este guia descreve o formato da chave, o gerador, o que o banco guarda e a autenticação das rotas `/v1/**`. A tabela `api_credential`, a política de RLS e a função `resolve_credential` estão em `docs/dev/tenant-isolation.md`.

## Formato da chave

```text
ak_live_<key_id>.<segredo>    credencial de produção
ak_test_<key_id>.<segredo>    credencial de sandbox
```

| Parte | Tamanho | Alfabeto | Origem |
|---|---|---|---|
| prefixo | 8 caracteres | `ak_live_` ou `ak_test_` | o ambiente da credencial |
| `key_id` | 32 caracteres | hexadecimal minúsculo (`0-9`, `a-f`) | 16 bytes do `SecureRandom` |
| separador | 1 caractere | `.` | fixo |
| segredo | 43 caracteres | base64url sem preenchimento (`A-Z`, `a-z`, `0-9`, `-`, `_`) | 32 bytes (256 bits) do `SecureRandom` |

A chave inteira tem 84 caracteres e casa com `^ak_(live|test)_[0-9a-f]{32}\.[A-Za-z0-9_-]{43}$`. O ponto não aparece no `key_id` nem no segredo, então a chave se divide sem ambiguidade: prefixo fixo, `key_id` até o ponto, segredo depois dele.

O prefixo é sempre o do ambiente que o gerador recebe: `production` dá `ak_live_` e `sandbox` dá `ak_test_`. Qualquer outro ambiente é recusado com `IllegalArgumentException` e mensagem fixa. O prefixo só mostra o ambiente. Quem decide o ambiente da requisição é a credencial gravada no banco; a autenticação da API, que chega depois deste gerador, confere que o prefixo bate com ele.

O `key_id` é público. Ele localiza a credencial e aparece na listagem, mas não autentica. Ele vem do gerador criptográfico, sem contador, relógio nem UUIDv7: um identificador previsível em parte deixaria um atacante adivinhar os `key_id` das credenciais seguintes.

## O que o banco guarda

O banco guarda o `key_id` e o SHA-256 do segredo, na coluna `secret_sha256` (`bytea` de 32 bytes, com `CHECK`). O hash é calculado sobre os 43 caracteres do segredo em ASCII, como aparecem na chave. O segredo e a chave inteira não vão para nenhuma coluna de nenhuma tabela.

Com 256 bits de entropia no segredo, um hash lento (bcrypt, scrypt, Argon2) não acrescenta defesa: a defesa contra adivinhação é o tamanho do segredo. O SHA-256 basta, e a comparação cabe em cada requisição.

## Gerador

O módulo `iam` expõe na raiz do pacote:

| Tipo | Papel |
|---|---|
| `ApiKeys` | Interface do gerador: `generate(environment)` devolve um `GeneratedApiKey`. |
| `GeneratedApiKey` | Ambiente, `key_id`, chave inteira e hash do segredo. |
| `ApiKey` | A chave inteira. `reveal()` devolve o texto, para entregar uma única vez a quem pediu a credencial. |
| `SecretHash` | Os 32 bytes do SHA-256 do segredo. `bytes()` devolve uma cópia. |

A implementação é a `SecureApiKeyGenerator`, em `iam.internal`. Ela sorteia o `key_id` e o segredo com `SecureRandom`, apaga do array os bytes do segredo depois de codificá-los e não escreve em log, nem em caso de recusa.

O `toString()` de `ApiKey`, `SecretHash` e `GeneratedApiKey` não mostra a chave, o segredo, o hash nem o `key_id`; o de `GeneratedApiKey` mostra só o ambiente. `ApiKey` e `SecretHash` não redefinem `equals`: a comparação do segredo fica com o comparador único da autenticação, descrito abaixo.

Chave de teste nasce por código a cada execução, pelo gerador de produção. Nenhum fonte, recurso ou documento traz chave literal, nem de exemplo.

## Autenticação da API

Toda rota em `/v1/**` exige a chave no cabeçalho:

```text
Authorization: Bearer <chave>
```

O esquema `Bearer` não distingue maiúsculas. Entre ele e a chave vai um espaço, e depois da chave nada. A chave não é lida de query string, de corpo nem de outro cabeçalho: a URL vai para log de borda e de proxy.

### Respostas

| Situação | Resposta |
|---|---|
| Cabeçalho ausente, outro esquema (inclusive `Basic`), chave malformada, vários cabeçalhos `Authorization` ou várias credenciais no mesmo cabeçalho, `key_id` inexistente, segredo errado, prefixo de outro ambiente, credencial revogada ou expirada, rota inexistente em `/v1/**` sem credencial válida | 401, com `WWW-Authenticate: Bearer` |
| Organização desativada (toda credencial dela, de organização ou de conta, em produção e no sandbox, em leitura e escrita) | 403 |
| Conta desativada | 403 |
| Conta-alvo de outra organização, de outro ambiente, inexistente ou fora do formato de UUID; credencial de conta que indica outra conta | 404 |
| Conta-alvo desativada | 403 |
| Credencial sem o escopo de API da rota | 403 |
| Recurso de outra conta, de outra organização ou do outro ambiente | 404 |

Todas saem no modelo de erro da API, com `request_id`. Os casos de 401 dão o mesmo status, o mesmo corpo e os mesmos cabeçalhos, salvo o `request_id`; os de 404 da conta-alvo também. O ambiente da requisição vem da linha do banco: o prefixo da chave só confere, e uma chave de produção com o prefixo `ak_test_` (ou o inverso) recebe o 401 de chave inválida.

### Ordem das checagens

1. Formato da chave, sem banco: 401.
2. `key_id` e comparação do hash do segredo, sempre uma comparação: contra o hash do banco ou, quando o `key_id` não existe ou a credencial foi revogada, contra um resumo fixo sorteado na subida. Falha: 401.
3. Prefixo igual ao ambiente da credencial: 401.
4. Expiração conferida com o `Clock` a cada requisição, mesmo com a linha em cache: 401.
5. Ponto de controle de quem chama (`CredentialCheckpoint`): o limite de requisições da credencial consome uma ficha; com o balde esgotado, 429 (`docs/dev/rate-limit.md`).
6. Organização desativada: 403.
7. Conta desativada: 403.
8. Conta-alvo: 404 ou 403.
9. Escopo de API da rota, pela segurança de método: 403.

O 401 vem antes do 403: credencial revogada ou expirada de uma organização desativada recebe 401. O 401 não consome ficha da credencial, e conta nos limites de falhas do endereço e do `key_id` apresentado; com um deles esgotado, sai um 429 no lugar do 401, sempre depois da comparação do passo 2 (`docs/dev/rate-limit.md`). Do passo 5 em diante, toda resposta consome e leva os cabeçalhos de limite restante, e com o balde esgotado a conta-alvo não é consultada.

### Comparação do segredo

O `ApiKeyParser` recorta a chave com uma expressão regular e calcula o SHA-256 do segredo direto sobre os bytes do cabeçalho, sem criar um texto só com o segredo. O `SecretComparator` é o único comparador: compara os 32 bytes com `MessageDigest.isEqual`. Nenhum provedor do Spring Security compara o segredo.

O tempo de resposta ainda varia em dois pontos, sem compensação: o `key_id` existente leva alguns microssegundos a mais na função do banco, e um `key_id` usado nos últimos 15 segundos responde do cache, sem ir ao banco. Nos dois casos o atacante só confirma um `key_id` que já tem, e o segredo de 256 bits continua sendo a barreira.

### Escopo de tenant e conta-alvo

A autenticação devolve um `RequestActor`: a credencial (o ator), o `TenantScope` em que a requisição roda, a conta-alvo em `onBehalfOf`, os escopos de API, o prazo gravado da credencial e a parte pública da chave (`key_id`). Nenhum cabeçalho, parâmetro nem corpo escolhe ambiente, organização ou ator.

| Credencial | Escopo de tenant |
|---|---|
| De conta | `account` da própria conta |
| De organização, sem conta-alvo | `org` |
| De organização, com conta-alvo | `account` da conta-alvo, com `onBehalfOf` igual a ela |

Com conta-alvo, a autenticação lê a conta numa transação própria do `TenantContext`, só de leitura, no escopo `org` da credencial (`TargetAccountRepository`, que implementa `TenantScoped`). A política de `account` só mostra contas da mesma organização e do mesmo ambiente: sem linha, 404. Só depois o ator recebe o escopo `account` da conta-alvo, que o serviço abre numa segunda chamada ao `TenantContext`. O escopo `org` com filtro na aplicação não é usado para a conta-alvo.

O escopo `accounts:manage` só chega ao ator no escopo `org`. Uma credencial de conta com esse escopo, gravada à força no banco, e a credencial de organização que age numa conta-alvo não o recebem.

A conta-alvo vem só do parâmetro de consulta `account_id`, declarado no OpenAPI. O filtro o lê da query string (`TargetAccountParameter`), sem ler o corpo; repetido, ele recebe 400 `bad_request` com o motivo `duplicate_parameter`, e vazio ou malformado, 422 `validation_failed` com `invalid_format`, os dois nomeando `account_id` e depois da autenticação. Na operação de negócio (`@RequiresTargetAccount`), a credencial de organização sem o parâmetro recebe 422 com o motivo `required`. Os detalhes estão em `docs/dev/api.md`.

O serviço lê o ator com `@AuthenticationPrincipal RequestActor` e roda o trabalho com dado de tenant em `tenantContext.call(actor.scope(), ...)`. O contexto de segurança fica só no atributo da requisição e é limpo pelo Spring Security ao fim de cada uma; o escopo de tenant vale só dentro do `call`. A requisição seguinte na mesma thread não herda nada, nem depois de exceção.

### Escopo de API por método

Cada método de controller em `/v1/**` declara o escopo exigido:

```java
@GetMapping("/v1/envelopes")
@PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
List<EnvelopeView> list(@AuthenticationPrincipal RequestActor actor) { ... }
```

Cada escopo da credencial vira a autoridade `SCOPE_<escopo>`. Sem o escopo, a resposta é 403 antes de o corpo do método rodar, exista ou não o recurso. A regra 13 do `ArchitectureTest` recusa método de rota em `/v1/**` sem essa declaração, ou com outra expressão.

### Configuração do Spring Security

`spring-boot-starter-security`, versão do BOM do Spring Boot (Spring Security 7.2.0). A `ApiSecurityConfiguration`, no módulo `api`, declara:

- a cadeia de `/v1/**`, com o filtro de chave antes do `AuthorizationFilter`, toda rota autenticada, `SessionCreationPolicy.STATELESS` e contexto de segurança só no atributo da requisição;
- a cadeia padrão, que libera só o `GET` da saúde do actuator (`/actuator/health` e abaixo) e o despacho de erro do contêiner, e responde 404 no modelo de erro a todo o resto, inclusive `/login`, `/logout` e `/error` pedido direto. Área nova do site declara a sua cadeia;
- nas duas, `csrf`, `formLogin`, `httpBasic`, `logout`, `requestCache` e `anonymous` desligados. Nenhuma resposta cria sessão nem traz `Set-Cookie`.

A `UserDetailsServiceAutoConfiguration` fica de fora (`OkeiApplication`): não há `UserDetailsService`, `PasswordEncoder` nem senha gerada no log.

O filtro de chave não é bean, e o Spring Boot não o registra também como filtro do contêiner: ele roda uma vez por requisição, só no despacho `REQUEST`. O `RequestIdFilter` roda antes da cadeia de segurança, e o 401 e o 403 levam o `request_id`.

O ponto de entrada (401 com `WWW-Authenticate: Bearer`), o tratador de acesso negado (403), o 404 da cadeia padrão, o 404 da conta-alvo, o 400 do firewall e os dois `@ExceptionHandler` do `ApiExceptionHandler` (`AuthenticationException` e `AccessDeniedException`, que cobre a `AuthorizationDeniedException` da segurança de método) montam a resposta pelo `AccessErrorResponses`, em `api.error`, e nenhum registra no log. Conta e organização desativadas chegam ao 403 pelo tratador chamado direto pelo filtro.

O firewall padrão (`StrictHttpFirewall`) fica ligado, e a requisição recusada por ele (`;`, `%2F`, `%5C`, `..` ou `//` no caminho) sai 400 no modelo de erro. O conector do Tomcat passa `%2F` e `%5C` sem decodificar, para o firewall recusar com esse corpo em vez da página HTML do Tomcat.

O logger `org.springframework.security` fica em `INFO` no `application.yml`, que vale para todo perfil: em `DEBUG` ele registra o caminho e a query string de cada requisição.

### Cache e revogação

O `CredentialCache` guarda, por `key_id`, só a linha da `resolve_credential` (hash, escopos, estados, expiração) e o instante da carga. Não guarda o segredo apresentado nem o resultado de uma comparação: cada requisição compara de novo, e uma chave com o `key_id` certo e o segredo errado recebe 401 mesmo com a linha em cache.

- Validade de 15 segundos, pelo `Clock` injetado. Uma entrada com instante de carga no futuro, depois de o relógio voltar, também vence.
- Teto de entradas em `okei.iam.credential-cache.max-entries` (padrão 10.000); passando dele, sai a menos usada.
- `key_id` desconhecido ou revogado não entra no cache.

Revogação, conta desativada e organização desativada valem em até 15 segundos depois da carga da linha: revogada aos 1 s, a credencial recebe 401 no máximo aos 16 s. O prazo da plataforma é de 60 segundos. A expiração não depende do cache.

A autenticação não escreve em `api_credential`.

### Nova leitura antes de mudar acesso

O efeito de algumas gravações sobrevive à credencial que as fez: uma credencial emitida, uma conta criada, um destino de webhook. Com o cache, uma chave vazada e já revogada ainda faria uma dessas por até 15 segundos, ou revogaria as chaves boas da organização.

Por isso toda operação que não é de leitura e exige `credentials:manage`, `accounts:manage` ou `webhooks:manage` lê a credencial de novo, sem o cache, na transação da gravação e antes de gravar. A classe sai do escopo exigido pela rota, e a rota nova entra sozinha: o `AccessChangePointcut` escolhe os métodos, e o `AccessChangeInterceptor` abre a transação no escopo do ator, chama o `CredentialRecheck` e só então segue para a idempotência e o método.

| O que o banco mostra | Resposta |
|---|---|
| Credencial revogada ou inexistente, ou prazo acabado pelo `Clock` | o 401 de chave inválida, sem os cabeçalhos de limite |
| Organização ou conta da credencial desativada | 403 |
| Credencial que ainda vale | a operação segue |

Nos dois primeiros casos nada é gravado, e a repetição com `Idempotency-Key` recebe a mesma recusa. A credencial sem o escopo recebe 403 antes, sem ir ao banco. As leituras e as gravações de negócio (`envelopes:write`, `files:write`) continuam com o cache.

Sobra uma corrida, que nada trava: a revogação confirmada depois da nova leitura e antes do fim da transação deixa valer a gravação que já estava em curso. A janela é a duração da transação. Quem revoga uma chave vazada confere depois o que ela criou.

O `WriteRevalidationRuleTest` percorre as rotas registradas no papel `api` e reprova a rota da classe que chega ao método sem a nova leitura, com uma rota registrada fora do proxy como isca. O `CredentialWriteRevalidationIT` revoga a credencial e desativa a conta e a organização no banco, com a linha ainda no cache, também com `Idempotency-Key` e com a credencial de organização agindo numa conta, e procura a chave, o segredo, o hash e o `key_id` no log da recusa.

### Último uso

No papel `api`, cada requisição autenticada é anotada em memória (`LastUsedAccumulator`), com o maior instante do `Clock` por credencial, sem banco e sem espera. Requisição recusada não conta. A cada `okei.iam.last-used.flush-interval` (padrão 5 minutos) e no desligamento ordenado, a instância grava `last_used_at` uma vez por credencial usada, numa transação própria, no escopo da credencial, com o maior entre o instante anotado e o que já está na linha. Por isso duas instâncias não se atrapalham, e a gravação da aplicação nunca faz o valor recuar. A aplicação recusa subir com intervalo menor ou igual a zero ou acima de 15 minutos.

O `last_used_at` é informação de operação, não prova de uso. Quem o faz só avançar é o comando da aplicação, e não o banco: o `app_api` tem `UPDATE` na coluna, e quem o controlasse também poderia deixar de gravar. O registro que serve de prova é o da trilha de auditoria (`docs/dev/audit.md`).

O valor é atrasado:

- a leitura mostra o último uso com atraso de até um intervalo, no máximo 15 minutos pela configuração, e nulo antes da primeira gravação;
- a queda de uma instância sem desligamento ordenado perde o que ela anotou desde a última gravação;
- com a linha presa por outra transação, a gravação não espera: fica para a rodada seguinte, e o atraso cresce um intervalo;
- com a tabela travada, como numa migração, a gravação desiste em 1 segundo e também fica para a rodada seguinte;
- com o banco congelado, esse segundo não vale, porque o pedido de cancelamento também fica sem resposta. A gravação em curso só volta nos 15 segundos do prazo de resposta do pool, e a rodada para na credencial seguinte, que passa até 3 segundos sem conseguir conexão. No pior caso são uns 18 segundos, uma conta sobre os prazos de `docs/dev/prazos-do-banco.md`, sem medida. A requisição não espera a rodada, e o instante que não foi gravado volta ao pendente;
- o desligamento ordenado espera a última gravação por até 5 segundos, depois de o servidor web parar.

O contador `okei.iam.last_used.writes` tem só o rótulo `result`: `written`, `postponed` (a gravação falhou e volta na rodada seguinte) e `missing` (o escopo não enxerga a credencial, o que não deve acontecer e sai também no log, sem identificador).

O `CredentialLastUsedIT` confere no PostgreSQL a precisão do instante, o maior valor entre duas instâncias, a linha presa e o volume; o `CredentialLastUsedApiIT`, a gravação única depois de 100 requisições, a do desligamento e o log das gravações que falham, sem nada que aponte a credencial.

### Log

O filtro, o autenticador, o ponto de entrada e os tratadores não escrevem no log. O `toString()` de `PresentedKey`, `ResolvedCredential`, da entrada do cache e de `RequestActor` não mostra chave, `key_id`, hash nem identificadores. O `ApiKeyLogScanIT` manda a chave por cabeçalho, query string, caminho, corpo e `X-Request-Id`, em respostas 200 a 500 e numa exceção dentro do filtro, e confere que nenhuma linha do log JSON traz a chave, o segredo, o `key_id`, o hash nem o cabeçalho `Authorization`.

### O que ainda não existe

- Criar, listar, rotacionar e revogar credenciais pela API.

## Regras de build

O `ArchitectureTest` tem três regras para o módulo `iam`, cada uma com iscas em `archfixtures`:

- o `iam` tira valor aleatório só do `SecureRandom`: a regra recusa dependência de `Random`, `SplittableRandom`, `ThreadLocalRandom`, `RandomGenerator` e `RandomGeneratorFactory`, a chamada a `Math.random` e o `UuidV7Generator` do `shared`;
- o `iam` não depende da web nem do Spring Security: a regra recusa `org.springframework.web`, `org.springframework.http`, `org.springframework.boot.web`, `org.springframework.security`, `jakarta.servlet`, o Tomcat, o módulo `api` e o `okei-devtools`. O filtro HTTP da autenticação fica fora do `iam` e usa o formato, o gerador e o comparador dele;
- o segredo é comparado só pelo comparador único (regra 12): a regra recusa, no `iam`, comparação de bytes por `Arrays` (`equals`, `compare`, `compareUnsigned`, `mismatch`) e por `ByteBuffer`, inclusive no comparador; `MessageDigest.isEqual` fora do `SecretComparator`; e comparação de texto (`String.equals` e afins, `Objects.equals`) na classe que recorta o texto da chave com `Matcher.group`.

A regra 13 recusa método de controller em `/v1/**` sem `@PreAuthorize("hasAuthority('SCOPE_<escopo>')")`. O `TenantSqlScanTest` recusa a chamada da `resolve_credential` fora do `iam`, nas fontes e nas classes, com isca.

O `iam` é um pacote do `okei-platform`, e o enforcer do `okei-platform` recusa o `okei-devtools` nos escopos `compile` e `runtime`.
