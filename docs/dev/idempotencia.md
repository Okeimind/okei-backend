# Idempotência dos POST

O módulo `idempotency` faz o `POST` repetido com a mesma `Idempotency-Key` produzir no máximo um efeito. O registro da chave e o efeito entram na mesma transação, com o escopo de tenant do ator da requisição. A tabela `idempotency_record` está descrita em `docs/dev/tenant-isolation.md`.

## Como uma rota usa

O método do controller recebe `@Idempotent(resource = "<tipo>")`, devolve `ResponseEntity<?>` com status 2xx e corpo que implementa `IdempotentResource` (o `id()` do recurso) e faz o trabalho de banco pelo `TenantContext` com o escopo do ator, `actor.scope()`. O `TenantContext` entra na transação que a idempotência abriu, com o mesmo escopo. Para cada tipo de recurso existe um bean `ReplayReader`, que lê o recurso pelo id na repetição.

```java
@PostMapping("/envelopes")
@PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
@Idempotent(resource = "envelope")
ResponseEntity<?> create(@AuthenticationPrincipal RequestActor actor, @Valid @RequestBody NewEnvelope body) {
  EnvelopeCreated created = tenants.call(actor.scope(), status -> envelopes.create(body));
  return ResponseEntity.status(HttpStatus.CREATED).body(created);
}
```

O interceptor é um `Advisor` com a menor precedência. Ele roda depois da autenticação, da conferência do escopo de API (`@PreAuthorize`) e da leitura do corpo, imediatamente antes do método. Uma credencial sem o escopo da rota recebe 403 antes de qualquer consulta ao registro, e por isso não consegue ler um recurso pela repetição.

## Regra do POST

Todo método de controller que aceita `POST` sob `/v1/**` declara se aceita a chave. A rota que cria recurso ou tem efeito colateral leva `@Idempotent`. A chave continua opcional em cada requisição: a anotação declara que a rota a aceita, e a regra prende essa declaração, sem exigir o cabeçalho.

O `POST` sem efeito colateral, que não grava nada que a repetição possa duplicar, leva `@IdempotencyExempt` com o motivo em texto, e o método entra na lista `EXEMPT_POSTS` do `IdempotentPostRuleTest`, com o mesmo motivo, no mesmo commit. Na rota isenta o cabeçalho é ignorado.

```java
@PostMapping("/envelopes/preview")
@PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
@IdempotencyExempt(reason = "Calcula a prévia e não grava nada.")
Preview preview(@Valid @RequestBody NewEnvelope body) { ... }
```

O `IdempotentPostRuleTest` recusa o build quando o método aceita `POST` sob `/v1/**` sem nenhuma das duas anotações, com as duas juntas, com a isenção sem motivo (vazio ou só espaços), com a isenção fora da lista ou com motivo diferente do da lista. O mapeamento é lido como o Spring o lê, pela anotação mesclada: aceita `POST` o método com `@PostMapping` ou `@PostExchange`, com `@RequestMapping` ou `@HttpExchange` que declara `POST` no método ou na classe (os métodos da classe e os do método se somam, e `GET` no método com `POST` na classe aceita os dois) e com `@RequestMapping` ou `@HttpExchange` sem método nenhum, que o Spring liga a todos os métodos. Vale também pela anotação composta em qualquer profundidade, com o caminho num atributo de outro nome, e pelo estereótipo de classe com o `@RequestMapping("/v1/...")` embutido. O caminho é o da classe somado ao do método. A regra roda sobre o código de produção e sobre as iscas de `archfixtures.idempotentpost`, e o endpoint de teste desta página passa por ela.

O `IdempotentPostRoutesTest` é a segunda barreira: sobe a aplicação no papel `api`, o único que registra a `/v1`, e percorre as rotas que o Spring MVC registrou, com os métodos e os caminhos já combinados, e cobra a mesma declaração de toda rota que aceita `POST` sob `/v1/**`. Num segundo contexto, com as iscas registradas como controllers, ele precisa achar exatamente as mesmas violações que a regra acha. Rota registrada por `RouterFunction` não tem método anotado e fica fora das duas. Uma rota de controle, `GET` e só do papel `api`, precisa aparecer na lista: sem o papel, a lista de rotas da `/v1` viria vazia e a checagem passaria sem conferir nada.

As duas comparam o texto do caminho com `/v1`, e por isso toda rota começa por um segmento de texto fixo: o `LiteralFirstSegmentRuleTest` recusa `/{segment}/x` e os outros caminhos variáveis nas anotações, e o `IdempotentPostRoutesTest`, nas rotas registradas.

## Fluxo

1. Método diferente de `POST`: segue sem idempotência. `GET`, `PUT` e `DELETE` ignoram o cabeçalho, mesmo malformado.
2. Sem o cabeçalho: segue sem idempotência, sem consultar nem gravar o registro e sem trava. Dois pedidos iguais sem chave criam dois recursos. A ausência não é erro.
3. Cabeçalho malformado: 422 `validation_failed` no campo `Idempotency-Key`, antes de qualquer acesso ao banco.
4. Sem ator autenticado: falha fechado, com 500, sem acesso ao banco.
5. Com a chave: o dono vem do ator. A transação abre com o escopo do ator e, nesta ordem, tenta a trava consultiva, lê o registro e decide:

| Situação | Resposta |
|---|---|
| Trava ocupada por outra requisição com a mesma chave | 409 `idempotency_key_in_use`, `Retry-After: 1`, sem esperar |
| Registro válido com o mesmo hash do pedido | Repetição: status gravado e o recurso lido de novo |
| Registro válido com outro hash | 422 `idempotency_key_reused`, sem efeito |
| Registro válido, recurso apagado ou fora do escopo do ator | 409 `idempotency_resource_unavailable`, sem recriar; o corpo e os cabeçalhos são os mesmos nos dois casos, salvo o `request_id` |
| Registro vencido | Apagado; o pedido roda como novo |
| Sem registro | O método roda, e o registro é gravado antes do commit |

Toda exceção depois da trava desfaz o efeito e o registro juntos: exceção do método, exceção num gancho antes do commit e falha do próprio commit. Não existe estado "processando" gravado, e a repetição seguinte roda o método de novo.

Os erros seguem o modelo de erro da API, com `request_id`, e não trazem dado do recurso, da outra requisição nem a chave.

## Chave

O cabeçalho aceita de 1 a 255 caracteres imprimíveis do ASCII (de `0x20` a `0x7E`), sem espaço no começo nem no fim. Vazio, longo demais, com caractere de controle ou fora do ASCII sai com `reason` `invalid_format`; o cabeçalho repetido sai com `duplicate_field`, sem valer o primeiro nem o último. O Tomcat recusa antes da aplicação, com 400, a linha de cabeçalho com caractere de controle que não seja a tabulação. O Tomcat lê o cabeçalho como ISO-8859-1; o caractere cujo UTF-8 traz byte de `0x80` a `0x9F`, como o emoji e o euro, vira controle C1 e é recusado pelo firewall do Spring Security quando o interceptor lê o valor, e a resposta é a mesma 422 `invalid_format`, sem eco do valor e sem log de erro.

A chave nunca vai a log, métrica nem resposta, e o `toString()` dela não mostra o valor. O banco guarda só o SHA-256 da chave.

O dono da chave é a credencial autenticada, nunca um valor do pedido: a conta, para a credencial de conta; a organização, para a credencial de organização, também quando ela age numa conta-alvo. Nesse caso a conta-alvo vem no parâmetro de consulta `account_id`, que entra no hash do pedido. A mesma chave com outra conta-alvo é outro pedido e recebe 422.

A unicidade da chave é por ambiente, dono, método, modelo da rota e chave. A mesma chave em outra conta, em outra organização, em outro ambiente, em outra rota ou em outro método não colide.

## Hash do pedido

`request_sha256` é o SHA-256 de um prefixo fixo de domínio e, cada parte precedida do tamanho, do método, do modelo da rota, das variáveis de caminho (nome e valor, em ordem de nome), da consulta decodificada e ordenada por nome e valor, com as repetições, e do corpo.

O corpo é lido uma vez, antes do conversor, e guardado só num atributo da requisição. O corpo JSON vira uma árvore e é escrito de novo com as propriedades em ordem e sem espaços: a ordem dos campos e os espaços não mudam o hash. Número com fração é lido como decimal exato, então `1` e `1.0` são pedidos diferentes e recebem 422, que é o lado seguro. Corpo que não é JSON entra como veio. Corpo ausente e corpo vazio são iguais.

## Trava

A trava é `pg_try_advisory_xact_lock`, de transação e sem espera. A chave dela é o SHA-256 de um prefixo fixo de domínio, do ambiente, do tipo e do id do dono, do método, do modelo da rota e da chave, truncado nos primeiros 64 bits. A trava sai sozinha no commit ou no rollback, e nenhuma fica presa na conexão devolvida ao pool. A trava de sessão, a que espera e a compartilhada são proibidas, e o `TenantSqlScanTest` as procura nas fontes, nas classes e nos recursos SQL.

Duas chaves diferentes podem cair na mesma trava. A colisão só faz uma receber 409 enquanto a outra roda; a consulta e o índice usam a chave inteira, e o resultado de uma nunca vai para a outra.

O índice único é a segunda barreira. Se a gravação do registro for recusada com `23505`, a transação volta a um savepoint e lê de novo: com o mesmo hash, a resposta é 409 `idempotency_key_in_use`, e a repetição devolve o recurso de quem gravou primeiro; com outro hash, ou com o registro fora do escopo (a mesma chave da organização usada antes com outra conta-alvo), a resposta é 422. Nos dois casos a exceção desfaz o efeito da requisição.

## Validade

O registro vale 24 horas pelo `Clock` da aplicação: `expires_at = created_at + 24 h`, fixado também num `CHECK` da tabela, e mudar o prazo exige migração. Uma repetição aos 23 h 59 min repete o resultado; aos 24 h o registro vencido é apagado e substituído na mesma transação, sob a trava, e o pedido cria um recurso novo. Registro vencido nunca é devolvido. A limpeza em lote dos vencidos é de um job do worker.

Um registro vencido gravado pela organização em outra conta-alvo não é visível no escopo da conta atual e não pode ser apagado por ela: até a limpeza, a mesma chave com a nova conta-alvo recebe 422.

## O que a repetição reproduz

A repetição devolve o status gravado e o recurso lido de novo pelo `ReplayReader`, no escopo do ator, sob a RLS. O registro não guarda corpo de requisição nem de resposta. Segredo de exibição única não volta: o `ReplayReader` lê o que está no banco, e o banco guarda só o hash desses segredos.

As rotas que usarem a anotação tratam o segredo assim:

- criação de credencial e rotação: a resposta da repetição não traz o segredo; quem o perdeu faz uma nova rotação;
- criação de envelope e reenvio: a resposta da repetição não traz a URL de assinatura; quem a perdeu pede a reemissão do link;
- criação de conta: a resposta da repetição não traz a credencial inicial.

## Testes

| Teste | O que confere |
|---|---|
| `IdempotencyKeyParsingTest` | Formato do cabeçalho, valores repetidos e o valor fora da mensagem, do campo e do `toString()`. |
| `RequestFingerprintTest` | Forma canônica do corpo, partes do hash do pedido e partes da chave da trava. |
| `IdempotentPostRuleTest` | A regra do `POST` com as iscas, a lista de isentos contra o código de produção e o endpoint de teste. |
| `IdempotentPostRoutesTest` | As rotas registradas pela aplicação no papel `api`, e as iscas registradas como controllers, contra a mesma declaração; a rota de controle do papel `api` na lista; o primeiro segmento de toda rota registrada. |
| `IdempotencyConcurrencyIT` | Quatro `POST` simultâneos com a primeira requisição retida por uma trava de teste, 20 rodadas de 16 requisições, a mesma chave em outro tenant, rota e método, a colisão da trava e o caminho sem trava, em que o índice responde. |
| `IdempotencyAttackIT` | Pool de uma conexão: corpo, caminho e consulta diferentes, segredo de exibição única e dado pessoal fora do registro, recurso apagado ou invisível, falha depois da gravação e no commit, validade, cabeçalho malformado antes do banco, métodos sem idempotência, dono vindo só do ator, pedido sem ator, escopo de API antes da repetição, `POST` sem chave sem registro e sem trava, travas que sobram na conexão, varredura do log e ataques por SQL direto como `app_api`. |
| `SchemaConstraintsIT`, `RlsCatalogIT` | Colunas, índices, `CHECK`, estatística, política e grants da tabela. |
| `TenantSqlScanTest` | Só a trava de transação sem espera no código e nos recursos SQL, com iscas. |

O endpoint dos testes fica em fonte de teste, sob `/v1/test/idempotency`, e não entra no jar.
