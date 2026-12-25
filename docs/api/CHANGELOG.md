# Mudanças do contrato da API

Este arquivo registra toda mudança de `openapi.yaml`, da mais recente para a mais antiga. Cada entrada tem a data em que a mudança foi registrada e uma linha por mudança, com o tipo (`Adicionado`, `Alterado`, `Removido` ou `Incompatível`) e o nome da operação ou do componente entre crases. Uma linha `Incompatível` traz também a data em que os integradores foram avisados. As entradas antigas não mudam: uma correção entra como entrada nova.

O contrato ainda não foi publicado e pode mudar até lá.

## 2026-12-25

- Adicionado: `Error`: o código `expiry_not_grantable`, do 403 de quem pede
  para outra credencial um prazo maior que o seu.

## 2026-12-25

- Adicionado: `Error`: o código `scope_not_grantable`, do 403 de quem pede para
  outra credencial um escopo que não tem.

## 2026-12-24

- Alterado: `AccountId`, `BadRequest` e `ValidationFailed`: o `account_id`
  repetido recebe 400 `bad_request` com o motivo `duplicate_parameter`, como
  o `limit` repetido. Antes recebia 422.
- Alterado: `TooManyRequests`: os três cabeçalhos `X-RateLimit-*` são
  opcionais no 429 e só vêm quando a credencial foi reconhecida.
- Alterado: `info` diz que falhas de autenticação repetidas recebem 429 com
  `Retry-After` no lugar do 401.

## 2026-12-24

- Alterado: `ValidationFailed`: o `field` é o nome do campo no JSON, os
  motivos das regras de campo são uma lista fechada e os itens seguem a ordem
  do esquema da operação.
- Alterado: `BadRequest`, `UnsupportedMediaType` e `Error`: corpo em operação
  sem corpo recebe 400, e o 415 vale para todo tipo que a operação não aceita.
- Removido: `BadRequest` e `UnsupportedMediaType` não declaram mais os
  cabeçalhos `X-RateLimit-*`, porque essas recusas podem vir antes do limite.
- Alterado: `listEnvelopes` e `getUsage` declaram a paginação antes dos
  filtros, a ordem em que a resposta 422 traz os campos.

## 2026-12-23

- Adicionado: `RateLimitLimit`, `RateLimitRemaining` e `RateLimitReset`,
  os cabeçalhos do limite de requisições por credencial, nas respostas das
  operações. O `info`, o `TooManyRequests` e o `RetryAfter` descrevem o
  limite.

## 2026-12-22

- Alterado: `Limit` e `ValidationFailed` dizem os motivos do 422 da
  paginação e dos filtros.
- Alterado: `Error`: os códigos `invalid_cursor` e `unknown_parameter` deixam
  de ser reservados.
- Alterado: `BadRequest` e `info`: corpo com mais de 64 níveis de objeto e
  lista aninhados recebe 400.

## 2026-12-20

- Adicionado: `info`: o contrato inicial da `/v1`, com 36 operações, de
  `createFile` a `getUsage`, as convenções comuns e o catálogo de códigos do
  `Error`.
