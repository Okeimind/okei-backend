# Prazos do banco

Um banco que para de responder não pode prender a aplicação. Toda conexão com o PostgreSQL tem prazo dos dois lados: o do servidor, que é do papel do banco, cancela a consulta longa e encerra a transação parada; o do cliente, que é do pool, devolve a chamada quando o servidor não responde nada.

## Prazos de cada pool

| Pool | Papel | Consulta (`statement_timeout`) | Resposta (`socketTimeout`) | TCP (`connectTimeout`) | Login (`loginTimeout`) | Espera por conexão, mais a validação |
|---|---|---|---|---|---|---|
| Principal do `api` | `app_api` | 10 s | 15 s | 2 s | 3 s | 2 s + 1 s |
| Limitador do `api` | `app_api` | 150 ms | 1 s | 1 s | 1 s | 250 ms + 250 ms |
| Principal do `worker` | `app_worker` | 30 s | 40 s | 5 s | 6 s | 5 s + 1 s |
| Principal do `seal` | `app_seal` | 10 s | 15 s | 2 s | 3 s | 5 s + 1 s |
| Principal do `validator` | `app_validator` | 2 s | 5 s | 2 s | 3 s | 2 s + 1 s |
| Ferramenta de operação | `app_ops` | 60 s | 90 s | 5 s | 6 s | 10 s + 1 s |
| Keystore | `ks_app` | 3 s | 5 s | 2 s | 3 s | 2 s + 1 s |
| Reescrita do keystore | `ks_maintainer` | 30 s | 40 s | 5 s | 6 s | 5 s + 1 s |

O pool valida com uma ida ao banco a conexão que ficou parada mais de meio segundo, antes de a entregar. Com o banco parado, a validação que já começou vai até o prazo dela mesmo com a espera vencida. Por isso o pior tempo para obter uma conexão é a espera mais uma validação, e no `api` ele chega a 3 s, antes dos 15 s da resposta.

Todo papel de runtime tem também `idle_in_transaction_session_timeout` de 30 s: a sessão que deixa uma transação parada cai, e as travas dela são soltas. O `ks_app` tem `lock_timeout` de 1 s. O `tcpKeepAlive` fica ligado em todos os pools.

As conexões das migrações abrem em até 10 s (`okei.database.migration-connect-timeout` e `okei.keystore.flyway.connect-timeout`) e não têm prazo de resposta, porque criar um índice numa tabela grande passa de qualquer um. O prazo total da migração é de quem implanta.

## Onde mudar um prazo

O prazo do cliente é propriedade:

| Pool | Propriedades |
|---|---|
| Principal | `spring.datasource.hikari.connection-timeout` e `.validation-timeout`, em milissegundos, e `spring.datasource.hikari.data-source-properties.*`, em segundos, no arquivo de cada papel (`application-<papel>.yml`) |
| Limitador | `okei.api.rate-limit.connect-timeout`, `.socket-timeout` e `.login-timeout`; a espera por conexão e a validação são fixas, no mínimo do HikariCP |
| Keystore | `okei.keystore.datasource.connection-timeout`, `.validation-timeout`, `.connect-timeout`, `.socket-timeout` e `.login-timeout` |
| Reescrita do keystore | As mesmas, em `okei.keystore.maintenance` |

Fora do pool principal os valores são durações, como `2s`. O driver conta segundos inteiros, e a fração sobe para o segundo seguinte.

O prazo do servidor é migração, e não propriedade: vale para toda conexão do papel, também a de uma ferramenta que conecta por fora da aplicação. Mudar o `statement_timeout` de um papel pede uma migração nova e, junto, o `socketTimeout` do pool dele. O limitador é a exceção: ele pede os 150 ms nas opções da conexão, e eles vencem os do papel.

O padrão do papel entra quando a sessão abre. A conexão que já estava aberta segue com o valor antigo até fechar, e por isso as migrações dos dois bancos terminam antes de os processos subirem. Numa troca gradual, as instâncias antigas ficam com o valor antigo até o pool renovar as conexões (30 minutos no padrão do HikariCP) ou até reiniciarem.

O prazo é do papel, e o papel é do cluster inteiro: ele vale em todos os bancos. Migrar um segundo banco do keystore no mesmo cluster passa de novo pela migração antiga, que dá ao `ks_app` 30 s de consulta e 60 s de transação parada, e só a dos prazos traz de volta os da tabela. Se a cadeia do segundo banco parar entre as duas, as conexões novas do `ks_app` ficam com os valores antigos também no primeiro banco, e o processo que reiniciar é recusado na subida, porque o `socketTimeout` de 5 s não passa de 30 s. O conserto é terminar a cadeia do segundo banco: a do primeiro já está completa e não grava de novo.

Quando os papéis foram criados por outro administrador, a migração dos prazos pede antes a concessão de `ADMIN` sobre os papéis de runtime, nos dois bancos. O comando está em "Quem pode criar os papéis", em `docs/dev/implantacao-das-migracoes.md`.

## A conferência na subida

Todo processo confere os próprios pools antes de atender e não sobe quando:

- um pool não declara `connectTimeout`, `socketTimeout` ou `loginTimeout`, ou declara zero, que no driver é espera sem fim. O parâmetro escrito na URL vence a propriedade, e é ele que conta. O padrão do driver não vale como declarado;
- o papel não tem `statement_timeout` no servidor;
- o `socketTimeout` não passa do `statement_timeout` que a conexão recebe. Se fosse menor ou igual, o cliente desistiria de uma consulta que o servidor ainda aceita, e a conexão seria perdida;
- um pool não declara o prazo de validação, que no HikariCP é de 5 s, ou declara um maior que a espera por conexão;
- o `DataSource` principal não é um pool do HikariCP, em que esses prazos não têm onde ser lidos.

A mensagem começa por `Refusing to start:` e diz o pool e as propriedades, sem o valor. Com o banco fora do ar, a subida também é recusada. No modo local, o banco fora do ar, o papel desconhecido e o `DataSource` de outro tipo só geram um aviso no log.

O HikariCP grava um prazo de login global no processo, em que o último pool criado vale para todos. O driver do PostgreSQL não usa esse valor: sem o `loginTimeout` do próprio pool, a abertura fica sem prazo de login.

## Quando o banco para de responder

A chamada em curso volta com erro no `socketTimeout` do pool, e o pool descarta a conexão. Quando o banco volta, o pool abre conexões novas sozinho, sem reiniciar o processo.

- **`api` e `validator`:** quem não consegue uma conexão no prazo, ou perde a que tinha, recebe 503 `service_unavailable` com `Retry-After: 1`. Vale também para a consulta da credencial. A requisição pode ter sido gravada: a repetição usa a mesma `Idempotency-Key`. O limitador passa a decidir pelo balde local, como em `docs/dev/rate-limit.md`.
- **`worker` e `seal`:** o job falha e é repetido. O `worker` tem um laço só para todos os tipos, e o envio do código de confirmação atrasa no máximo o `socketTimeout` do `worker` a cada chamada presa, e não o tempo em que o banco ficou parado. Depois dela, o laço ainda pede ao banco o job seguinte do lote, e essa tentativa espera uma conexão por até 6 s antes de encerrar a rodada.

### `COMMIT` sem resposta

Se o banco para entre receber o `COMMIT` e responder, o resultado é desconhecido: a transação pode ter entrado ou não. O laço de jobs registra `has an unknown commit result`, com o id, o tipo e a classe da falha, e não faz mais nenhuma chamada ao banco para aquele job. Se o `COMMIT` entrou, o job está concluído. Se não entrou, ele volta à fila quando o lease vence, e roda de novo.

Por isso o job é entregue pelo menos uma vez, e todo tratador precisa ser idempotente (`docs/dev/jobs.md`).

## A chave numa partição em reescrita

A reescrita diária do keystore prende uma partição por vez. A leitura, a gravação e a destruição de uma chave dessa partição falham em 1 s com o SQLSTATE 55P03, em vez de esperar a reescrita inteira. No `api`, isso é o mesmo 503 com `Retry-After`; no `worker` e no `seal`, o job é repetido.

Cada partição é reescrita uma vez a cada 23 h ou mais. Há um limite: enquanto uma transação longa do keystore ainda enxerga chaves destruídas, a reescrita da partição delas não conta como feita e é repetida a cada nova tentativa (`okei.keystore.rewrite.retry-interval`, padrão de 15 min). Cada repetição prende a partição de novo, e as leituras dela voltam a receber 503. O `okei.keystore.rewrite.incomplete` conta essas repetições por partição; a saída é encerrar a transação.

As leituras em massa das lápides e das chaves presentes vão em páginas de 10.000, para cada consulta caber no prazo do `ks_app`. Uma página de chaves toca todas as partições, e a que encontra uma presa é repetida. As páginas não são uma leitura única: a lápide gravada antes da primeira sempre aparece, e a gravada no meio pode ficar para a leitura seguinte.

## Onde ficam as medições

O prazo de consulta de cada papel passa da maior consulta medida, com folga:

| Quem consulta | Prazo | Maior consulta medida | Volume | Teste |
|---|---|---|---|---|
| `ks_maintainer`, na reescrita | 30 s | 443 ms | 10 milhões de chaves | `KeystoreTimeoutMeasureIT` |
| `ks_app` | 3 s | 271 ms | 10 milhões de chaves | `KeystoreTimeoutMeasureIT` |
| Prova da trilha (`okei.audit.verify.query-timeout`) | 60 s | 12,7 ms | 1 milhão de eventos | `AnchorVerifierTimeoutMeasureIT` |
| `app_ops` | 60 s | 1 ms | 1 milhão de organizações | `OpsTimeoutMeasureIT` |

As medidas são de 26 de dezembro de 2026, no commit `3e5084ca`, com o PostgreSQL 18 em contêiner num Mac de desenvolvimento. A máquina estava calma, com carga de no máximo 6,7. Com 1 milhão de chaves, a maior consulta do `ks_maintainer` levou 155 ms, e a do `ks_app`, 24 ms. Outro processo rodou na máquina durante a medida de 1 milhão e no começo da de 10 milhões, quando os dados ainda eram carregados. Ele só pode ter deixado os tempos maiores. Ainda não há medida no provedor em que o keystore vai rodar.

### O que a reescrita custa a quem usa as chaves

O `KeystoreLockTimeoutMeasureIT` lê, grava e destrói chaves enquanto a reescrita roda, em três rodadas por volume, com 50 leituras por segundo. Na medida de 26 de dezembro:

| Volume | Partição mais lenta | Leituras | 503 | Espera mais longa de uma chave |
|---|---|---|---|---|
| 1 milhão de chaves | 89 ms | 255 | 0 | 130 ms |
| 10 milhões de chaves | 536 ms | 951 | 0 | 417 ms |

A amostra é pequena: nenhum 503 em 951 leituras não prova uma fração menor que 0,1%, porque uma de cerca de 0,3% ainda caberia. O que sustenta o resultado é a espera mais longa, abaixo da trava de 1 s do `ks_app`.

Com a máquina ocupada, 503 são esperados. Nas medições anteriores de dezembro, com 10 milhões de chaves, a mediana por partição passou de 1 s em cinco de seis execuções, e o máximo com `fsync` ligado foi de 5,7 s ("Teto e medição", em `docs/dev/keystore.md`). O volume, o `fsync`, o `max_wal_size` e o Mac da execução de 5,7 s são os mesmos da medida nova. A carga da máquina era outra, entre 15 e 19, e só a carga dos dados levou 1.698 s, contra cerca de 3 min agora. É um indício forte de que a máquina ocupada explica a diferença, e não uma prova.

Para quem opera, o que decide é a duração da reescrita de cada partição (`okei.keystore.rewrite.duration`):

- **Até 1 s:** a leitura espera a trava e responde.
- **Acima de 1 s:** pode haver 503. O pedido que precisa de uma chave dessa partição, fora do cache, espera 1 s e recebe 503 com `Retry-After: 1`. As chaves das outras 15 partições continuam respondendo.
- **Acima de cerca de 3 s:** os 503 da partição duram mais de 2 s, e quem repete no prazo pedido pode receber dois seguidos. Com 5,7 s, podem ser três. Isso é conta, e não medida.

O alerta `keystore_rewrite_slow` só dispara acima de 5 s. Uma reescrita entre 1 s e 5 s pode causar 503 sem nenhum aviso.
