# Paginação por cursor e parâmetros de consulta estritos

O pacote `api.paging` pagina as listagens da `/v1` por cursor sobre `(created_at, id)` e recusa todo parâmetro de consulta que a listagem não declara. Ele não lê a hora e não tem rota própria: cada listagem declara o que aceita, e o repositório dela monta o SQL com as peças que o pacote entrega.

## Como uma listagem usa

O método do controller recebe um `PageRequest` anotado com `@Listing`. A anotação declara o recurso, a direção, os filtros e se a operação aceita o `account_id` da conta-alvo. O `PageRequestResolver` lê a query string crua, valida, confere o cursor com o escopo do ator e entrega o `PageRequest`. Nenhuma listagem lê parâmetro por `@RequestParam`.

```java
@GetMapping("/envelopes")
@RequiresTargetAccount
@PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
Page<EnvelopeView> list(
    @AuthenticationPrincipal RequestActor actor,
    @Listing(
            resource = "envelopes",
            acceptsAccountId = true,
            filters = @ListingFilter(name = "external_reference", maxLength = 255))
        PageRequest page) {
  return tenants.call(actor.scope(), status -> envelopes.list(page)).map(EnvelopeView::of);
}
```

O repositório, em `<módulo>.internal` e com `TenantScoped`, monta a consulta com o `PageSql` e devolve as linhas ao `PageRequest`, que corta a página e emite o cursor seguinte:

```java
Page<EnvelopeRow> list(PageRequest page) {
  PageSql sql =
      page.sql("created_at", "id", Map.of("external_reference", "external_reference"));
  List<EnvelopeRow> rows =
      jdbc.query(
          "SELECT ... FROM envelope WHERE " + sql.where()
              + " ORDER BY " + sql.orderBy() + " " + sql.limit(),
          sql.parameters(),
          ROW_MAPPER);
  return page.page(rows, EnvelopeRow::position);
}
```

O `PageSql` exige a coluna de cada filtro declarado, nem mais nem menos. Os nomes de coluna são do código e passam por uma conferência de identificador; o valor de filtro e a posição do cursor vão sempre como parâmetro nomeado, com o prefixo `okei_page_`.

## Tamanho da página

`limit` vai de 1 a 100, com padrão 20 (`Paging.DEFAULT_LIMIT` e `Paging.MAX_LIMIT`). Só dígitos ASCII são aceitos; zeros à esquerda não mudam o número (`0100` vale 100). Fora do intervalo sai 422 `validation_failed` no campo `limit` com o motivo `out_of_range`; vazio, sem valor, com sinal, espaço, fração, hexadecimal ou dígito de outro alfabeto sai com `invalid_format`. O valor nunca é ajustado. A consulta pede `limit + 1` linhas (`PageRequest.fetchSize()`): a linha a mais só diz que há outra página e não entra na resposta.

A resposta é `{"data": [...], "next_cursor": "..."}`, com `next_cursor` nulo na última página. Com exatamente `limit` itens restantes, o cursor já vem nulo, sem uma página vazia depois.

## Ordem

A ordem é total sobre `(created_at, id)`, do mais recente para o mais antigo por padrão (`Direction.NEWEST_FIRST`). A listagem que precisa da ordem crescente declara `Direction.OLDEST_FIRST`, e o contrato descreve a ordem. O `id` desempata instantes iguais com a ordem do PostgreSQL para `uuid`, que compara os 16 bytes sem sinal; a comparação do `UUID` do Java, com sinal, daria outra ordem quando o primeiro ou o nono byte passa de `0x7F`. Por isso a página seguinte vem do banco, pela comparação de linha `(created_at, id) < (:created_at, :id)` (ou `>` na ordem crescente), e nunca de `OFFSET` nem de ordenação no Java.

O instante do cursor tem a precisão de microssegundo da coluna `timestamptz`. `PagePosition` recusa instante com fração abaixo do microssegundo, em vez de truncar.

## Limite conhecido da estabilidade

O `created_at` vem do `Clock` da aplicação antes do `commit`, e duas transações concorrentes podem confirmar em ordem diferente da dos instantes. Quando a página já passou do instante de uma linha, essa linha, confirmada depois, não aparece naquela travessia; aparece na próxima travessia completa. Nenhum item que existia no início da travessia é repetido ou pulado, e item inserido durante a travessia aparece no máximo uma vez. O `PagingAndFiltersTest` registra o caso; ele não é critério de aprovação. Mudar a ordem para uma sequência de confirmação é decisão de arquitetura.

## Cursor

O cursor é opaco, em base64url sem preenchimento, com 76 caracteres:

```
versão (1 byte) | created_at em microssegundos desde a época (8 bytes) | id (16 bytes)
  | HMAC-SHA256(chave, versão | created_at | id | ligação) (32 bytes)
```

Ele não leva nenhum outro dado do recurso. A marca é comparada em tempo constante (`MessageDigest.isEqual`), e o `CursorCodecTest` confere por regra estrutural que nenhuma classe do pacote compara bytes por `Arrays` ou `ByteBuffer`.

A ligação é o SHA-256 do ambiente, do tipo e do id do dono (a conta do escopo `account` ou a organização do escopo `org`), do recurso listado, da direção, dos filtros normalizados (por nome; os valores de filtro repetível em ordem) e das variáveis de caminho da rota (por nome). Na listagem aninhada, como `/webhook-endpoints/{id}/deliveries`, o cursor das entregas de um endpoint não vale nas de outro. Ela não vai no cursor: o servidor a recalcula a cada página com a requisição corrente. O `limit` fica fora, e pode mudar entre páginas. A credencial de organização que age numa conta-alvo tem o dono da conta, igual ao da credencial da própria conta.

Toda recusa do cursor sai com o mesmo 400 `invalid_cursor`, o mesmo texto, os mesmos cabeçalhos e nenhum item em `fields`: adulterado, truncado, com bytes a mais, base64 inválido, com preenchimento `=`, vazio, de versão desconhecida, com mais de 512 caracteres (recusado antes de decodificar), repetido na consulta, de outra chave, de outro dono, de outro ambiente, de outra listagem, de outro valor de filtro, de outra direção ou de outro pai. A resposta e o log não trazem o cursor recebido.

A ligação e a RLS são controles independentes. A ligação impede que o cliente fabrique posição, teste existência pela diferença de resposta ou reaproveite cursor entre listagens e donos. A RLS impede que uma linha de outro tenant apareça, mesmo com um cursor válido apontando para a posição dela. O `PagingTenantIT` prova os dois em separado.

### Chave do HMAC

A chave vem da propriedade `okei.api.paging.cursor-key` (variável `OKEI_API_PAGING_CURSORKEY`), do gerenciador de segredos, e é o texto em UTF-8, com pelo menos 32 bytes. Não há valor padrão nem rotação com identificador: trocar a chave invalida os cursores em andamento, o que é aceitável num cursor de vida curta.

| Situação | Subida |
|---|---|
| Propriedade com menos de 32 bytes | Recusada |
| Ausente ou em branco, fora do modo local | Recusada |
| Ausente, no modo local (perfil `local` ou `test` com `okei.environment` igual) | Sobe com uma chave nova de `SecureRandom`, gerada a cada subida |
| Igual à chave do balde do limite de requisições | Recusada, nomeando as duas propriedades |

A paginação, como toda a `/v1`, existe só no papel `api` (`PagingConfiguration` com `@Profile("api")`), e só ele lê a chave; nos papéis `worker`, `seal` e `validator` a `/v1` responde 404 pela cadeia padrão. A mensagem de recusa nomeia a propriedade e nunca traz o valor. A regra fica em `HmacKeys`, na raiz do módulo `api`. A lista `HmacKeys.PROPERTIES` é fechada, com a chave do cursor e a do balde do limite de requisições (`okei.api.rate-limit.bucket-key`): o `resolve` recusa a propriedade que não estiver nela, e duas propriedades da lista com a mesma chave recusam a subida.

## Parâmetros de consulta estritos

A query string é lida crua, sem `getParameter`, e cada nome e cada valor são decodificados uma vez: `%6Cimit` vale `limit`, e `%256Cimit` é o nome literal `%6Cimit`. O `+` vale espaço. Percent-encoding inválido ou UTF-8 inválido deixam o nome desconhecido ou o valor inválido, sem trocar byte por outro caractere. A comparação de nome é exata, com caixa.

As recusas seguem esta ordem:

| Situação | Resposta |
|---|---|
| Nome que a listagem não declara, inclusive outra caixa (`Limit`), sufixo (`limit.x`, `limit[]`), nome vazio (`?=x`) e nome sem valor | 400 `unknown_parameter`, um item por nome desconhecido, os 10 primeiros, com o motivo `unknown_parameter`; nada é ignorado |
| `cursor` repetido | 400 `invalid_cursor` |
| Outro parâmetro de valor único repetido (`limit=1&limit=2`), inclusive com o nome codificado | 400 `bad_request`, um item por nome, com o motivo `duplicate_parameter`; não vale nem o primeiro nem o último |
| `limit` ou filtro com valor inválido | 422 `validation_failed`, um item por parâmetro |
| Cursor que não confere | 400 `invalid_cursor` |

O nome do parâmetro vem do cliente e só entra na resposta com até 64 caracteres de `A-Za-z0-9_.[]-`; qualquer outro nome (marcação, quebra de linha, controle, unicode, mais de 64 caracteres) sai como `invalid_parameter_name`. O valor de um parâmetro nunca entra na resposta, no log nem em métrica.

O `account_id` é da autenticação, que o lê e confere antes da listagem; a paginação não o recusa nem o lê. O `acceptsAccountId` da anotação só põe o nome no conjunto comparado com o contrato.

## Filtros

Cada filtro declara nome, tipo, tamanho máximo e se aceita repetição. O tipo `TEXT` é igualdade exata no banco, com o valor ligado como parâmetro: sem `LIKE`, sem expressão regular, sem busca parcial e sem mudar caixa, acento ou espaço. `%`, `_`, `\`, aspas e `' OR '1'='1` casam só com a linha que tem exatamente esse texto, e o `PagingKeysetIT` confere isso no banco. Valor que não existe devolve 200 com lista vazia e `next_cursor` nulo.

Valor vazio, com codificação inválida ou com o caractere nulo sai 422 com o motivo `invalid_format`: a coluna `text` do PostgreSQL não guarda o caractere nulo, e o valor nunca chega ao banco. Acima do tamanho máximo, contado em pontos de código, sai 422 com o motivo `too_long`. O filtro repetível vira `coluna IN (:valores)`.

## O que cada listagem precisa fazer

1. Declarar a listagem com `@Listing` no parâmetro `PageRequest`, com o recurso, a direção, os filtros e o `acceptsAccountId` da operação, e tirar `x-availability: planned` do contrato. O recurso é único entre as listagens: a aplicação não sobe com dois `@Listing` do mesmo recurso (`ListingResources`), porque o recurso entra na ligação do cursor. O `OpenApiConformanceTest` compara o conjunto de parâmetros de consulta da operação de listagem com o que o método declara (a anotação e qualquer `@RequestParam`); listagem sem `@Listing` ou com parâmetro fora do contrato falha o build.
2. Pôr o repositório em `<módulo>.internal`, implementando `TenantScoped`, e montar o SQL só com o `PageSql`. O `PagingNoOffsetTest` varre o pacote da paginação e toda classe de produção que usa `PageSql` ou `PageRequest` atrás de `OFFSET` e de `skip`.
3. Criar o índice da tabela pelo padrão de `docs/dev/tenant-isolation.md`, `(organization_id, ..., created_at, id)`, e conferir o plano de uma página funda.
4. Descrever no contrato a ordem e o tamanho máximo de cada filtro. Os motivos `out_of_range`, `invalid_format` e `too_long` já estão no parâmetro `Limit` e na resposta `ValidationFailed`.

## Testes

| Teste | O que confere |
|---|---|
| `PagingAndFiltersTest` | `limit` ausente, nas fronteiras 1, 100 e 101, `0100`, fora do intervalo e em todo formato recusado, repetido; filtro no tamanho máximo e acima; travessia de 250 itens em páginas de 100, 100 itens com o mesmo instante em páginas de 1, 7 e 100, ids nas fronteiras de sinal, inserções entre as páginas, última página com `limit` e `limit + 1`, troca de `limit` e ordem crescente, numa fonte em memória com a ordem do banco; o limite conhecido da estabilidade. |
| `CursorCodecTest` | Cada bit de cada byte invertido, truncado, com bytes a mais, base64 inválido, preenchimento, vazio, versão desconhecida assinada com a chave certa, mais de 512 caracteres sem chegar ao decodificador, outra chave, outra ligação e outro pai na listagem aninhada; comparação só por `MessageDigest.isEqual`; pelo servidor, a mesma resposta byte a byte, sem eco no log, para todo cursor inválido e para o de outra conta, outra organização, outro ambiente, outra listagem, outro filtro e outra direção. |
| `StrictQueryParametersTest` | Pelo servidor, com a query string crua: nome desconhecido, outra caixa, sufixo, vazio, sem valor, codificado uma e duas vezes, junto de um conhecido, fora do alfabeto, com 64 e 65 caracteres, os 10 primeiros; repetido; ordem das recusas; nenhum valor na resposta nem no log. |
| `PagingNoOffsetTest` | Sem `OFFSET` nem `skip` no fonte, nas constantes das classes e nas chamadas, com isca. |
| `ListingResourcesTest` | Dois `@Listing` com o mesmo recurso recusam a subida da aplicação; recursos distintos passam. |
| `CursorKeyConfigTest` | A subida sem a chave, em branco ou com 31 bytes é recusada no perfil `api` fora do modo local, sem o valor na mensagem; com 32 bytes sobe; o modo local gera a chave; duas chaves iguais são recusadas. Os papéis sem a `/v1` ficam no `ApiRoleRegistrationTest`. |
| `PagingKeysetIT` | No PostgreSQL 18, como `app_api`: linhas a 1 µs e com o mesmo instante, ids nas fronteiras de sinal e do `UuidV7Generator` em duas travessias, filtro exato com curingas, injeção, caixa, espaço e acento decomposto, e a tabela de tenant; imprime o plano de uma página funda sobre 10.000 linhas. |
| `PagingTenantIT` | Pelo servidor e pelas credenciais reais: a conta percorre só as próprias linhas, a organização vê as das suas contas e de nenhuma outra; cursor da conta irmã, de outra organização e do outro ambiente recebe o 400 do cursor adulterado; cursor válido com a posição de uma linha da irmã só mostra linhas da conta. |

A varredura de log do `LogPiiScanTest` manda cursor com cara de token e parâmetro e filtro com cara de CPF em respostas 200, 400 e 422.

```sh
./mvnw -B -pl okei-platform -am test \
  -Dtest='PagingAndFiltersTest,CursorCodecTest,CursorKeyConfigTest,StrictQueryParametersTest,PagingNoOffsetTest,ListingResourcesTest,OpenApiConformanceTest,ArchitectureTest,LogPiiScanTest'
./mvnw -B -pl okei-platform -am verify -Dit.test='PagingKeysetIT,PagingTenantIT'
```
