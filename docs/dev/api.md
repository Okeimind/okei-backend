# Contrato da API

O contrato da API de integração está em `docs/api/openapi.yaml`, em OpenAPI 3.1. Ele é escrito à mão e é a fonte do que a API faz: não há gerador de contrato a partir de anotações. Uma rota nova sem mudança no contrato reprova o build, e uma operação documentada sem rota também, a não ser que esteja marcada como planejada.

O contrato tem um único servidor, o caminho relativo `/v1`. Os caminhos das operações são relativos a ele (`/envelopes/{id}`), e o teste compara com a rota completa (`/v1/envelopes/{id}`). Nenhum host, IP ou URL interna entra no contrato.

## Como atualizar o contrato

Ao criar, mudar ou remover uma rota em `/v1`, mude o contrato no mesmo commit. Para cada operação:

1. `operationId` único.
2. `x-scopes` com o escopo de API da operação, igual ao `@PreAuthorize("hasAuthority('SCOPE_<escopo>')")` do método do controller. Os escopos aceitos são `envelopes:read`, `envelopes:write`, `files:write`, `webhooks:manage`, `credentials:manage`, `accounts:manage` e `usage:read`. Operação com `accounts:manage` traz na descrição a frase "Exclusiva da credencial de organização."
3. `x-availability`: `planned` enquanto a operação não tem rota. A mudança que cria a rota tira o marcador (ou troca por `implemented`).
4. O parâmetro `#/components/parameters/RequestId`, no caminho ou na operação, e o cabeçalho `X-Request-Id` (`#/components/headers/RequestId`) em toda resposta, de sucesso e de erro. As respostas de erro reutilizáveis de `components/responses` já trazem o cabeçalho.
5. Todo `POST` aceita `#/components/parameters/IdempotencyKey`, opcional (`required: false`).
6. As respostas `401` (`Unauthorized`) e `403` (`Forbidden`); com variável de caminho, também a `404` (`NotFound`).
7. Corpo de requisição com `additionalProperties: false` em todo objeto, inclusive aninhado e dentro de lista. Com `allOf`, use `unevaluatedProperties: false`.
8. Identificador de recurso se chama `id` no próprio recurso e `<recurso>_id` nas referências, sempre `type: string`. O nome do recurso é o valor de `x-resource` do esquema dele, em snake_case (`envelope`, `webhook_endpoint`).
9. Referência só local, a `#/components/...`. Arquivo à parte e URL remota reprovam o build.
10. Exemplos fictícios: e-mail em `example.com` ou `.test`, telefone com o prefixo `+5500`, nenhum CPF, nenhuma chave de API, segredo, token, senha nem `Authorization` com valor.
11. Conta-alvo: operação de negócio leva `x-target-account: required` e o parâmetro `#/components/parameters/AccountId`; rota da organização (contas, credenciais e uso) fica sem a marca e entra na lista literal `ContractConventions.ORGANIZATION_ROUTES`. Toda operação é uma das duas coisas. A operação marcada tem, no controller, `@RequiresTargetAccount`.
12. Respostas comuns: `429` (`TooManyRequests`) em toda operação; `413` (`PayloadTooLarge`) em toda operação com corpo; `409` (`Conflict`, com `Retry-After`) em todo `POST`.
13. Instante só pelo esquema `Timestamp` (`format: date-time`), nunca `format: date`; exemplo de instante em UTC, com `Z`.
14. Listagem (resposta `...List`) aceita `Limit` e `Cursor` e devolve `next_cursor`.

O link de assinatura (`signing_url`) aparece só em dois esquemas: `CreatedSigner`, na resposta da criação do envelope, e `SigningLinkReissued`, na resposta da reemissão do link. Nenhum outro esquema, parâmetro, exemplo ou descrição de outra operação traz o `signing_url`, e nenhum esquema tem propriedade chamada `token`, `signing_link`, `signing_token` ou `link`. A descrição do lembrete diz que ele não devolve link nem token.

## Convenções do contrato

O início do contrato descreve as convenções, e cada uma tem um componente reutilizável:

| Convenção | Componente | Valor |
|---|---|---|
| Datas e horas | `schemas/Timestamp` | RFC 3339 com offset; o servidor responde em UTC, com `Z` |
| Paginação | `parameters/Limit`, `parameters/Cursor`, `next_cursor` nas listas | `limit` com padrão 20 e máximo 100; cursor opaco; 400 `invalid_cursor`; parâmetro de valor único repetido, 400 `bad_request` com o motivo `duplicate_parameter` |
| Filtros | descrição de `responses/BadRequest` | só os parâmetros declarados; 400 `unknown_parameter`, com o nome em `fields` |
| Idempotência | `parameters/IdempotencyKey`, `responses/Conflict` | opcional; vale 24 h; 409 `idempotency_key_in_use` com `Retry-After`; 422 `idempotency_key_reused` |
| Autenticação | `securitySchemes/bearer`, `responses/Unauthorized` | `Authorization: Bearer`; 401 com `WWW-Authenticate: Bearer` |
| Limite de requisições | `responses/TooManyRequests`, `headers/RetryAfter`, `headers/RateLimit*` | 600 por minuto com rajada de 100, piso de 60; 429 `rate_limited` com `Retry-After`; `X-RateLimit-Limit`, `X-RateLimit-Remaining` e `X-RateLimit-Reset` em toda resposta com credencial resolvida, inclusive 403, 404 e 422 de conta-alvo. O 401, o 413, o 415 e o 400 do filtro do corpo vêm antes do limite, sem os cabeçalhos; o contrato não os declara em nenhum 400, porque a resposta comum é uma só. No 429 os três são opcionais (`required: false`): vêm quando a credencial foi reconhecida, e o 429 das falhas de autenticação e o das rotas públicas só trazem `Retry-After` |
| Conta-alvo | `parameters/AccountId`, `x-target-account` | parâmetro de consulta `account_id` |
| Teto de corpo | `responses/PayloadTooLarge` | 256 KiB; 413 `payload_too_large` antes da autenticação |
| Erros | `schemas/Error`, `x-error-codes` | `fields` com até 20 itens e `fields_truncated` |

O contrato declara esses comportamentos. O limite de requisições está em `docs/dev/rate-limit.md`; o `OpenApiLintTest` confere os três cabeçalhos em toda resposta de operação, salvo o 401 e o 413, e o `OpenApiConformanceTest`, que os nomes, o código `rate_limited` e os valores do contrato são os do código. A paginação e os parâmetros estritos estão em `docs/dev/paginacao.md`.

## Modelo de erro e catálogo de códigos

Toda resposta de erro usa o esquema `Error`: `error.code`, `error.message`, `error.fields[]` com `field` e `reason`, `error.fields_truncated` só quando a lista foi cortada, e `request_id`, igual ao `X-Request-Id`.

O catálogo fica em `x-error-codes`, no esquema `Error`, uma entrada por código, com o status. O código que ainda não existe no servidor leva `reserved`, com o motivo.

| Status | Código |
|---|---|
| 400 | `bad_request`, `invalid_cursor` e `unknown_parameter` |
| 401 | `unauthorized` |
| 403 | `forbidden` |
| 404 | `not_found` |
| 405 | `method_not_allowed`, com `Allow` |
| 406 | `not_acceptable` |
| 409 | `conflict`, `invalid_state_transition`; reservado `idempotency_key_in_use` |
| 413 | `payload_too_large` |
| 415 | `unsupported_media_type` |
| 422 | `validation_failed`; reservado `idempotency_key_reused` |
| 429 | `rate_limited` |
| 500 | `internal_error` |
| 503 | `service_unavailable`, com `Retry-After` quando o banco não responde a tempo |

O `ContractErrorModelTest` confere o catálogo nos dois sentidos: os códigos do código (as constantes do `ErrorCodes`, o `CODE` de toda `DomainException` e a tabela `ErrorResponses.CODES_BY_STATUS`) estão no catálogo, e toda entrada sem `reserved` existe no código. Código novo entra no catálogo no mesmo commit. O teste também manda um conjunto fixo de requisições de erro ao servidor real e valida cada corpo contra o `Error` do contrato, em mundo fechado.

### Recusa do Tomcat e caminho `/error`

O Tomcat recusa algumas requisições antes da cadeia de filtros: caractere de controle ou nome inválido em cabeçalho, cabeçalho ou linha de requisição acima do limite, percent-encoding inválido e caractere de controle no caminho. A `JsonErrorReportValve`, no lugar da válvula de erro do host, responde essas recusas no modelo de erro, com `Content-Type: application/json`, um `X-Request-Id` com UUIDv7 gerado e o mesmo id no corpo, sem HTML, sem nome ou versão do servidor e sem eco do que foi enviado. O Tomcat 11 responde 400 também ao cabeçalho e à linha acima do limite. Falha de TLS e conexão derrubada antes de qualquer byte não têm resposta HTTP.

O `/error` chamado direto pelo cliente responde 404 `not_found` em qualquer método, e não conta como erro de servidor. O `sendError` abaixo de 400 também sai 404. O `sendError(500)` e a exceção lançada num filtro seguem saindo 500 `internal_error`.

## Conta-alvo

A credencial de organização indica a conta em que age pelo parâmetro de consulta `account_id`, e só por ele: cabeçalho, corpo e caminho não indicam conta. O `ApiKeyAuthenticationFilter` lê o parâmetro da query string (`TargetAccountParameter`), sem ler o corpo.

- Conta de outra organização, do outro ambiente ou inexistente: 404, sem distinção. Conta desativada: 403. Credencial de conta que indica outra conta: 404.
- `account_id` repetido, também com o nome codificado: 400 `bad_request` no campo `account_id`, com o motivo `duplicate_parameter`, como o `limit` repetido. A requisição não diz qual conta o cliente quis, e não vale nem a primeira nem a última.
- `account_id` vazio ou fora do formato de identificador: 422 `validation_failed` no campo `account_id`, com o motivo `invalid_format`. As duas recusas vêm depois da autenticação: sem credencial válida, o 401 vem antes.
- Rota da organização (contas, credenciais e uso): a credencial de organização sem `account_id` age no escopo da organização.
- Rota de negócio (`@RequiresTargetAccount` no método ou na classe do controller, `x-target-account: required` no contrato): a credencial de organização sem `account_id` recebe 422 `validation_failed` nomeando `account_id`, com o motivo `required`, pelo `TargetAccountInterceptor`, antes do método e de qualquer acesso a dado.

O `OpenApiLintTest` confere que toda operação é rota da organização ou tem a marca, e o `OpenApiConformanceTest`, que a marca do contrato bate com o `@RequiresTargetAccount` da rota implementada.

## Tetos de corpo e de erros

Os dois tetos ficam na propriedade `okei.api`:

| Propriedade | Padrão | Efeito |
|---|---|---|
| `okei.api.max-request-body` | `256KB` (262.144 bytes) | Corpo acima do teto em toda a `/v1`: 413 `payload_too_large` |
| `okei.api.max-error-fields` | `20` | Itens em `fields`; acima disso, corte e `fields_truncated: true` |

O `RequestBodyLimitFilter` fica na `/v1`, logo depois do filtro de request id e antes da admissão e da cadeia do Spring Security. Ele confere primeiro o tipo do corpo, só pelos cabeçalhos:

| Requisição | Resposta |
|---|---|
| Sem corpo | Segue, com qualquer `Content-Type` |
| Corpo em `GET`, `HEAD` ou `DELETE` | 400 `bad_request` |
| Corpo em outro método, com um só `Content-Type`: `application/json`, sem parâmetro ou com `charset=utf-8` | Segue para o teto |
| Corpo numa operação de envio binário, com um dos tipos dela na lista | Segue |
| Corpo com outro tipo, outro `charset`, outro parâmetro ou sem `Content-Type` | 415 `unsupported_media_type` |

Há corpo quando o `Content-Length` é maior que zero ou há `Transfer-Encoding`. O corpo em pedaços conta mesmo que não traga nenhum byte, porque só a leitura diria isso, e o filtro não lê. Com o formulário e o multipart recusados aqui, o servidor nunca monta parâmetros nem partes a partir do corpo, seja qual for o código do controller.

Depois do mapeamento da rota, o `UndeclaredBodyInterceptor` recusa com 400 a requisição com corpo numa operação que não o declara, isto é, cujo método não tem `@RequestBody` nem `BinaryBody`.

Passado o tipo, vem o teto. Com `Content-Length` acima dele, o filtro responde 413 sem ler nenhum byte do corpo. Sem `Content-Length` (corpo em pedaços), ele lê o corpo em pedaços de 8 KiB, contando, e para no primeiro que passa do teto; dentro do teto, o corpo lido segue na requisição. A resposta é a mesma para qualquer credencial, sem `WWW-Authenticate` e sem nada da requisição além do request id. O `maxPostSize` do Tomcat não serve, porque vale só para formulário. Ficam fora do filtro só as operações de envio binário de `RequestBodyLimitFilter.BINARY_UPLOADS`, cada uma com método, caminho e teto, hoje nenhuma; o `RequestBodyLimitTest` confere essa lista contra o contrato nos dois sentidos. O filtro a lê pelo bean `BinaryUploads`, o mesmo que a subida do papel `api` confere contra as rotas registradas: rota com parâmetro `BinaryBody` fora da lista, ou item da lista sem exatamente uma rota registrada com esse parâmetro, e a aplicação não sobe.

A segunda barreira é o parser: o `StrictJson` cria o parser com `StreamReadConstraints.maxDocumentLength` igual à mesma propriedade, e a recusa dele sai com o mesmo 413.

Toda recusa do filtro sai com `Connection: close`, porque o corpo que ficou sem ler seria tomado pela requisição seguinte da mesma conexão. O 415 precisa que o filtro peça isso; no 400 e no 413 o Tomcat já fecharia. Antes de fechar, o Tomcat tenta descartar até 2 MiB do corpo declarado (`maxSwallowSize`); se o cliente não manda o corpo, a conexão fica aberta até o tempo limite de leitura.

A lista `fields` é cortada num ponto só, o `ErrorResponses` do pacote `api.error`, para todo erro com campos, venha de onde vier. A leitura estrita também para: o `StrictParser` confere cada nome de campo no momento em que o lê, e o `BodyFields` guarda no máximo 21 campos recusados e interrompe a leitura no 21º.

## Operação planejada

`x-availability: planned` marca a operação documentada que ainda não tem rota. O teste de conformidade aceita `planned` sem rota e recusa `planned` com rota; operação sem o marcador e sem rota também é recusada. O teste imprime quantas operações continuam planejadas:

```text
OpenAPI: 36 planned operations out of 36
```

O contrato só é publicado quando não sobra nenhuma operação `planned`.

## Mudança no contrato e changelog

O build compara o contrato e o `docs/api/CHANGELOG.md` da árvore de trabalho, com ou sem commit, com os da versão de referência. A referência é um commit, o da propriedade `okei.contract.baseline-ref`, com `main` como padrão. Se ela não existir no repositório, o teste falha. O commit sem contrato conta como anterior à primeira versão; se o git não consegue ler o commit, o teste também falha. No pull request, o CI passa a branch de destino.

No push para a `main`, a referência é o último commit que o CI comparou e deixou verde. O `scripts/contract-baseline.sh` anda pelos primeiros pais do commit enviado e para no primeiro cuja execução do `ci.yml`, a do push na `main`, terminou em `success` com os jobs `Build, licenças e segredos` e `Referência do contrato` também em `success`. Commit vermelho, cancelado, pulado por `[skip ci]` ou com a execução em andamento não serve, e a busca segue para trás. Assim, a quebra de um push que reprovou continua aparecendo no seguinte.

A busca não passa do commit fixado em `CONTRACT_COMPARED_SINCE`, no `ci.yml`, de onde saiu a mudança que ligou a comparação. Antes dele nada foi comparado; sem nenhum verde depois, ele é a referência. Push forçado na `main` também reprova, porque um commit verde pode ter saído da história e o que só existia nele não seria comparado. Antes de outro push, traga o commit que a mensagem mostra com `git merge` e envie sem forçar. O push seguinte sem esse merge não acusa mais nada.

Se a API do GitHub falha ou responde pela metade, o job reprova e basta rodá-lo de novo. O merge na `main` precisa manter esse commit entre os primeiros pais: se ele sair dali, o job reprova.

Para mudar o contrato:

1. Mude o `docs/api/openapi.yaml`.
2. Ponha uma entrada nova no topo do `docs/api/CHANGELOG.md`, com a data do dia, acima de todas as outras, mesmo que já exista uma com essa data:

   ```markdown
   ## 2026-12-24

   - Adicionado: `getUsage` devolve também o total de páginas.
   - Alterado: `Timestamp` tem outro exemplo.
   ```

3. Rode os testes. Toda mudança pede entrada, inclusive a de descrição e a de exemplo, e a falha diz os nomes que faltam: o `operationId` de cada operação e o nome de cada componente que mudou, ou a seção (`info`, `servers`, `tags`). A operação que só usa um componente alterado não precisa aparecer.

O histórico só cresce. Mudar, apagar ou reordenar uma entrada que a referência já tem reprova o build, e pôr linha nova dentro ou embaixo dela também. Se a `main` ganhou entradas enquanto você trabalhava, a sua vai para cima delas no merge, com a data desse dia.

### Mudança incompatível

O teste olha a mudança do lado de quem já integra. No pedido, o contrato só pode ficar mais frouxo; na resposta, só pode prometer mais.

| Reprova | Passa |
|---|---|
| Operação removida, método, caminho ou caminho-base alterado | Operação nova |
| Campo removido da resposta, ou que deixa de ser obrigatório; tipo, formato ou nulo alterado; valor novo em enum | Campo opcional novo na resposta |
| Campo removido do pedido (o corpo estrito passaria a recusá-lo); campo, parâmetro ou cabeçalho obrigatório novo, ou que passa a obrigatório | Campo ou parâmetro opcional novo |
| Parâmetro removido ou renomeado; valor retirado de enum; restrição mais estreita; `default` alterado | Restrição mais larga no pedido |
| Status de sucesso alterado; cabeçalho de resposta removido; resposta de erro removida | Resposta de erro nova |
| Escopo a mais em `x-scopes` | Escopo a menos |
| Forma de autenticar retirada, credencial pedida em operação pública, ou operação que passa a aceitar pedido sem credencial (`security: []` ou a alternativa `{}`) | Forma de autenticar a mais |
| Alternativa retirada do `oneOf` ou do `anyOf` do pedido; no `oneOf`, a nova que pode casar com o mesmo valor que outra, porque ele seria recusado | Alternativas em outra ordem; alternativa a mais |
| Alternativa a mais ou a menos no `oneOf` ou no `anyOf` da resposta, ou uma que muda | Alternativas da resposta em outra ordem |
| Campo perdido ao passar para dentro de um `allOf` | Os mesmos campos dentro ou fora do `allOf` |
| Extensão `x-` da operação alterada ou retirada | Extensão `x-` nova na operação, menos `x-target-account` |
| Código removido do catálogo de erros, ou com outro status | Código novo |

A operação `planned` conta como as outras, porque o integrador já desenvolve contra ela. Uma diferença que nenhuma regra conhece também reprova; a regra que falta entra no `ContractCompatibility`, com um caso na tabela do teste.

Até a primeira publicação do contrato, a mudança incompatível passa com uma linha `Incompatível` nova, que nomeia a operação ou o componente e traz a data em que o integrador foi avisado:

```markdown
- Incompatível: `Envelope` perde o `signing_order`.
  Aviso ao integrador: 2026-12-24
```

A data do aviso vai da primeira entrada do changelog até a da própria entrada, e nunca fica no futuro. A data de uma entrada pode ser, no máximo, a de amanhã em UTC. Uma entrada mais à frente travaria as seguintes, que não podem ter data menor.

Quem avisa o integrador e escreve essa data é o responsável pelo produto. Quem muda o código para nesse ponto e pede o aviso. Cada linha `Incompatível` leva o seu.

Depois da publicação, a referência passa a ser a versão publicada e essa saída fecha: dentro da `/v1`, mudança incompatível reprova sempre, e só uma nova versão no caminho a admite.

### O que o integrador pode esperar

- Dentro da mesma versão, podem aparecer campo novo na resposta e código novo de erro. O integrador ignora o campo que não conhece e trata o código desconhecido pelo status.
- Não mudam: as rotas, os campos que já existem, os tipos deles, os parâmetros aceitos, os escopos exigidos e os códigos de erro do catálogo.
- O texto de `error.message` e as descrições podem mudar.

### Conteúdo público

O `PublicDocsHygieneTest` recusa, no contrato e no changelog, identificador interno, chave de API, token, e-mail fora de `example.com` e `.test`, IP fora das faixas de documentação, tag HTML, valor em moeda e travessão. Um marcador como `<chave>` só passa dentro de crases. Nome de pessoa ou de empresa e os outros termos da lista proibida não têm conferência no CI, porque a lista não está no repositório: quem os procura é o hook local e a varredura feita antes do push.

## Testes do contrato

| Teste | O que confere |
|---|---|
| `OpenApiConformanceTest` | Meta-esquema do OpenAPI 3.1, referências locais, servidor `/v1`, respostas, variáveis de caminho, `x-scopes`, `x-availability`, `Idempotency-Key` e `X-Request-Id`. Compara, nos dois sentidos, as rotas que o Spring MVC registra com as operações, pelo método e pelo caminho com o nome das variáveis, e o escopo do método do controller com o `x-scopes`. Na operação de listagem, compara o conjunto de parâmetros de consulta do contrato com o que o método declara no `@Listing` e em `@RequestParam`, e os valores de paginação do contrato com as constantes do código. |
| `OpenApiLintTest` | Convenções (datas, paginação, conta-alvo, respostas 409, 413 e 429 e esquema `Error`), nomes de identificador, onde o `signing_url` aparece, propriedades com nome de link ou token, segredo em exemplo, corpo de requisição fechado e conteúdo que não pode ir a um repositório público (identificador de rastreio interno, URL de host real, IP, e-mail e telefone reais, número com formato de CPF e os termos da lista de `OKEI_FORBIDDEN_TERMS_FILE`, quando a variável aponta a lista). |
| `ContractCompatibilityTest` | O contrato contra o da versão de referência, pelo documento com os `$ref` resolvidos; a tabela do que reprova e do que passa, cada caso com um controle; a linha `Incompatível` com e sem o aviso; chave repetida e alias no YAML. |
| `ContractBaselineTest` | A referência é um commit: branch, tag, hash e branch do remoto; a que não existe ou não dá para ler reprova, e o primeiro contrato passa. |
| `ChangelogFormatTest` | O formato do changelog, com uma isca por regra. |
| `ChangelogRuleTest` | Entrada nova com o nome de tudo o que mudou e histórico só de acréscimo. |
| `PublicDocsHygieneTest` | Conteúdo que não pode sair no contrato nem no changelog. |
| `ContractErrorModelTest` | Sondas de erro pelo servidor real contra o esquema `Error`, e o catálogo de códigos contra o código, nos dois sentidos, com iscas. |
| `RequestIdContractTest` | O padrão do `X-Request-Id` no contrato, aplicado por um validador de JSON Schema, e o `RequestId` e o `RequestIdFilter` reais dão o mesmo resultado num corpus fixo: UUID minúsculo, maiúsculo, versões 1, 4 e 7 e o nil são aceitos; ULID, 32 hexadecimais sem hífen, com chaves, com `urn:uuid:`, com espaço no fim, 37 caracteres, vazio, texto livre e valor com cara de chave são trocados. |
| `StrictBodyTest` | Corpo estrito pela aplicação real, descrito abaixo. |
| `StrictJsonNestingTest` | Teto de aninhamento: o parser leva o teto, o corpo no teto é lido numa thread com 512 KiB de pilha (metade da pilha padrão do Linux x86_64) e um nível acima é recusado, em objetos, listas e os dois alternados. |
| `NestingCeilingDocsTest` | O README, este guia e o contrato (bloco de limites do `info` e resposta `BadRequest`) citam o teto do `StrictJson.MAX_NESTING_DEPTH`. |

Cada regra tem uma isca que precisa falhar. As iscas do contrato alteram uma cópia do contrato em memória. As iscas de rota são controllers do pacote `contractbaits`, em `okei-platform/src/test/java/contractbaits/`, fora de `io.github.okeimind`: nem a varredura de componentes da aplicação nem o `ArchitectureTest` as alcançam, e só o contexto à parte do `OpenApiConformanceTest` as registra. Elas cobrem rota sem entrada no contrato, método a mais num caminho documentado, variável de caminho com outro nome, mapeamento curinga (`/v1/.../**` e `{*path}`), rota sem método declarado, operação `planned` com rota, escopo diferente nos dois sentidos, alias por barra final e por extensão (`/v1/envelopes/` e `/v1/envelopes.json` respondem 404 pela aplicação), resposta com campo fora do contrato, listagem com filtro que o contrato não tem, listagem que lê parâmetro por `@RequestParam` fora da declaração e listagem sem `@Listing`, com uma listagem conforme como controle.

### Lista de exceções da conformidade

A lista fica fixa em `RouteConformance.EXCEPTIONS`, com o motivo de cada entrada:

| Rota | Motivo |
|---|---|
| `HEAD /v1/**` | Implícita: o Spring MVC responde `HEAD` em toda rota `GET`, sem mapeamento próprio. Não cobre um `HEAD` declarado à mão. |
| `OPTIONS /v1/**` | Implícita: o Spring MVC responde `OPTIONS` com o `Allow`, sem mapeamento próprio. Não cobre um `OPTIONS` declarado à mão. |
| `/actuator/health/**` | Saúde do actuator, fora de `/v1` e fora do contrato de integração. |
| `/error` | Despacho de erro do contêiner, fora de `/v1`; responde no modelo de erro. |
| `/v1/test/**` | Controller só de teste da autenticação por chave; não entra no jar. |

Qualquer outra rota fora de `/v1` também reprova o teste.

### Resposta contra o contrato

`ContractResponses.problems(contrato, operationId, status, corpo)` valida o corpo de uma resposta real contra o esquema da operação, com um validador de JSON Schema 2020-12. A validação é de mundo fechado: objeto de resposta sem `additionalProperties` nem `unevaluatedProperties` explícito recusa campo que o contrato não declara. O objeto que pode ter campos livres declara `additionalProperties: true`, como o `data` do evento. A mudança que implementa uma rota valida as respostas dela com esse método.

### Meta-esquema sem rede

O meta-esquema do OpenAPI 3.1 fica em `okei-platform/src/test/resources/openapi/oas-3.1/`, copiado de `spec.openapis.org` (OpenAPI Initiative, licença Apache-2.0): `schema-base/2025-11-23`, `schema/2025-11-23`, `dialect/2024-11-10` e `meta/2024-11-10`. O teste mapeia esses endereços para os arquivos locais, e o validador não busca nada na rede.

A leitura do YAML passa primeiro pelo SnakeYAML, que recusa chave repetida e excesso de aliases com os limites padrão, e depois pelo `jackson-dataformat-yaml` (versão do BOM do Spring Boot), que monta a árvore. O contrato não usa alias nenhum: o Jackson o leria como texto, e o que se repete entra por `$ref`. A validação usa o `com.networknt:json-schema-validator`, os dois em escopo `test`.

## Corpo estrito

O conversor JSON das requisições HTTP lê o corpo com regras estritas. O `StrictJsonConfiguration`, em `api.json`, monta o conversor a partir do `JsonMapper` do Spring e o registra depois do que o Spring Boot registra. O `JsonMapper` do contexto e os outros leitores da aplicação, como o do payload de job, não mudam. O corpo estrito vale só para JSON: o enforcer recusa `jackson-dataformat-*` (`tools.jackson.dataformat` e `com.fasterxml.jackson.dataformat`) em `compile` e `runtime` no `okei-platform`, porque com um deles no classpath o Spring registraria um conversor de YAML, XML, CBOR ou Smile sem as regras estritas. Nos testes, o `jackson-dataformat-yaml` lê o contrato e fica em `test`.

| Corpo | Resposta |
|---|---|
| Campo desconhecido, na raiz, aninhado ou dentro de lista | 422 `validation_failed`, um item em `fields` por campo, até 20, na ordem do corpo, com `reason` `unknown_field` e o caminho (`nested.extra`, `items[1].extra`) |
| Campo que o servidor define (`id`, `organization_id`, `account_id`, `environment`, `status`, `created_at`) num corpo que não o declara | Campo desconhecido: 422, e o objeto do controller não recebe o valor |
| Nome repetido no mesmo objeto (`{"a": 1, "a": 2}`) | 422, `reason` `duplicate_field`; não vale nem o primeiro nem o último |
| Nome com outra caixa (`Name` para `name`) | Campo desconhecido |
| Tipo errado: texto onde se espera número ou booleano, número ou booleano onde se espera texto, texto onde se espera objeto, número com fração onde se espera inteiro (sem truncar) e número fora da faixa do tipo | 422, `reason` `invalid_format` |
| `Content-Type` diferente de `application/json`, ou com parâmetro que não seja `charset=utf-8` | 415, antes da autenticação |
| Corpo vazio ou corpo de outra forma (lista onde se espera objeto) | 400 `bad_request` |
| JSON malformado | 400 `bad_request`, a não ser que a leitura chegue antes ao 21º campo recusado (desconhecido, repetido ou de tipo errado), que sai 422 |
| Mais de 20 campos recusados | 422 com os 20 primeiros e `fields_truncated: true`; a leitura para no 21º |
| Corpo acima de 256 KiB | 413 `payload_too_large` |
| Mais de 64 níveis de objeto e lista aninhados | 400 `bad_request`, pelo `maxNestingDepth` do parser (`StrictJson.MAX_NESTING_DEPTH`) |

O nome do campo vem do cliente: ele sai na resposta só com até 64 caracteres de `A-Za-z0-9_.[]-`, e qualquer outro nome sai como `invalid_field_name`. O valor do campo nunca volta na resposta nem vai ao log, e a mensagem das exceções da leitura estrita não traz nome nem valor. As regras valem para corpo lido como objeto (record ou classe), mapa e lista. A chave de um mapa também vem do cliente, e por isso o campo sai com `[]` no lugar dela (`colors[]`, `attrs[].name`), na resposta e no log. Os campos recusados se somam numa resposta só, com uma exceção: um valor fora da lista de um enum encerra a leitura e sai como o único item, sem os outros erros do mesmo corpo. Corpo lido como `JsonNode` fica fora da recusa de campo desconhecido e dá 400, e não 422, para nome repetido; nenhuma rota lê `JsonNode` hoje, e a rota nova recebe o corpo num record.

O `LogPiiScanTest` manda segredo, token e código em campo desconhecido, em nome repetido, em valor de tipo errado, no corpo acima do teto e em cabeçalho que o Tomcat recusa, e confere que nada chega ao log nem volta na resposta.

## Validação de corpo

O `okei-platform` tem o `spring-boot-starter-validation` (Hibernate Validator, versão do BOM do Spring Boot) em escopo `compile`. O DTO do corpo declara as restrições de Bean Validation (`@NotBlank`, `@Size` e as outras) e o parâmetro do controller leva `@Valid` (ou `@Validated`):

```java
record NewEnvelope(@NotBlank String title) {}

@PostMapping("/envelopes")
ResponseEntity<?> create(@Valid @RequestBody NewEnvelope body) { ... }
```

O `@Valid` é obrigatório em todo `@RequestBody`, `@RequestPart` e `@ModelAttribute` de controller: o `ValidRequestBodyRuleTest` recusa o build sem ele. O `@Validated` também vale, direto ou por anotação composta, desde que os grupos dele incluam o `Default` (ou um grupo que o estende); com outro grupo só, as restrições do grupo padrão não rodam. O método de rota não lê o corpo por `HttpEntity` nem `RequestEntity`, que o Spring não valida.

Sem o `@Valid`, ou sem o provedor no classpath, o Spring lê o corpo e não aplica as restrições, e o campo inválido entra sem erro nem aviso.

Sob a `/v1`, o corpo só entra por `@Valid @RequestBody` de um DTO (record ou classe concreta da aplicação), que o leitor estrito lê campo a campo. O mesmo teste recusa:

- parâmetro `InputStream` ou `Reader`;
- `@RequestBody` de `String`, `byte[]`, `Map`, lista, `JsonNode`, `Object` ou outro tipo que não é DTO;
- DTO cujo criador do Jackson recebe o corpo inteiro, e não os campos: `@JsonCreator(mode = DELEGATING)` ou um criador de um argumento que o Jackson trata assim. O corpo da `/v1` é sempre um objeto JSON com campos declarados;
- multipart: `@RequestPart`, com ou sem `@Valid`, e `MultipartFile` ou `Part`, sozinho ou em lista, com anotação ou sem. O arquivo entra pelo `BinaryBody`;
- `@ModelAttribute`, também o implícito, que é o objeto sem anotação nenhuma: a ligação por parâmetros ignora o parâmetro desconhecido, e o filtro não documentado tem de responder 400. A listagem recebe um `PageRequest`;
- `@RequestParam` de `Map` ou `MultiValueMap`, que aceita parâmetro não documentado;
- `BinaryBody` em rota fora da lista de operações binárias. O tipo existe sem comportamento, e a lista de produção está vazia.

Sem anotação de ligação, só passam `PageRequest`, `HttpServletRequest` e `HttpServletResponse`; o tipo novo resolvido por argumento próprio entra na lista fixa do teste.

Nenhum tipo lido do corpo de uma operação da `/v1` (o DTO, os tipos dos campos dele e as superclasses) usa estas anotações do Jackson, e o `StrictBodyAnnotationsRuleTest` recusa o build com elas:

| Anotação | Por que é recusada |
|---|---|
| `@JsonTypeInfo`, `@JsonSubTypes` | Em corpo polimórfico, o campo desconhecido sai como `[].campo`, sem o nome do campo de fora |
| `@JsonIgnoreType`, `@JsonIgnoreProperties` na classe | O 422 mostra o nome Java do campo, e não o do JSON |
| `@JsonUnwrapped` | A leitura estrita não a aceita: os campos de dentro são recusados com `unknown_field` |

A mudança que precisar de um corpo assim corrige antes o caminho do campo no 422 e só depois tira da regra a anotação que usar.

O corpo (`@RequestBody` ou `BinaryBody`) é o último parâmetro ligado à requisição: o Spring lê os argumentos na ordem do método, e o corpo declarado antes seria recusado antes do parâmetro ausente. Depois dele só podem vir `HttpServletRequest` e `HttpServletResponse`. O `PageRequest` vem antes, porque recusa cursor, filtro e `limit` inválidos.

O método `@ModelAttribute` sem rota, num controller ou num `@ControllerAdvice`, roda antes da rota e também não recebe `InputStream`, `Reader`, `HttpEntity` nem `RequestEntity`, em caminho nenhum.

Só o `RequestBodyLimitFilter`, o `BufferedBodyRequest`, o `RequestBodyCapture` e o `StrictJsonHttpMessageConverter` leem o corpo da requisição, por `getInputStream`, `getReader`, `getPart`, `getParts`, pelo `getBody` da mensagem do Spring ou por uma classe dele que embrulha a requisição (`HttpMessageConverter.read`, `ServerRequest.create`, `ContentCachingRequestWrapper`, `MultipartResolver.resolveMultipart`). A lista é fechada e vale para toda classe de produção, para o controller não entregar a requisição a uma classe de apoio que leia o corpo. O `RequestBodyRoutesTest` cobra as mesmas regras das rotas que a aplicação registrou no papel `api`. O que nenhuma das duas vê, como um `getParameter` sobre um formulário, é fechado em execução pelo tipo do corpo.

O `@Valid` do parâmetro valida o objeto do corpo e desce só onde há outro `@Valid`: um record aninhado precisa de `@Valid` no componente (`@Valid Address address`), e o elemento de lista ou de mapa, no tipo do elemento (`List<@Valid Item> items`). Sem isso, as restrições de dentro do aninhado são ignoradas sem aviso.

O corpo que viola uma restrição não chega ao método. A resposta é 422 `validation_failed`, com um item em `fields` por campo inválido, até 20, montada pelo `ValidationFields` em `api.error`. O motivo sai de uma tabela fechada, a do `FieldReasons`, e o nome da restrição nunca aparece na resposta nem no log:

| Restrição | `reason` |
|---|---|
| `@NotNull`, `@NotBlank`, `@NotEmpty` | `required` |
| `@Size` abaixo do mínimo | `too_short` |
| `@Size` acima do máximo | `too_long` |
| `@Min`, `@Max`, `@DecimalMin`, `@DecimalMax`, `@Positive`, `@PositiveOrZero`, `@Negative`, `@NegativeOrZero`, `@Future`, `@FutureOrPresent`, `@Past`, `@PastOrPresent` | `out_of_range` |
| `@Pattern`, `@Email` e qualquer restrição fora da tabela | `invalid_format` |

Texto ou lista vazios dão sempre `required`, também com `@Size(min = 1)` ou `@Pattern`; `too_short` fica para o valor não vazio abaixo do mínimo. A regra própria de uma operação tem motivo próprio: o módulo dono declara um bean `OwnReason` (`OwnReason.of(Anotacao.class, "motivo")`, ou `OwnReason.ofCode` para o código de um `Validator` do Spring) e a operação descreve o motivo no contrato. O `FieldReasonsTest` percorre as restrições dos controllers de produção e reprova o build quando uma delas não está na tabela.

Quando um campo viola mais de uma restrição, sai um item só, com o primeiro motivo nesta ordem: `required`, `too_short`, `too_long`, `out_of_range`, `invalid_format` e, depois deles, os próprios em ordem alfabética. Vale também para o parâmetro com mais de uma violação.

A restrição no valor de retorno de um método de controller é conferida depois que ele roda, e a violação é falha do servidor: sai 500 `internal_error`, sem campos, e o log leva só a operação e o tipo da falha.

Os itens seguem a ordem do esquema, que é a de declaração dos componentes do DTO (na classe com herança, os campos da superclasse vêm antes), com os elementos de uma lista pelo índice. A ordem em que o cliente mandou os campos não conta aqui; ela vale só para as recusas da leitura estrita. Com parâmetro e corpo inválidos juntos, os parâmetros saem primeiro, na ordem em que o método os declara. Isso vale para os dois validados juntos: o parâmetro ausente ou de tipo errado é recusado antes da validação e sai sozinho no 422, sem os itens do corpo. Com dois parâmetros assim, sai só o primeiro da declaração, e o cliente vê o resto na tentativa seguinte. Na listagem é diferente: o `PageRequest` confere o `limit` e os filtros juntos, e a resposta traz todos os que falharam, com o `limit` primeiro e os filtros na ordem do `@Listing`. Isso depende de o método declarar o corpo por último, e o `ValidRequestBodyRuleTest` cobra a ordem. O corte em 20 é feito depois da ordenação, no `ErrorResponses`. O erro do objeto inteiro sai com `field` igual a `body`, no fim.

O nome do campo é o do JSON, pelo `JsonMapper` do contexto (`JsonFieldNames`): o do `@JsonProperty` ou o da regra de nomes do Jackson, nunca o nome Java. O caminho parte da raiz do corpo, com o índice de lista (`items[1].display_name`); a chave de mapa vem do cliente e não volta: o campo sai como `attrs[]`. O campo de um `@JsonUnwrapped` sai como o JSON o traz, no objeto de fora e com o prefixo e o sufixo da anotação. Quando o nome no JSON não é conhecido, sai o do objeto que contém o campo: é o caso de uma propriedade que o Jackson não lê (um `@AssertTrue` num método, um componente com `@JsonIgnore`) e de uma propriedade que só o subtipo tem, numa lista de tipo polimórfico (`shapes[0]`). O parâmetro de consulta, cabeçalho, cookie, matriz ou caminho sai pelo nome da anotação.

O `KeylessFieldValidator`, em `api.error`, toma o lugar do `defaultValidator` do Spring Boot e tira a chave de mapa do caminho no `@Valid` do corpo e na validação de método; no nome padrão do Spring, a chave entraria entre colchetes e, com `]` ou `[` no texto, a leitura do valor rejeitado falharia com uma exceção que traz a chave. O nome também passa pelo `FieldNames`, com o teto de 64 caracteres. A resposta traz o `request_id` e não traz o valor enviado nem a mensagem do provedor, e o valor também não vai ao log. A validação roda depois da leitura estrita: campo desconhecido, nome repetido e tipo errado continuam recusados por ela, antes das restrições. Com `Idempotency-Key`, o corpo inválido recebe o mesmo 422 antes de qualquer acesso ao registro da idempotência.

Regras de formato que dependem do domínio, como e-mail e telefone, ficam nas rotas que as usam.

| Teste | O que confere |
|---|---|
| `BeanValidationContextTest` | Pela `/v1` real, campo em branco e ausente com `required`, dois campos inválidos na mesma resposta, nenhum valor enviado na resposta, o `request_id` igual ao `X-Request-Id`, o método do controller sem chamada e o 422 com `Idempotency-Key`; o nome do `@JsonProperty`, a ordem do esquema com o corpo enviado fora de ordem, o corte em 20 e os parâmetros antes do corpo; chave de mapa com segredo, número com formato de CPF, mais de 64 caracteres e colchetes, pelo `@Valid` e pela validação de método, sai `attrs[]`, sem a chave. Falha quando o provedor sai do classpath. |
| `FieldPathsTest` | Nome do campo pelo validador da aplicação: o do JSON, com `@JsonProperty` ou regra de nomes, aninhado e em lista; chave de mapa fora, índice de lista dentro, erro de um `Validator` do Spring sem violação e o teto de 64 nos dois casos; controle com o adaptador padrão do Spring, que falha com a chave na mensagem. |
| `FieldReasonsTest` | A tabela de restrição para motivo, por lista fixa, com o valor vazio, o motivo próprio, a restrição fora da tabela e um item por campo; a varredura das restrições dos controllers de produção, com iscas em `archfixtures.fieldreasons`. |
| `ValidationGuideTest` | Este guia cita os motivos, o `@JsonProperty` e a ordem do esquema, e não volta a derivar o motivo do nome da restrição. |
| `ValidRequestBodyRuleTest` | `@RequestBody`, `@RequestPart` e `@ModelAttribute` sem `@Valid` ou `@Validated`, `@Validated` com grupos sem o `Default` e corpo por `HttpEntity` ou `RequestEntity`; sob a `/v1`, o corpo fora do DTO, o multipart, o objeto sem anotação e o parâmetro declarado depois do corpo; a leitura do corpo da requisição fora da lista fechada de classes; com iscas em `archfixtures.validbody`; o código de produção e os controllers de teste com corpo validado passam. |
| `StrictBodyAnnotationsRuleTest` | As anotações do Jackson recusadas nos tipos lidos do corpo, uma isca por anotação em `archfixtures.strictbody`; os corpos de produção e os dos controllers de teste passam. |
| `RequestBodyRoutesTest` | As regras do corpo sobre as rotas registradas no papel `api`, com iscas; a lista de operações binárias contra as rotas nos dois sentidos, a mesma lista no filtro e a recusa na subida. |
| `LogPiiScanTest` | O corpo recusado pela validação com um segredo no valor: o segredo não aparece no log nem na resposta. |

## Caminho das rotas

Toda rota de controller começa por um segmento de texto fixo, como `/v1/...` ou `/s/{token}`. As regras da `/v1` comparam o texto do caminho, e `/{segment}/x`, `/{version:v1}/x`, `/v?/x` ou `/*/x` atenderiam um pedido em `/v1/x` sem passar por elas. O `LiteralFirstSegmentRuleTest` lê as anotações, e o `IdempotentPostRoutesTest`, as rotas registradas, com as propriedades resolvidas. Primeiro segmento vindo de propriedade só passa pela lista fixa do primeiro teste, hoje só o `${server.error.path:/error}` do `ContainerErrorController`.

Só método de controller atende uma rota, porque as regras do corpo, da idempotência, do escopo e do caminho partem dele. O `ArchitectureTest` recusa a classe que implementa ou devolve `RouterFunction`, `HandlerFunction`, `HttpRequestHandler` ou o `Controller` antigo do Spring MVC. Na subida do papel `api`, o `ControllerRoutesOnly` confere os mapeamentos registrados: havendo rota funcional, em qualquer caminho, ou outro mapeamento que possa atender a `/v1`, a aplicação não sobe, e a mensagem traz só o nome do mapeamento. O mapeamento de arquivos estáticos do Spring atende `/**`, e por isso fica desligado no papel `api` (`spring.web.resources.add-mappings`).

Um servlet próprio responderia antes do `DispatcherServlet`, também sem passar pelas regras. O `ServletRegistrationRuleTest` recusa a classe da aplicação com `ServletRegistrationBean`, `@WebServlet`, `ServletContextInitializer` ou que implementa `Servlet`, e o método que devolve um desses tipos. Recusa também a criação de qualquer `Servlet`, inclusive de biblioteca, o registro pelo `ServletContext` (`addServlet`, `addJspFile`, `createServlet`) e a API do Tomcat que registra servlet: `Tomcat`, `TomcatWebServer`, `Wrapper` e todo método do `Context` que não seja o `getParent`, usado para trocar as válvulas do host. Por ali um servlet entraria depois da conferência da subida. O registro por reflexão não aparece no bytecode, e a regra não o vê. A lista de exceções é fixa no teste e está vazia. O registro de filtro (`FilterRegistrationBean`) passa. Na subida do papel `api`, o `DispatcherServletOnly` lê os servlets registrados no contêiner: se outro, além do `DispatcherServlet` da aplicação, tiver mapeamento que alcance a `/v1` (`/v1/...`, `/*`, `/` ou por extensão), a aplicação não sobe, e a mensagem traz só o nome dele.

## Comandos

```sh
./mvnw -B -pl okei-platform -am test \
  -Dtest='ContractCompatibilityTest,ContractBaselineTest,ChangelogRuleTest,ChangelogFormatTest,PublicDocsHygieneTest,OpenApiConformanceTest,OpenApiLintTest,ContractErrorModelTest,StrictBodyTest,RequestIdContractTest,TomcatRefusalTest,ErrorEndpointDirectCallTest,RequestBodyLimitTest,RequestBodyLimitFilterTest,RequestContentTypeTest,BinaryUploadRoutesTest,ControllerRoutesOnlyTest,JsonDocumentLimitTest,ErrorFieldsLimitTest,StrictJsonNestingTest,NestingCeilingDocsTest,BeanValidationContextTest,FieldPathsTest,FieldReasonsTest,ValidationGuideTest,ValidRequestBodyRuleTest,StrictBodyAnnotationsRuleTest,RequestBodyRoutesTest,LiteralFirstSegmentRuleTest,ServletRegistrationRuleTest,ApiServletMappingStartupTest,IdempotentPostRoutesTest'
```

Com `OKEI_FORBIDDEN_TERMS_FILE` apontando a lista de termos proibidos, o `OpenApiLintTest` também varre o contrato por ela; sem a variável, esse teste é pulado e a varredura fica com o hook de pre-commit e com `scripts/scan-forbidden-terms.sh`.
