# Limite de requisições

O pacote `api.ratelimit` limita as requisições da `/v1` por credencial, com um balde de fichas do Bucket4j (8.23.0, `bucket4j_jdk17-postgresql`, Apache-2.0) e o estado na tabela `rate_limit_bucket` do PostgreSQL, compartilhada por todas as instâncias do papel `api`.

## Balde por credencial

Cada credencial tem um balde de 100 fichas, que se reabastece aos poucos a 600 por minuto: uma ficha a cada 100 ms, e o balde vazio volta cheio em 10 s. As 100 primeiras requisições passam de uma vez (a rajada); depois disso, passa uma a cada 100 ms.

- Toda requisição autenticada e autorizada em `/v1/**` consome uma ficha, inclusive a que termina em 4xx ou 5xx e a que tem a transação do negócio desfeita.
- A requisição recusada com 429 não consome outra ficha.
- O balde é da credencial, separado por ambiente: outra credencial da mesma conta, da mesma organização ou de outra organização, e a chave `ak_test_` ao lado da `ak_live_`, têm cada uma o seu.
- Nenhum balde é por IP. Trocar o endereço de origem ou o `X-Forwarded-For` não muda o balde da credencial.
- A credencial de organização tem um balde só, qualquer que seja a conta-alvo.

O limitador roda na cadeia da `/v1/**`, depois do `AuthorizationFilter` (`RateLimitFilter`): a requisição sem credencial válida recebe o 401 antes dele, e a requisição limitada não chega ao controller, não abre transação de negócio e não grava registro de idempotência. A ordem na requisição é `RequestIdValve`, `RequestIdFilter`, teto de corpo, cadeia de segurança (resolução da credencial), limite e controller. O 401, o 413, o 403 de organização ou conta desativada e as recusas da conta-alvo escritas pelo filtro de chave (404 e 422 de `account_id`) saem antes do limite e não consomem ficha.

## Política

A `RateLimitPolicy` tem o limite por minuto e a rajada. O padrão é 600 por minuto com rajada de 100. Nenhuma política fica abaixo de 60 por minuto, a rajada fica entre 1 e o limite por minuto, e a construção recusa o resto.

O `RateLimitPolicyResolver` lê os valores de uma `RateLimitPolicySource`. Valor que a política recusa vira o padrão e incrementa o contador `okei.ratelimit.invalid_policy`, sem rótulo. Por ora a fonte devolve sempre o padrão; o valor por conta, gravado e editável, entra com a coluna em `account`. A política faz parte da chave do balde: uma política nova começa num balde cheio.

## Respostas e cabeçalhos

Toda resposta que passou pelo limitador, de sucesso ou de erro, traz os três cabeçalhos do contrato, calculados depois do consumo:

| Cabeçalho | Valor |
|---|---|
| `X-RateLimit-Limit` | Requisições por minuto da política (600) |
| `X-RateLimit-Remaining` | Fichas no balde depois desta requisição |
| `X-RateLimit-Reset` | Segundos, arredondados para cima, até o balde voltar a ter ficha; 0 quando ainda tem |

Sem ficha, a resposta é 429 no modelo de erro, com `request_id`, o código `rate_limited`, os três cabeçalhos e `Retry-After`: segundos inteiros, arredondados para cima, entre 1 e a janela completa do balde (o tempo para ele encher do zero, 10 s no padrão e nunca acima de 60 s). Valor absurdo vindo do armazenamento fica nesse teto. O 429 é montado por `AccessErrorResponses.domain`, o mesmo montador que o `ApiExceptionHandler` usa para toda `DomainException`, e os cabeçalhos saem só de `RateLimitHeaders`.

## Falha aberta

O limitador falha aberto. Com o armazenamento fora do ar, com a tabela ausente, sem privilégio ou com a consulta acima do tempo máximo, a requisição segue sem limite e sem os cabeçalhos, nunca vira 500 nem 429, incrementa `okei.ratelimit.store_failure` (rótulos `bucket`, a classe do balde, e `result`: `error`, `timeout`, `rejected` ou `interrupted`) e registra a linha `ratelimit_store_unavailable bucket=credential result=<resultado>`. A linha não traz exceção, identificador nem endereço: a mensagem de um erro do banco pode trazer o valor da chave. O alerta sobre o sinal fica com a operação.

O motivo: o estado fica no mesmo PostgreSQL do negócio, e nenhum segredo depende do limitador para resistir a força bruta. O limitador protege capacidade e custo, e a perda temporária fica visível pela métrica e pelo sinal.

Cada consulta roda numa thread do limitador, com conexão e transação próprias, tiradas do pool da aplicação fora de qualquer transação do negócio e sem contexto de tenant. A requisição espera no máximo `okei.api.rate-limit.store-timeout` (padrão 200 ms); passado o prazo, a consulta é interrompida. O mesmo prazo vai ao Bucket4j como tempo máximo do consumo inteiro: ele confere o prazo entre os comandos e passa o que resta a cada um pelo `setQueryTimeout` do JDBC, que o driver cumpre cancelando o comando no servidor. Esse tempo conta em segundos inteiros, com no mínimo 1 s, e assim a consulta presa numa trava ou num banco lento termina em até cerca de 1 s e devolve a conexão ao pool, enquanto a requisição já seguiu sem limite depois dos 200 ms. O limitador não muda nenhuma configuração da sessão do PostgreSQL, que é reservada à `tenancy` (`TenantSqlScanTest`). Com o pool do negócio reduzido a uma conexão, requisições simultâneas terminam sem impasse, porque o limitador nunca segura uma conexão enquanto o negócio espera outra.

Na montagem, o repositório roda uma vez em memória o comando de consumo do Bucket4j, para a carga das classes acontecer na subida e não pesar na primeira consulta.

## Estado e chave do balde

A `V17__rate_limit_bucket.sql` cria `public.rate_limit_bucket`:

| Coluna | Conteúdo |
|---|---|
| `key_hmac` | Chave do balde, 32 bytes, sem estatística do planejador |
| `state` | Estado serializado pelo Bucket4j; nulo entre a criação da linha e a primeira gravação |
| `expires_at` | Instante, pelo `Clock` da aplicação, em que o balde volta cheio; a linha vencida equivale a um balde novo |

A tabela não tem tenant nem RLS, e só o `app_api` tem `SELECT`, `INSERT`, `UPDATE` e `DELETE` nela; `app_worker`, `app_seal` e `app_validator` não têm acesso. A limpeza em lote das linhas vencidas fica para um job do worker. O repositório (`api.internal.ratelimit.BucketStateRepository`) está na lista de exceções da regra de repositórios sem tenant do `ArchitectureTest`.

A chave do balde é o HMAC-SHA256, com a chave de `okei.api.rate-limit.bucket-key`, da classe do balde, do ambiente, do identificador da credencial e da política. O identificador da credencial e o IP nunca vão em claro para a tabela: o espaço de IPv4 é pequeno, e um SHA-256 sem chave se inverte por varredura.

A propriedade segue as regras do `HmacKeys`, as mesmas da chave do cursor (`docs/dev/paginacao.md`):

| Situação | Subida |
|---|---|
| Texto com menos de 32 bytes em UTF-8 | Recusada |
| Ausente ou em branco, fora do modo local | Recusada |
| Igual à chave do cursor (`okei.api.paging.cursor-key`) | Recusada, nomeando as duas propriedades |
| Ausente, no modo local | Sobe com uma chave nova de `SecureRandom` a cada subida, independente da do cursor |

O valor vem do gerenciador de segredos, é o mesmo em todas as instâncias do `api` do ambiente e é gerado com pelo menos 256 bits aleatórios, por exemplo 32 bytes aleatórios em base64url (43 caracteres). Nenhuma mensagem de recusa traz o valor. Não há rotação com identificador: trocar a chave zera os baldes, o que só afrouxa o limite por uma janela. O `scripts/dev-credentials.sh` não gera a chave, porque o modo local a gera na subida. Nenhuma chave do `HmacKeys` vem do keystore nem do KMS.

## Relógio

O tempo do balde vem de um `TimeMeter` do Bucket4j sobre o `Clock` injetado, nunca do relógio do banco nem do sistema. O estado guarda o instante do último reabastecimento segundo o relógio da instância que gravou; com duas instâncias de relógios diferentes, o balde se reabastece pelo mais adiantado. O desvio aceitável entre instâncias é o do alerta de relógio, 1 s.

## Papel

O limitador, como toda a `/v1`, existe só no papel `api` (`RateLimitConfiguration` com `@Profile("api")`). Os papéis `worker`, `seal` e `validator` não registram a cadeia da `/v1/**`, não leem a chave do balde e respondem 404 na `/v1` pela cadeia padrão. No ambiente local, a `/v1` é servida com `--spring.profiles.active=local,api`.

## Propriedades

| Propriedade | Padrão | Efeito |
|---|---|---|
| `okei.api.rate-limit.bucket-key` | | Chave do HMAC do balde; obrigatória no papel `api` fora do modo local |
| `okei.api.rate-limit.store-timeout` | `200ms` | Tempo máximo de cada consulta do limitador; acima dele, a requisição segue sem limite |

## Testes

| Teste | O que confere |
|---|---|
| `RateLimitPolicyTest` | Padrão de 600 por minuto e rajada de 100; recusa abaixo de 60, rajada menor que 1 e maior que o limite; a fonte-isca que devolve 10 vira o padrão e conta, sem rótulo. |
| `RateLimitDecisionTest` | Fichas restantes, `X-RateLimit-Reset` e `Retry-After` arredondados para cima, mínimo 1 e teto na janela completa, mesmo com valor absurdo. |
| `RateLimitStoreFailureTest` | Gerenciador que lança, que demora mais que o tempo máximo e que devolve a tabela ausente: nenhum 500, nenhum 429, sem cabeçalhos, métrica e sinal sem identificador nem IP, e a conexão da consulta lenta devolvida; controle em memória com 429 depois da rajada. |
| `RateLimitKeyConfigTest` | No papel `api` fora do modo local, sem a chave, com 31 bytes ou igual à do cursor a aplicação não sobe e a mensagem não traz valor; com 32 bytes e diferente, sobe; no modo local, as duas chaves geradas são diferentes; o tempo máximo padrão é 200 ms. |
| `HmacKeysTest` | Lista literal de `HmacKeys.PROPERTIES`; propriedade fora da lista recusada; fora do modo local, sem a chave, recusa em qualquer perfil; chaves iguais recusadas. |
| `ApiRoleRegistrationTest` | Nos quatro papéis: a cadeia da `/v1/**`, o filtro de chave, o limitador, a conta-alvo, a paginação e as rotas da `/v1` só no `api`; nos outros, 404 no modelo de erro e nenhuma chave de HMAC. |
| `RateLimitIT` | Pela cadeia real, com o relógio simulado: 100 passam e a 101ª recebe 429; uma ficha em 100 ms; cheio em 10 s; consumo em 4xx, 5xx e transação desfeita; o 429 não consome; isolamento entre credenciais e ambientes; troca de endereço e de `X-Forwarded-For` sem efeito; nenhum 429 sem `Retry-After`; sem privilégio na tabela, nenhum 429. |
| `RateLimitStoreIT` | Linha só com o resumo de 32 bytes, o estado e o vencimento pelo relógio; os outros papéis não leem a tabela; linha travada (cancelada pelo tempo máximo do JDBC) e tabela ausente falham abertas e não deixam conexão presa; 50 requisições simultâneas com uma conexão no pool terminam, cada uma com a sua ficha. |
| `RateLimitIdempotencyIT` | O `POST` com `Idempotency-Key` limitado não chama o serviço, não grava registro, não pega trava e não abre contexto de tenant. |
| `RateLimitLogScanIT` | Em 200, 401, 404, 422, 429, 500 e com o armazenamento fora do ar, nenhuma linha de log nem resposta traz a credencial, o segredo, o canário ou a chave do balde; métricas só com os rótulos do balde e do resultado. |

Nos testes com banco, o tempo máximo fica em 5 s, para a carga da máquina não fazer o limitador falhar aberto; a falha pelo tempo máximo tem teste próprio, com o prazo curto (`RateLimitStoreFailureTest`) e com a linha travada (`RateLimitStoreIT`).
