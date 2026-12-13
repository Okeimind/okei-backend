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

O link de assinatura (`signing_url`) aparece só em dois esquemas: `CreatedSigner`, na resposta da criação do envelope, e `SigningLinkReissued`, na resposta da reemissão do link. Nenhum outro esquema, parâmetro, exemplo ou descrição de outra operação traz o `signing_url`, e nenhum esquema tem propriedade chamada `token`, `signing_link`, `signing_token` ou `link`. A descrição do lembrete diz que ele não devolve link nem token.

## Operação planejada

`x-availability: planned` marca a operação documentada que ainda não tem rota. O teste de conformidade aceita `planned` sem rota e recusa `planned` com rota; operação sem o marcador e sem rota também é recusada. O teste imprime quantas operações continuam planejadas:

```text
OpenAPI: 36 planned operations out of 36
```

O contrato só é publicado quando não sobra nenhuma operação `planned`.

## Testes do contrato

| Teste | O que confere |
|---|---|
| `OpenApiConformanceTest` | Meta-esquema do OpenAPI 3.1, referências locais, servidor `/v1`, respostas, variáveis de caminho, `x-scopes`, `x-availability`, `Idempotency-Key` e `X-Request-Id`. Compara, nos dois sentidos, as rotas que o Spring MVC registra com as operações, pelo método e pelo caminho com o nome das variáveis, e o escopo do método do controller com o `x-scopes`. |
| `OpenApiLintTest` | Nomes de identificador, onde o `signing_url` aparece, propriedades com nome de link ou token, segredo em exemplo, corpo de requisição fechado e conteúdo que não pode ir a um repositório público (identificador de rastreio interno, URL de host real, IP, e-mail e telefone reais, número com formato de CPF e os termos da lista de `OKEI_FORBIDDEN_TERMS_FILE`, quando a variável aponta a lista). |
| `RequestIdContractTest` | O padrão do `X-Request-Id` no contrato, aplicado por um validador de JSON Schema, e o `RequestId` e o `RequestIdFilter` reais dão o mesmo resultado num corpus fixo: UUID minúsculo, maiúsculo, versões 1, 4 e 7 e o nil são aceitos; ULID, 32 hexadecimais sem hífen, com chaves, com `urn:uuid:`, com espaço no fim, 37 caracteres, vazio, texto livre e valor com cara de chave são trocados. |
| `StrictBodyTest` | Corpo estrito pela aplicação real, descrito abaixo. |

Cada regra tem uma isca que precisa falhar. As iscas do contrato alteram uma cópia do contrato em memória. As iscas de rota são controllers do pacote `contractbaits`, em `okei-platform/src/test/java/contractbaits/`, fora de `io.github.okeimind`: nem a varredura de componentes da aplicação nem o `ArchitectureTest` as alcançam, e só o contexto à parte do `OpenApiConformanceTest` as registra. Elas cobrem rota sem entrada no contrato, método a mais num caminho documentado, variável de caminho com outro nome, mapeamento curinga (`/v1/.../**` e `{*path}`), rota sem método declarado, operação `planned` com rota, escopo diferente nos dois sentidos, alias por barra final e por extensão (`/v1/envelopes/` e `/v1/envelopes.json` respondem 404 pela aplicação) e resposta com campo fora do contrato.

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

A leitura do YAML usa o `jackson-dataformat-yaml` (versão do BOM do Spring Boot) e a validação usa o `com.networknt:json-schema-validator`, os dois em escopo `test`.

## Corpo estrito

O conversor JSON das requisições HTTP lê o corpo com regras estritas. O `StrictJsonConfiguration`, em `api.json`, monta o conversor a partir do `JsonMapper` do Spring e o registra depois do que o Spring Boot registra. O `JsonMapper` do contexto e os outros leitores da aplicação, como o do payload de job, não mudam. O corpo estrito vale só para JSON: o enforcer recusa `jackson-dataformat-*` (`tools.jackson.dataformat` e `com.fasterxml.jackson.dataformat`) em `compile` e `runtime` no `okei-platform`, porque com um deles no classpath o Spring registraria um conversor de YAML, XML, CBOR ou Smile sem as regras estritas. Nos testes, o `jackson-dataformat-yaml` lê o contrato e fica em `test`.

| Corpo | Resposta |
|---|---|
| Campo desconhecido, na raiz, aninhado ou dentro de lista | 422 `validation_failed`, um item em `fields` por campo, com `reason` `unknown_field` e o caminho (`nested.extra`, `items[1].extra`) |
| Campo que o servidor define (`id`, `organization_id`, `account_id`, `environment`, `status`, `created_at`) num corpo que não o declara | Campo desconhecido: 422, e o objeto do controller não recebe o valor |
| Nome repetido no mesmo objeto (`{"a": 1, "a": 2}`) | 422, `reason` `duplicate_field`; não vale nem o primeiro nem o último |
| Nome com outra caixa (`Name` para `name`) | Campo desconhecido |
| Tipo errado: texto onde se espera número ou booleano, número ou booleano onde se espera texto, texto onde se espera objeto, número com fração onde se espera inteiro (sem truncar) e número fora da faixa do tipo | 422, `reason` `invalid_format` |
| `Content-Type` diferente de `application/json` | 415 |
| Corpo vazio ou corpo de outra forma (lista onde se espera objeto) | 400 `bad_request` |
| JSON malformado | 400 `bad_request`, a não ser que a leitura encontre antes um campo recusado (desconhecido, repetido ou de tipo errado), que sai 422 |

O nome do campo vem do cliente: ele sai na resposta só com até 64 caracteres de `A-Za-z0-9_.[]-`, e qualquer outro nome sai como `invalid_field_name`. O valor do campo nunca volta na resposta nem vai ao log, e a mensagem das exceções da leitura estrita não traz nome nem valor. As regras valem para corpo lido como objeto (record ou classe), mapa e lista. Corpo lido como `JsonNode` fica fora da recusa de campo desconhecido e dá 400, e não 422, para nome repetido; nenhuma rota lê `JsonNode` hoje, e a rota nova recebe o corpo num record.

O `LogPiiScanTest` manda segredo, token e código em campo desconhecido, em nome repetido e em valor de tipo errado, e confere que nada chega ao log.

## Comandos

```sh
./mvnw -B -pl okei-platform -am test \
  -Dtest='OpenApiConformanceTest,OpenApiLintTest,StrictBodyTest,RequestIdContractTest'
```

Com `OKEI_FORBIDDEN_TERMS_FILE` apontando a lista de termos proibidos, o `OpenApiLintTest` também varre o contrato por ela; sem a variável, esse teste é pulado e a varredura fica com o hook de pre-commit e com `scripts/scan-forbidden-terms.sh`.
