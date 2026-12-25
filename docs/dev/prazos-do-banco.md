# Prazos do banco

Um banco que para de responder não pode prender a aplicação. Toda conexão com o PostgreSQL tem prazo dos dois lados: o do servidor, que é do papel do banco, cancela a consulta longa e encerra a transação parada; o do cliente, que é do pool, devolve a chamada quando o servidor não responde nada.

## Prazos de cada pool

| Pool | Papel | Consulta (`statement_timeout`) | Resposta (`socketTimeout`) | TCP (`connectTimeout`) | Login (`loginTimeout`) | Espera por conexão livre |
|---|---|---|---|---|---|---|
| Principal do `api` | `app_api` | 10 s | 15 s | 2 s | 3 s | 2 s |
| Limitador do `api` | `app_api` | 150 ms | 1 s | 1 s | 1 s | 250 ms |
| Principal do `worker` | `app_worker` | 30 s | 40 s | 5 s | 6 s | 5 s |
| Principal do `seal` | `app_seal` | 10 s | 15 s | 2 s | 3 s | 5 s |
| Principal do `validator` | `app_validator` | 2 s | 5 s | 2 s | 3 s | 2 s |
| Ferramenta de operação | `app_ops` | 60 s | 90 s | 5 s | 6 s | 10 s |
| Keystore | `ks_app` | 3 s | 5 s | 2 s | 3 s | 2 s |
| Reescrita do keystore | `ks_maintainer` | 30 s | 40 s | 5 s | 6 s | 5 s |

Todo papel de runtime tem também `idle_in_transaction_session_timeout` de 30 s: a sessão que deixa uma transação parada cai, e as travas dela são soltas. O `ks_app` tem `lock_timeout` de 1 s. O `tcpKeepAlive` fica ligado em todos os pools.

As conexões das migrações abrem em até 10 s (`okei.database.migration-connect-timeout` e `okei.keystore.flyway.connect-timeout`) e não têm prazo de resposta, porque criar um índice numa tabela grande passa de qualquer um. O prazo total da migração é de quem implanta.

## Onde mudar um prazo

O prazo do cliente é propriedade:

| Pool | Propriedades |
|---|---|
| Principal | `spring.datasource.hikari.connection-timeout`, em milissegundos, e `spring.datasource.hikari.data-source-properties.*`, em segundos, no arquivo de cada papel (`application-<papel>.yml`) |
| Limitador | `okei.api.rate-limit.connect-timeout`, `.socket-timeout` e `.login-timeout`; a espera por conexão é fixa, no mínimo do HikariCP |
| Keystore | `okei.keystore.datasource.connection-timeout`, `.connect-timeout`, `.socket-timeout` e `.login-timeout` |
| Reescrita do keystore | As mesmas, em `okei.keystore.maintenance` |

Fora do pool principal os valores são durações, como `2s`. O driver conta segundos inteiros, e a fração sobe para o segundo seguinte.

O prazo do servidor é migração, e não propriedade: vale para toda conexão do papel, também a de uma ferramenta que conecta por fora da aplicação. Mudar o `statement_timeout` de um papel pede uma migração nova e, junto, o `socketTimeout` do pool dele. O limitador é a exceção: ele pede os 150 ms nas opções da conexão, e eles vencem os do papel.

O padrão do papel entra quando a sessão abre. A conexão que já estava aberta segue com o valor antigo até fechar, e por isso as migrações dos dois bancos terminam antes de os processos subirem. Numa troca gradual, as instâncias antigas ficam com o valor antigo até o pool renovar as conexões (30 minutos no padrão do HikariCP) ou até reiniciarem.

Quando os papéis foram criados por outro administrador, a migração dos prazos pede antes a concessão de `ADMIN` sobre os papéis de runtime, nos dois bancos. O comando está em "Quem pode criar os papéis", em `docs/dev/implantacao-das-migracoes.md`.

## A conferência na subida

Todo processo confere os próprios pools antes de atender e não sobe quando:

- um pool não declara `connectTimeout`, `socketTimeout` ou `loginTimeout`, ou declara zero, que no driver é espera sem fim. O parâmetro escrito na URL vence a propriedade, e é ele que conta. O padrão do driver não vale como declarado;
- o papel não tem `statement_timeout` no servidor;
- o `socketTimeout` não passa do `statement_timeout` que a conexão recebe. Se fosse menor ou igual, o cliente desistiria de uma consulta que o servidor ainda aceita, e a conexão seria perdida.

A mensagem começa por `Refusing to start:` e diz o pool e as propriedades, sem o valor. Com o banco fora do ar, a subida também é recusada. No modo local, o banco fora do ar e o papel desconhecido só geram um aviso no log.

O HikariCP grava um prazo de login global no processo, em que o último pool criado vale para todos. O driver do PostgreSQL não usa esse valor: sem o `loginTimeout` do próprio pool, a abertura fica sem prazo de login.

## Quando o banco para de responder

A chamada em curso volta com erro no `socketTimeout` do pool, e o pool descarta a conexão. Quando o banco volta, o pool abre conexões novas sozinho, sem reiniciar o processo.

- **`api` e `validator`:** quem não consegue uma conexão no prazo, ou perde a que tinha, recebe 503 `service_unavailable` com `Retry-After: 1`. Vale também para a consulta da credencial. A requisição pode ter sido gravada: a repetição usa a mesma `Idempotency-Key`. O limitador passa a decidir pelo balde local, como em `docs/dev/rate-limit.md`.
- **`worker` e `seal`:** o job falha e é repetido. O `worker` tem um laço só para todos os tipos, e o envio do código de confirmação atrasa no máximo o `socketTimeout` do `worker` a cada chamada presa, e não o tempo em que o banco ficou parado.

### `COMMIT` sem resposta

Se o banco para entre receber o `COMMIT` e responder, o resultado é desconhecido: a transação pode ter entrado ou não. O laço de jobs registra `has an unknown commit result`, com o id, o tipo e a classe da falha, e não faz mais nenhuma chamada ao banco para aquele job. Se o `COMMIT` entrou, o job está concluído. Se não entrou, ele volta à fila quando o lease vence, e roda de novo.

Por isso o job é entregue pelo menos uma vez, e todo tratador precisa ser idempotente (`docs/dev/jobs.md`).

## A chave numa partição em reescrita

A reescrita diária do keystore prende uma partição por vez. A leitura, a gravação e a destruição de uma chave dessa partição falham em 1 s com o SQLSTATE 55P03, em vez de esperar a reescrita inteira. No `api`, isso é o mesmo 503 com `Retry-After`; no `worker` e no `seal`, o job é repetido.

Cada partição é reescrita uma vez a cada 23 h ou mais. Há um limite: enquanto uma transação longa do keystore ainda enxerga chaves destruídas, a reescrita da partição delas não conta como feita e é repetida a cada nova tentativa (`okei.keystore.rewrite.retry-interval`, padrão de 15 min). Cada repetição prende a partição de novo, e as leituras dela voltam a receber 503. O `okei.keystore.rewrite.incomplete` conta essas repetições por partição; a saída é encerrar a transação.

As leituras em massa das lápides e das chaves presentes vão em páginas de 10.000, para cada consulta caber no prazo do `ks_app`. Uma página de chaves toca todas as partições, e a que encontra uma presa é repetida.
