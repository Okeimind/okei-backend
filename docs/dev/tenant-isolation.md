# Isolamento entre tenants no banco

Toda tabela de tenant tem duas barreiras, independentes. A aplicação recusa o acesso de repositório de tenant sem escopo declarado, e o PostgreSQL aplica uma política de RLS forçada que compara as colunas da linha com o contexto aberto na transação. Este guia descreve a barreira do banco, criada pela `V1__baseline_roles.sql`, e a da aplicação, o `TenantContext` do módulo `tenancy`.

## Papéis

| Papel | Login | Uso |
|---|---|---|
| `app_migrator` | sim | Aplica as migrações e é dono das tabelas. Nunca é usado em runtime. |
| `app_api` | sim | Runtime da API, sempre com contexto de tenant. |
| `app_worker` | sim | Runtime dos jobs, sempre com contexto de tenant. |
| `app_seal` | sim | Runtime do selo, sempre com contexto de tenant. |
| `app_validator` | sim | Runtime do validador público. Lê só a projeção pública, já mascarada. Não executa `open_tenant_context`. |
| `app_ops` | sim | Ferramenta de operação em linha de comando (perfil `ops`, `docs/dev/operador.md`), criado pela `V22__operator_and_ops_role.sql`. Sem `BYPASSRLS`; nas tabelas de tenant, sempre com contexto de tenant. Nunca é usado pelos perfis `api`, `worker`, `seal` e `validator`. |
| `app_bootstrap` | não | Tem `BYPASSRLS` e é dono apenas das funções de bootstrap, as únicas consultas sem contexto de tenant. Ninguém conecta com ele. |
| `app_queue` | não | Sem `BYPASSRLS`. É dono apenas das funções de transição da fila, criado pela `V6__bootstrap_and_queue_functions.sql`. Ninguém conecta com ele. |

Nenhum papel com login tem `BYPASSRLS`, `SUPERUSER`, `CREATEROLE`, `CREATEDB` ou `REPLICATION`. Nenhum papel de runtime, nem o `app_ops`, nem o `app_migrator` é membro, direto ou por herança, de um papel privilegiado: o administrador, o dono do banco corrente (`datdba`), o `app_bootstrap`, o `app_queue`, o `app_migrator`, qualquer papel com um desses atributos ou dono de schema, tabela ou função da aplicação. Os atributos não passam por pertencimento, mas o membro pode fazer `SET ROLE` e chegar a eles. A migração não define senha: o ambiente cria a senha e a injeta.

## Quem aplica a V1

A V1 roda com o administrador do banco, dono dele, que precisa de `CREATEROLE` e de `BYPASSRLS` e não precisa de `SUPERUSER` (no contêiner de teste e no Compose local, é o superusuário da imagem `postgres:18`). Papéis são objetos do cluster: a V1 cria o papel que falta, falha se um papel que já existe tem um atributo que amplia poder ou uma filiação a mais, e dá, com aviso no log, o atributo que só falta. Ela pode rodar em mais de um banco do mesmo cluster, e um papel que alguém tenha desligado à mão volta a ter `LOGIN`.

As migrações concedem a quem migra a filiação ao `app_migrator`, ao `app_bootstrap` e ao `app_queue`, com `SET` e `INHERIT`, e dão aos dois últimos `CREATE` no schema `public`, que o PostgreSQL exige do novo dono de uma função. A V6 cria o `app_queue` como a V1 faz com os outros papéis. As pré-condições do administrador, as falhas e quem pode criar os papéis estão em `docs/dev/implantacao-das-migracoes.md`.

Para inicializar o banco local:

1. subir o PostgreSQL 18 com o superusuário da imagem;
2. rodar o Flyway com esse usuário, o que aplica a V1 e as seguintes;
3. definir as senhas dos papéis com `ALTER ROLE <papel> PASSWORD '<senha>'`, com valores gerados no ambiente e fora do repositório;
4. configurar cada perfil da aplicação com o seu papel de runtime.

## Contexto de tenant

A camada de dados abre cada transação chamando:

```sql
SELECT open_tenant_context(p_scope, p_environment, p_organization_id, p_account_id);
```

| Variável | Valores | Regra |
|---|---|---|
| `app.scope` | `org` ou `account` | Obrigatória. Qualquer outro valor, inclusive vazio, não enxerga nada. |
| `app.env` | `production` ou `sandbox` | Obrigatória. |
| `app.org_id` | uuid | Obrigatória. |
| `app.account_id` | uuid | Obrigatória com escopo `account`, proibida com `org`. |
| `app.xact_id` | id da transação | Gravada pela função. A política só aceita o contexto se for igual ao id da transação em curso. |

A função valida a combinação e grava as quatro variáveis com `set_config(nome, valor, true)`, que equivale a `SET LOCAL`. Grava também `app.xact_id` com `pg_current_xact_id()`, o id da transação corrente. Combinação inválida gera erro com SQLSTATE `TC001` e mensagem sem dado de tenant. Em escopo `org` a conta fica vazia, e uma segunda chamada na mesma transação não herda a conta da anterior.

O contexto aberto pela função vale só na transação que a chamou. No fim dela, as variáveis voltam ao valor da sessão. Se ninguém gravou `app.*` na sessão, voltam vazias. Se algum código fez `SET app.x` sem `LOCAL`, ou `set_config` com `false`, esse valor continua na conexão depois do `COMMIT` e do `ROLLBACK` e volta na próxima vez que o pool a entregar. A política ignora esse valor: na transação seguinte, `pg_current_xact_id_if_assigned()` devolve `NULL` ou outro id, diferente do gravado em `app.xact_id`, e a transação não vê nenhuma linha nem consegue gravar. Os ids de transação não se repetem, então um id passado que sobrou na sessão não volta a valer. Em autocommit o contexto termina junto com o próprio `SELECT` que chamou a função, então a chamada precisa estar dentro da transação que faz as consultas.

A função é `SECURITY INVOKER` e não dá privilégio a quem a chama. Um papel de runtime ainda pode gravar as cinco variáveis com `set_config(..., true)` dentro da própria transação, com `app.xact_id` igual a `pg_current_xact_id()`, e a política aceita esse contexto. A marca da transação protege contra contexto que sobrou de outra transação, por erro na aplicação ou no pool. Ela não protege contra código que monta o contexto de propósito: quem controla o código da aplicação controla o contexto. Isso inclui gravar na sessão um id de transação futuro, previsto a partir do id atual: esse valor vale uma vez, na transação que receber o id previsto, e é montagem deliberada do contexto, do mesmo tipo da chamada direta a `set_config`.

Custos da marca:

- `pg_current_xact_id()` atribui um id à transação, mesmo que ela só leia. Cada transação com contexto consome um id, o que conta para o `VACUUM` contra o esgotamento de ids.
- Com o id atribuído, a transação só de leitura com contexto grava no WAL o registro de commit, de cerca de 40 bytes, sem flush síncrono.
- A função não roda numa réplica em recuperação, que não atribui ids.
- `pg_current_xact_id_if_assigned()` não é segura para consulta paralela, e as consultas em tabela de tenant rodam sem plano paralelo.

## Contexto de tenant na aplicação

A aplicação abre o contexto pelo `TenantContext`, a interface pública do módulo `tenancy`. Todo método dele recebe o escopo, um `TenantScope`: `TenantScope.org(ambiente, organização)` ou `TenantScope.account(ambiente, organização, conta)`. Não há escopo padrão nem conversão de texto para nível de escopo. O `TenantScope` valida a combinação na criação, antes do banco: nível, ambiente e organização obrigatórios, ambiente `production` ou `sandbox`, conta obrigatória no escopo `account` e proibida no `org`. A recusa da função no banco (`TC001`) vira a mesma exceção.

```java
List<Envelope> envelopes =
    tenantContext.call(TenantScope.account(environment, organizationId, accountId),
        status -> envelopeRepository.list());
```

`call` e `run` declaram o escopo e rodam o trabalho numa transação, `REQUIRED` por padrão ou na definição passada (`TransactionDefinition`):

- numa transação física nova, o primeiro comando é `open_tenant_context`, e a transação recebe a marca do escopo aberto;
- ao entrar numa transação que já existe, ela precisa ter aberto o mesmo escopo. O mesmo escopo é aceito e não chama a função de novo. Escopo diferente (outra conta, outra organização, outro ambiente, ou `account` ampliado para `org`) é recusado, assim como a transação que começou sem contexto. Nos dois casos o contexto anterior continua valendo, e a transação externa não fica marcada para rollback;
- uma transação nova (`REQUIRES_NEW`) aberta pelo `TenantContext` abre o escopo dela na outra conexão; a externa continua com o dela quando a interna termina. Uma `REQUIRES_NEW` aberta de outro jeito, como um `@Transactional(propagation = REQUIRES_NEW)` ou um `TransactionTemplate`, não herda o contexto da externa, e o repositório de tenant chamado dentro dela falha com `NOT_OPENED`;
- o contexto não é aberto sem transação ativa: `SUPPORTS` sem transação em curso, `NOT_SUPPORTED` e `NEVER` falham antes do trabalho. Uma transação somente leitura (`readOnly = true`) abre o contexto e lê normalmente.

`currentScope()` devolve o escopo em que a chamada corrente roda, com a mesma conferência do interceptor dos repositórios de tenant: escopo declarado, transação ativa e o mesmo escopo aberto na transação física corrente. Faltando um deles, falha com a `TenantContextException` do motivo correspondente. É por ele que a trilha (`docs/dev/audit.md`) lê o ambiente, a organização e a conta, sem recebê-los de quem chama.

`switchScope(escopo, trabalho)` é a exceção à regra de um escopo por transação, e serve só à ferramenta de operação: ela grava o estado da organização e um evento na cadeia da organização de cada ambiente numa transação única. Dentro de um `call` com escopo `org`, o método abre outro escopo `org` da mesma organização na mesma conexão, troca a marca da transação e o escopo declarado, roda o trabalho e reabre o escopo anterior. A função do banco sobrescreve as cinco variáveis, e `app.xact_id` continua a da transação. Escopo `account`, outra organização ou chamada a partir de escopo `account` são recusados com `SWITCH_REFUSED`, antes de qualquer SQL. Se o trabalho falha, a transação perde a marca, e todo repositório de tenant chamado depois nela recebe `NOT_OPENED`. O `ArchitectureTest` recusa a chamada fora de `ops.cli`, direta, em dois saltos, por lambda e por interface injetada.

A recusa é uma `TenantContextException` com um motivo (`NO_SCOPE`, `NO_TRANSACTION`, `NOT_OPENED`, `SCOPE_CHANGED`, `INVALID_SCOPE`, `SWITCH_REFUSED` ou `OPEN_FAILED`). A mensagem é fixa por motivo, sem organização, conta, valor de escopo nem texto de SQL, e o `toString()` do `TenantScope` não mostra os valores.

O escopo declarado fica num `ScopedValue` do JDK e vale só durante o trabalho, na thread que o declarou. Ele termina com o trabalho, com sucesso ou com exceção, sem passo de limpeza. Uma tarefa de executor, um `CompletableFuture`, uma thread nova, uma thread virtual ou o trabalhador do `ForkJoinPool` num `parallelStream` começam sem escopo e precisam declarar o delas. No `parallelStream`, os itens que rodam na thread que chamou têm o escopo e os outros falham: a falha é fechada, mas o resultado sai parcial.

### Interceptor dos repositórios de tenant

Todo bean do Spring que implementa `TenantScoped` recebe um proxy com o interceptor do `tenancy`. Antes de cada chamada, o interceptor exige escopo declarado, transação ativa e o mesmo escopo aberto na transação física corrente. Faltando um deles, a chamada falha com a `TenantContextException`, antes de qualquer SQL. Sem escopo, o resultado é sempre erro, nunca lista vazia: a lista vazia esconderia o defeito.

O interceptor roda depois dos outros conselhos do bean, como o de transação. Num método do repositório com `@Transactional` próprio, ele confere a transação em que o SQL vai rodar: com `REQUIRES_NEW`, a transação nova não tem a marca e a chamada falha com `NOT_OPENED`; com `NOT_SUPPORTED`, não há transação e a chamada falha com `NO_TRANSACTION`. Com `REQUIRED`, o método entra na transação de quem chama e lê o escopo dela. A marca do contexto sai da transação antes do commit ou do rollback no banco. Um gancho que rode depois disso, como `afterCommit` ou `afterCompletion` de uma `TransactionSynchronization` ou um `@TransactionalEventListener` nas fases `AFTER_COMMIT`, `AFTER_ROLLBACK` e `AFTER_COMPLETION`, qualquer que seja a ordem dele, recebe `NOT_OPENED` do repositório de tenant e do `TenantContext` com `REQUIRED`. O trabalho com dado de tenant depois do commit precisa de uma transação nova aberta pelo `TenantContext` (`REQUIRES_NEW`), e o repositório de tenant só pode ser chamado dentro dela. Uma transação nova aberta no gancho, pelo `TenantContext` ou por anotação, não devolve a marca à transação que já terminou: o repositório chamado depois dela, no mesmo gancho ou num gancho seguinte, continua recebendo `NOT_OPENED`. Isso vale também no `afterCompletion`, onde rodam os listeners `AFTER_COMMIT`, `AFTER_ROLLBACK` e `AFTER_COMPLETION`: depois de uma transação nova ali, o Spring já não vê como ativa a transação que terminou, mas a conexão dela segue ligada até o fim. O `TenantContext` com `REQUIRED` recusa com `NOT_OPENED`, porque só uma transação física nova abre contexto; nada é gravado, e o SQL direto dos ganchos seguintes continua sem contexto. Na fase `BEFORE_COMMIT`, o listener ainda está dentro da transação e lê normalmente. A transação aberta por código dentro do método não passa por proxy nenhum. Por isso o `ArchitectureTest` recusa repositório `TenantScoped` fora do `tenancy` que alcance `TransactionTemplate` (ou outro `TransactionOperations`) ou `PlatformTransactionManager` (ou outro `TransactionManager`), direto ou por outra classe do mesmo módulo. A regra não pega a transação aberta por classe de outro módulo, por gerenciador buscado com reflexão nem pela conexão crua do `DataSource`; esses casos ficam com a revisão de código e com a barreira do banco.

O método que chama só função de bootstrap, como a reivindicação da fila, é anotado com `@TenantScoped.Bootstrap` e passa sem conferência. Nenhum outro acesso a tabela pode entrar num método com essa anotação; a revisão de código confere. Uma instância de repositório criada fora do Spring não tem o interceptor e fica só com a barreira do banco.

### Só o tenancy fala com o contexto

O `TenantSqlScanTest` varre as fontes e as classes compiladas do código de produção e falha se `open_tenant_context`, `set_config(`, `SET LOCAL`, `SET SESSION`, `SET` ou `RESET` de variável `app.*` em qualquer forma (inclusive `ALTER ROLE ... SET app.*`) ou `pg_settings` aparecerem fora do pacote `tenancy`. A função do banco aceitaria sobrescrever o contexto na mesma transação; quem recusa o escopo diferente é o `TenantContext`, e a varredura impede o código de chamar a função por fora dele. Classes-isca em `archfixtures` mostram que a varredura pega cada termo, também com o comando quebrado em duas linhas.

A primeira exceção é a da trava das tarefas agendadas, que precisa da sessão em UTC. Só a `SchedulerLocks`, do pacote `ops.internal.jobs`, pode ter a chamada `statement.execute("SET LOCAL TIME ZONE 'UTC'");`, inteira e uma vez. Outro fuso, outra classe, uma segunda ocorrência ou outro comando na mesma string continuam falhando. O mesmo texto guardado numa variável, devolvido por um método ou alterado com `replace()` também falha, porque viraria outro comando na execução. Antes de procurar, a varredura junta no fonte as strings somadas com `+` e traduz os escapes, como o compilador: o texto partido em dois literais ou com um espaço escrito como escape também falha. Cada caso tem a sua isca. Um limite: nessas duas classes, o comando montado de outra forma que não a soma de textos entre aspas, como a que usa uma constante com nome, não aparece no fonte, e na classe o compilador pode deixá-lo igual ao permitido. Qualquer outro `SET LOCAL` nessa classe também falha.

A segunda exceção é a conferência dos gatilhos (`docs/dev/gatilhos-do-banco.md`), que fixa os ajustes que mudam o texto do catálogo. Só a `MainTriggerGuard`, do pacote `ops.internal.guard`, pode ter `statement.execute("SET LOCAL search_path = pg_catalog, pg_temp");` e `statement.execute("SET LOCAL quote_all_identifiers = off");`, com as mesmas condições. As iscas trocam o valor e a classe, partem o texto, usam o escape e entregam o texto a outra classe.

### Cursor que sobrevive ao commit

A camada de dados não abre cursor `WITH HOLD`. O PostgreSQL materializa esse cursor no `COMMIT`, e ele pode ser lido na transação seguinte da mesma conexão com as linhas que o contexto da transação anterior mostrava. Duas regras de build cobrem o código da aplicação, cada uma com iscas:

- a regra do `ArchitectureTest` recusa `Connection.setHoldability`, as sobrecargas de `createStatement`, `prepareStatement` e `prepareCall` que recebem a holdability e o acesso ao campo `ResultSet.HOLD_CURSORS_OVER_COMMIT`;
- o `TenantSqlScanTest` procura `WITH HOLD` nas classes, nas fontes e nos recursos SQL de produção, e a constante `HOLD_CURSORS_OVER_COMMIT` nas fontes. O compilador copia o valor da constante como número, e só a fonte mostra o uso dela.

O banco não impede `DECLARE ... WITH HOLD`. As regras alcançam o código da aplicação, e não quem monta SQL arbitrário em tempo de execução. O mesmo limite vale para o contexto: um `set_config` em SQL dinâmico, ou em código fora da varredura, escapa das regras de build, e a barreira contra a montagem deliberada do contexto é a revisão de código.

### Jobs

O `JobRunner` roda cada job no `TenantContext`, com o escopo `account` do próprio job, e a mesma coisa ao registrar a falha. A reivindicação (`claim_jobs`) continua sem contexto. Um job cujo tenant não fecha, como um ambiente inválido, não chega ao tratador: a abertura falha e o job segue o caminho de falha da fila. Sem contexto, a falha não pode ser gravada na linha; o job fica com o lease e volta à fila quando ele vence.

## Padrão de tabela de tenant

Depois da V1, o Flyway continua rodando com o administrador. Cada migração troca para o `app_migrator`, para os objetos nascerem com o dono certo:

```sql
SET LOCAL ROLE app_migrator;

CREATE TABLE envelope (
  id              uuid PRIMARY KEY,
  organization_id uuid NOT NULL,
  account_id      uuid NOT NULL,
  environment     text NOT NULL CHECK (environment IN ('production', 'sandbox')),
  ...
);

CREATE INDEX envelope_tenant_idx ON envelope (organization_id, account_id);

ALTER TABLE envelope ENABLE ROW LEVEL SECURITY;
ALTER TABLE envelope FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON envelope
  USING (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END)
  WITH CHECK (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END);

GRANT SELECT, INSERT, DELETE ON envelope TO app_api;
GRANT UPDATE (coluna_a, coluna_b) ON envelope TO app_api;

RESET ROLE;
```

Regras:

- Tabela de tenant é toda tabela com a coluna `organization_id` ou `account_id`, mais `organization` e `account` por nome. Uma tabela só com `organization_id` também é de tenant e segue todas as regras abaixo.
- `organization_id`, `account_id` e `environment` são copiados da conta na criação e não mudam. O `GRANT UPDATE` lista as colunas que podem mudar e deixa as três de fora; em escopo `org`, um `UPDATE` sem essa restrição conseguiria mover a linha entre contas da mesma organização.
- `ENABLE` e `FORCE ROW LEVEL SECURITY` sempre juntos. Sem o `FORCE`, o dono da tabela não passa pela política.
- Uma política por tabela, `tenant_isolation`, permissiva. Uma segunda política permissiva entraria por OR e abriria o acesso.
- Nenhum papel de runtime recebe `TRUNCATE`: a RLS não filtra `TRUNCATE`.
- Variável ausente ou vazia vira `NULL` pelo `NULLIF`, a comparação não é verdadeira e a linha não aparece. Sem contexto, a consulta devolve zero linhas, sem erro. Uma transação sem id atribuído faz `pg_current_xact_id_if_assigned()` devolver `NULL`, com o mesmo efeito.
- A comparação de `app.xact_id` com `pg_current_xact_id_if_assigned()` fica em toda política de tenant. Sem ela, um `SET app.*` de sessão vaza para as transações seguintes da conexão. Um `app.org_id` malformado, possível só por `set_config` direto, gera erro de conversão.
- Índice começando por `(organization_id, account_id)`: `current_setting` é estável na consulta, e a comparação de `organization_id` pode usar o índice.
- Função criada pelo `app_migrator` nasce sem `EXECUTE` para `PUBLIC` (privilégio padrão definido na V1). Cada migração concede o `EXECUTE` a quem precisa.
- Migração com `executeInTransaction=false` (por exemplo `CREATE INDEX CONCURRENTLY`) não aceita `SET LOCAL`. Nela, use `SET ROLE app_migrator` e `RESET ROLE`. O índice segue o dono da tabela.
- Toda tabela de tenant com `account_id` referencia `account (id, organization_id, environment)` por chave estrangeira composta, `(account_id, organization_id, environment)`. Onde `account_id` aceita nulo, a chave composta não confere a linha com conta nula (`MATCH SIMPLE`), e a tabela também referencia `organization (id)` por `organization_id`. A política compara a linha só com o contexto; a chave recusa um trio que não existe, como a conta de uma organização gravada com o `organization_id` de outra. A checagem da chave ignora a RLS e não pede privilégio em `account`. Para quem grava, o erro é o mesmo (`23503`, sem os valores no detalhe) para conta de outra organização e para conta inexistente.

## Organização e conta

A `V5__tenancy.sql` cria `organization` e `account`, as duas com RLS forçada, e a chave composta de `job` para `account`.

| Tabela | Colunas |
|---|---|
| `organization` | `id`, `name`, `status` (`active` ou `deactivated`, padrão `active`), `created_at` |
| `account` | `id`, `organization_id` (chave para `organization`), `environment` (`production` ou `sandbox`), `name`, `status` (`active` ou `deactivated`, padrão `active`), `document_retention_years` e `image_retention_days` (maiores que zero, obrigatórias e sem valor padrão), `requires_unique_external_reference` e `requires_geolocation` (padrão `false`), `otp_moment` (`before_content`, padrão, ou `before_signing`), `created_at` |

`created_at` vem do `Clock` da aplicação, sem `DEFAULT` do relógio do banco. As retenções vêm da configuração da conta na criação. `account` tem `UNIQUE (id, organization_id, environment)`, que é o alvo da chave composta.

As duas tabelas usam variantes da política padrão, com `USING` igual ao `WITH CHECK`:

- `account`: a coluna que identifica a conta é o `id`. O `CASE` do escopo compara `id` com `app.account_id`; o resto é igual ao padrão. O escopo `account` vê só a própria conta, e o escopo `org` vê as contas da organização no ambiente do contexto.
- `organization`: não tem coluna de ambiente, porque a organização tem contas dos dois ambientes. A política exige a marca da transação, `app.env` igual a `production` ou `sandbox`, `id` igual a `app.org_id` e escopo `org`. O escopo `account` não vê nenhuma linha nem coluna de `organization`, nem a da própria organização.

```sql
CREATE POLICY tenant_isolation ON public.organization
  USING (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND NULLIF(current_setting('app.env', true), '') IN ('production', 'sandbox')
    AND id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND NULLIF(current_setting('app.scope', true), '') = 'org')
  WITH CHECK ( /* a mesma expressão */ );
```

`app_api`, `app_worker` e `app_seal` só leem as duas tabelas (`GRANT SELECT`); o `app_validator` não tem acesso. Nenhum papel de runtime grava nelas. A organização nasce e muda de estado pela ferramenta de operação, com o `app_ops` (seção seguinte); a conta chega com as rotas de conta. Os testes também criam organizações e contas como administrador do banco.

## Operadores e o papel app_ops

`operator` guarda os operadores da plataforma: id, nome de exibição, estado (`active` ou `inactive`), `created_at`, `created_by` (nulo só no primeiro operador) e `status_changed_at` com `status_changed_by`. A tabela não tem tenant nem RLS. O nome de exibição nasce com `SET STATISTICS 0`, porque é dado pessoal numa tabela sem RLS que o `app_ops` lê. Os papéis `app_api`, `app_worker` e `app_seal` leem só `id` e `status`; o `app_validator` não tem acesso.

Matriz do `app_ops`, com o privilégio de tabela revogado antes do de coluna:

| Objeto | Privilégios do `app_ops` |
|---|---|
| `organization` | `SELECT (id, status)`, `INSERT (id, name, created_at)`, `UPDATE (status)` |
| `api_credential` | `INSERT (id, organization_id, environment, name, key_id, secret_sha256, scopes, created_at)`; sem `SELECT`, `UPDATE` nem `DELETE`. Sem `account_id` nem `expires_at`, ele só grava credencial de organização sem expiração |
| `operator` | `SELECT`, `INSERT (id, display_name, created_at, created_by)`, `UPDATE (status, status_changed_at, status_changed_by)` |
| `audit_chain` | `SELECT`, `INSERT`, `UPDATE (last_seq, last_hash)` |
| `audit_event` | `SELECT`, `INSERT` |
| `open_tenant_context` | `EXECUTE`; nenhuma outra função da aplicação |

Nenhum `DELETE`, nenhum `TRUNCATE`, nenhuma função de bootstrap nem de transição de fila. A organização nova entra sob a política de `organization`: a ferramenta gera o id, abre `open_tenant_context('org', ambiente, id_novo, NULL)` e insere a linha, que a política aceita porque `id = app.org_id`. Pelo `app_ops` com SQL direto, sem contexto, nenhum `INSERT` em `organization`, `api_credential` ou `audit_event` passa e nenhum `UPDATE` muda linha; com o contexto de outra organização, o `INSERT` de outro id é recusado pelo `WITH CHECK` e o `UPDATE (status)` muda zero linhas; `SELECT` em `api_credential` e o `UPDATE` do nome da organização recebem `42501` (`OperatorRoleGrantsIT`).

## Credenciais de API

A `V7__api_credential.sql` cria `api_credential`, tabela de tenant com a política padrão. O formato da chave e o gerador estão em `docs/dev/credenciais-de-api.md`.

| Coluna | Conteúdo |
|---|---|
| `id` | uuid da credencial |
| `organization_id` | organização; chave para `organization (id)` |
| `account_id` | conta; nulo na credencial da organização |
| `environment` | `production` ou `sandbox` |
| `name` | nome dado pelo integrador, de 1 a 200 caracteres |
| `key_id` | identificador público, 32 caracteres hexadecimais minúsculos, único |
| `secret_sha256` | SHA-256 do segredo, `bytea` de exatamente 32 bytes |
| `scopes` | escopos da API, `text[]` com 1 a 32 itens e sem nulo |
| `expires_at`, `revoked_at`, `last_used_at` | instantes do `Clock` da aplicação, nulos até acontecerem |
| `created_at` | instante do `Clock` da aplicação, sem `DEFAULT` |
| `created_by` | id da credencial que criou ou rotacionou esta; nulo na emitida pelo operador. Coluna da migração `api_credential_writes` |

O segredo e a chave inteira não ficam em nenhuma coluna. Uma credencial de conta não aceita o escopo `accounts:manage`, que é só de organização (`CHECK`).

Chave composta com `account_id` anulável: `(account_id, organization_id, environment)` referencia `account (id, organization_id, environment)`, como em toda tabela de tenant com conta. Na credencial da organização, `account_id` é nulo, e o `MATCH SIMPLE` padrão não confere a linha; por isso `organization_id` também referencia `organization (id)`. Uma credencial com o `organization_id` de uma organização e a conta de outra é recusada com `23503`, com a mesma mensagem de uma conta que não existe.

Com a política padrão, o escopo `account` vê só as credenciais da própria conta: a credencial da organização tem `account_id` nulo e não aparece, e o `WITH CHECK` recusa gravá-la nesse escopo. O escopo `org` vê as credenciais da organização no ambiente do contexto, as de conta e as da organização.

Na requisição da API, a autenticação abre o escopo pela credencial: `account` da própria conta para a credencial de conta, `org` para a de organização e `account` da conta-alvo para a de organização que indica uma conta. A conta-alvo é conferida antes, numa leitura de `account` no escopo `org` da credencial, numa transação própria do `TenantContext`; o escopo `account` da conta-alvo é uma segunda chamada, feita pelo serviço. As duas chamadas são em sequência, nunca aninhadas. O detalhe está em `docs/dev/credenciais-de-api.md`.

`app_api` lê a tabela por coluna, sem `secret_sha256`: `SELECT *` e qualquer consulta que cite o hash falham com `42501`. A escrita dele também é por coluna:

| Papel | Privilégio em `api_credential` |
|---|---|
| `app_api` | `SELECT (id, organization_id, account_id, environment, name, key_id, scopes, expires_at, revoked_at, last_used_at, created_at, created_by)`, `INSERT (id, organization_id, account_id, environment, name, key_id, secret_sha256, scopes, expires_at, created_at, created_by)` e `UPDATE (revoked_at, last_used_at)` |
| `app_ops` | o `INSERT` da seção "Operadores e o papel app_ops" |
| `app_worker`, `app_seal`, `app_validator` | nenhum |

Nenhum papel de runtime tem `DELETE`, nem `UPDATE` em segredo, escopo, prazo, nome, `created_by` ou coluna de tenant: trocar um deles é criar outra credencial. O gatilho `api_credential_revocation_guard` recusa, para todo papel, `revoked_at` que volta a nulo ou muda depois de gravado (`CD001`, sem dado da linha). O `CredentialGrantsIT` tenta cada troca com SQL direto como `app_api`, nos dois escopos, e confere que a credencial continua igual; a matriz é fixa no `CredentialSchemaIT`.

O `created_by` referencia a própria tabela pela chave composta `(created_by, organization_id, environment)`, então quem criou é sempre da mesma organização e do mesmo ambiente; outro id é recusado com `23503`. A conferência da chave não passa pela RLS, e a credencial de organização que age numa conta grava o próprio id, embora o escopo da conta não veja a linha dela. Por SQL direto, o escopo da conta lê esse id na coluna. Ele é só um identificador: não autentica, e o `key_id` e o hash de quem criou continuam fora do alcance. A leitura da API não o mostra a quem não vê quem criou. Apagar a credencial que criou leva a coluna a nulo e deixa o resto da linha igual.

O grant diz quais colunas o `app_api` grava, e não quais valores. Quem tem a credencial de banco dele e escreve SQL direto insere uma credencial com qualquer prazo, ou sem prazo, e com qualquer escopo que o nível dela aceita: não passar do escopo e do prazo de quem cria é regra da aplicação. O `CredentialGrantsIT` grava assim, como `app_api`, uma credencial sem prazo em cada nível. Só a custódia da credencial de banco segura isso. A política da aplicação protege o caminho da API, por onde o SQL direto não passa, e a trilha de auditoria também não serve de barreira: quem escreve direto pode não gravar o evento, ou gravar um falso.

A migração para as gravações na tabela a partir da criação do gatilho. A partir da alteração da tabela, para também as leituras, e com elas a autenticação que não sai do cache, até o `COMMIT`: o índice único, a conferência da chave nova e o índice de `created_by` rodam com a trava exclusiva. A estimativa é de décimos de segundo com dezenas de milhares de credenciais e de poucos segundos com um milhão; ainda não há medida.

O `lock_timeout` de 2 segundos limita a espera para pegar cada trava, e não o tempo em que ela fica presa. São duas esperas, a do gatilho e a da alteração, e somadas elas podem passar de 2 segundos. Se uma delas vencer o prazo, a migração falha inteira e nada fica aplicado; aplique de novo com menos carga.

## Tabelas do envelope

A `V10__envelopes.sql` cria `file`, `envelope`, `document`, `signer`, `signature_field`, `signing_link` e `signing_session`, as sete com a política padrão, RLS forçada, `account_id` obrigatório e a chave composta para `account`. As tabelas filhas referenciam a mãe pelo id e pelo trio de tenant (`document` para `envelope (id, account_id, organization_id, environment)`, e assim por diante), então uma linha não aponta para a mãe de outra conta. Nenhum papel de runtime tem `UPDATE` nas colunas de tenant nem `DELETE` nas sete tabelas; a matriz de grants por coluna, as máquinas de estado impostas por gatilho e a imutabilidade do conteúdo estão em `docs/dev/envelopes.md`.

`token_sha256` e `session_sha256` são únicos na tabela inteira, entre tenants, porque a busca do link pelo hash é global. Um `23505` por hash repetido exige o mesmo hash de 256 bits; um hash que difere num bit grava normalmente.

## Trilha encadeada

A `V11__audit_trail.sql` cria as tabelas da trilha. O guia completo, com os gatilhos, o `append` e o ator, está em `docs/dev/audit.md`.

| Tabela | Tenant | Colunas de tenant e chave |
|---|---|---|
| `audit_chain` | sim, política padrão | `organization_id`, `account_id` (nulo só no escopo `organization`), `environment`; chave primária `(environment, scope_type, scope_id)`; a cabeça de escopo `envelope` referencia `envelope (id, account_id, organization_id, environment)` |
| `audit_event` | sim, política padrão | `organization_id`, `account_id` (nulo só no escopo `organization`), `environment`; chave primária `(environment, scope_type, scope_id, seq)` |
| `audit_checkpoint` | não | `environment` sem dado de tenant; chave primária `(environment, id)` |
| `audit_checkpoint_leaf` | não | `environment` sem dado de tenant; chave estrangeira `(environment, checkpoint_id)` |

Como em `api_credential`, `account_id` nulo marca a linha da organização: a chave composta para `account` não a confere, e `organization_id` também referencia `organization (id)`. Com a política padrão, essa linha só aparece no escopo `org` da própria organização e do mesmo ambiente. As tabelas de checkpoint nasceram sem grant para os papéis de runtime; a `V15__anchor_checkpoint_job.sql` dá `SELECT` e `INSERT` só ao `app_worker`, papel do job de checkpoint (`docs/dev/anchor.md`).

`app_api`, `app_worker` e `app_seal` têm `SELECT` e `INSERT` em `audit_chain` e em `audit_event`, e `UPDATE` só em `last_seq` e `last_hash` de `audit_chain`. Nenhum `UPDATE`, `DELETE` nem `TRUNCATE` em `audit_event`; um gatilho recusa os três para todo papel, inclusive o dono e o administrador.

## Estatísticas do planejador

O `ANALYZE` copia amostras de cada coluna para `pg_statistic`, e a visão `pg_stats` as mostra a quem tem `SELECT` na coluna, salvo quando a tabela tem RLS ativa para quem consulta: no PostgreSQL 18 a visão filtra por `has_column_privilege` e por `relrowsecurity = false OR NOT row_security_active(...)`, e `pg_statistic` não tem `SELECT` para os papéis de runtime. Nas tabelas de tenant a RLS é forçada, e o runtime não vê nenhuma linha delas em `pg_stats`. O canal existe em tabela sem RLS com coluna sensível legível por um papel de runtime, e no que o dono e o administrador leem.

Regra: toda coluna secreta (segredo, hash de token, de sessão ou de segredo, chave embrulhada, `*_enc`, referência a PFX), pseudonimizada (HMAC, `payload` da trilha) ou com dado pessoal em claro ou mascarado (`*_masked`, destino mascarado, `external_reference`, `document.name`, `cancel_reason`, códigos e hashes da projeção do validador) nasce com `ALTER COLUMN ... SET STATISTICS 0` na migração que a cria. Coluna que já existe e já tem dado recebe também `pg_clear_attribute_stats`, numa migração nova, sem editar migração aplicada. O planejador não precisa dessas amostras: as buscas nelas são por igualdade em índice único ou vêm depois do filtro de tenant. A leitura de `pg_stats` não é revogada dos papéis de runtime.

Colunas da regra no banco principal:

| Coluna | Migração | Limpeza |
|---|---|---|
| `audit_event.payload` | `V11__audit_trail.sql`, que cria a coluna | não precisa, a coluna nasce vazia |
| `api_credential.secret_sha256` | `V11__audit_trail.sql` | `pg_clear_attribute_stats` |
| `job.lease_token` | `V11__audit_trail.sql` | `pg_clear_attribute_stats` |
| `signer.name_enc`, `signer.email_enc`, `signer.phone_enc`, `signer.email_masked`, `signer.phone_masked`, `signer.external_reference` | `V10__envelopes.sql`, que cria as colunas | não precisa |
| `envelope.external_reference`, `envelope.cancel_reason` | `V10__envelopes.sql` | não precisa |
| `document.name` | `V10__envelopes.sql` | não precisa |
| `signing_link.token_sha256`, `signing_session.session_sha256` | `V10__envelopes.sql` | não precisa |
| `idempotency_record.idempotency_key_sha256`, `idempotency_record.request_sha256` | `V13__idempotency.sql`, que cria as colunas | não precisa |
| `outbox_event.payload` | `V19__outbox_event.sql`, que cria a coluna | não precisa, a coluna nasce vazia |
| `notification.masked_destination`, `notification.provider_message_id` | `V24__notification.sql`, que cria as colunas | não precisa |

Ficam fora da regra, com o motivo na lista de exceções do teste: `audit_checkpoint.tsa_token` (carimbo público da TSA), `document.dtbs_sha256` (hash dos atributos assinados, que quem tem os bytes já conhece e que não aparece na validação pública) e `signer.key_ref` (UUID opaco da chave no keystore). Nenhuma delas é segredo, pseudônimo ou dado pessoal.

Quem cria coluna da regra acrescenta, no mesmo commit, o `SET STATISTICS 0` na migração que a cria e a linha nova na lista fixa do `StatisticsCatalogIT` e nesta tabela. O `StatisticsCatalogIT` confere que cada coluna da lista tem estatística 0 e que a lista é exatamente o conjunto de colunas com estatística 0, procura pelo nome as colunas que parecem da regra e não estão na lista (rede de segurança: uma coluna com dado pessoal e nome neutro escapa da busca, e a lista fixa continua a cargo de quem cria a coluna), confere a limpeza do que já existia (migra até a versão anterior, grava, roda `ANALYZE`, aplica a regra e vê a amostra sumir) e, como cada papel de runtime, com linhas gravadas e `ANALYZE`, encontra zero linhas das tabelas de tenant em `pg_stats`. O controle é uma tabela sem RLS com `SELECT` para o papel, que aparece em `pg_stats`: o teste vê a perda do filtro numa troca de versão do PostgreSQL. A lista cobre só o banco principal; o keystore tem a dele.

## Registro de idempotência

A `V13__idempotency.sql` cria `idempotency_record`, tabela de tenant com a política padrão. O filtro que a usa está em `docs/dev/idempotencia.md`.

| Coluna | Conteúdo |
|---|---|
| `id` | uuid do registro (UUIDv7) |
| `organization_id` | organização; chave para `organization (id)` |
| `account_id` | conta do escopo da requisição; nulo no escopo `org` |
| `environment` | `production` ou `sandbox` |
| `owner_type`, `owner_id` | dono da chave: `account` com a conta da credencial, ou `organization` com a organização |
| `method`, `route` | `POST` e o modelo da rota, como `/v1/envelopes/{id}/cancel` |
| `idempotency_key_sha256` | SHA-256 da chave recebida, `bytea` de 32 bytes; a chave em claro não é gravada |
| `request_sha256` | SHA-256 do pedido em forma canônica, `bytea` de 32 bytes |
| `resource_type`, `resource_id` | recurso que a repetição lê de novo |
| `status_http` | status da resposta original, de 200 a 299 |
| `created_at`, `expires_at` | instantes do `Clock` da aplicação, sem `DEFAULT`; `expires_at` é sempre `created_at` mais 24 horas (`CHECK`) |

Nenhuma coluna guarda corpo de requisição nem de resposta, e não há coluna de estado: a linha só existe depois do commit do efeito. Os dois hashes têm `SET STATISTICS 0`, e o `ANALYZE` não guarda amostra deles.

O índice único `(environment, owner_type, owner_id, method, route, idempotency_key_sha256)` leva o ambiente: a mesma chave da mesma organização em produção e no sandbox grava uma linha em cada um, sem `23505`.

As colunas de tenant são as do escopo em que a requisição rodou, para a linha passar pela política na transação do negócio. A credencial de conta grava `owner_type = 'account'` com `owner_id = account_id` (`CHECK`). A credencial de organização grava `owner_type = 'organization'` com `owner_id = organization_id` (`CHECK`) e `account_id` nulo no escopo `org`; quando age numa conta-alvo, a requisição roda no escopo `account` dela, e a linha leva essa conta em `account_id`. Por isso o escopo `account` de uma conta vê os registros da própria credencial de conta e os que a organização gravou agindo nessa conta, e não vê os da conta irmã nem os do escopo `org`. O escopo `org` vê todos os registros da organização no ambiente.

`app_api` tem `SELECT`, `INSERT` e `DELETE` (troca do registro vencido), sem `UPDATE` nem `TRUNCATE`. `app_worker` tem `SELECT` e `DELETE`, para a limpeza dos vencidos. `app_seal` e `app_validator` não têm acesso.

## Outbox

A `V19__outbox_event.sql` cria `outbox_event`, tabela de tenant com a política padrão, RLS forçada, `account_id` e `envelope_id` obrigatórios, a chave composta para `account` e a chave composta para `envelope (id, account_id, organization_id, environment)`, que prende o trio da linha ao do envelope. O gatilho `outbox_event_has_trail` (`SECURITY INVOKER`, `search_path` fixo) lê a trilha pela RLS de quem insere e recusa a linha sem o evento de trilha do mesmo envelope, `seq` e tipo. `app_api`, `app_worker` e `app_seal` leem e inserem, sem `dispatched_at`; nenhum papel de runtime altera, apaga ou esvazia a tabela, e o `app_validator` não tem acesso. O escritor, o payload e a conferência com a trilha estão em `docs/dev/outbox.md`.

## Notificações

A `V24__notification.sql` cria `notification`, tabela de tenant com a política padrão, RLS forçada, `account_id` e `signer_id` obrigatórios, a chave composta para `account` e a chave composta para `signer (id, account_id, organization_id, environment)`, que prende o trio da linha ao do signatário. O gatilho `notification_insert_guard` (`SECURITY INVOKER`, `search_path` fixo) recusa, com o SQLSTATE `NT001`, a linha nova que não começa em `sent` ou `failed` ou que já nasce expurgada. `app_worker` só insere. `app_api` só lê, sem `provider` e sem `provider_message_id`, e por isso `SELECT *` falha para ele. Nenhum papel de runtime altera, apaga ou esvazia a tabela, e `app_seal`, `app_validator` e `app_ops` não têm acesso. As colunas estão em `docs/dev/notificacoes.md`.

## Funções de bootstrap

As únicas consultas sem contexto de tenant passam por funções `SECURITY DEFINER` com dono `app_bootstrap`. Cada uma devolve só a identificação necessária para abrir o contexto, tem `search_path` fixo na definição (`SET search_path = pg_catalog, pg_temp`) e usa nomes qualificados no corpo. O `EXECUTE` é revogado de `PUBLIC` e concedido só aos papéis que precisam.

O `app_migrator` não é membro do `app_bootstrap` e não pode lhe passar uma função. A migração cria a função como `app_migrator` e, depois do `RESET ROLE`, o administrador troca o dono e concede ao `app_bootstrap` os privilégios de tabela que o corpo usa.

| Função | Migração | Devolve | Quem executa |
|---|---|---|---|
| `claim_jobs(text, integer, interval)` | `V2__jobs.sql`, recriada na `V6__bootstrap_and_queue_functions.sql` | id do job, organização, conta, ambiente, número da tentativa e token de lease | `app_worker`, `app_seal` |
| `resolve_credential(text)` | `V7__api_credential.sql` | id da credencial, organização, conta (nula na credencial da organização), ambiente, `secret_sha256`, escopos, `expires_at`, estado da conta (nulo na credencial da organização) e estado da organização | `app_api` |
| `list_advanced_heads(text)` | `V15__anchor_checkpoint_job.sql` | tipo e id do escopo, `seq` e hash das cabeças do ambiente pedido que nenhum checkpoint do mesmo ambiente ancorou | `app_worker` |
| `event_hash_at(text, text[], uuid[], bigint[])` | `V15__anchor_checkpoint_job.sql` | `(ord, hash)` por posição pedida, com o hash gravado do evento do ambiente pedido ou nulo; até 10.000 posições por chamada | `app_worker` |
| `list_destroyed_key_events(uuid, integer)` | `V16__list_destroyed_key_events.sql` | `key_ref` e a quantidade de eventos `signer.key_destroyed`, de todos os tenants e dos dois ambientes, em ordem de `key_ref`; sem tenant, signatário, instante nem motivo | `app_worker` |

A `resolve_credential` recebe o `key_id` e devolve só as colunas da tabela acima, sem nome, último uso, revogação, `key_id` nem segredo. Credencial revogada não devolve linha, como `key_id` desconhecido ou malformado: zero linhas, sem erro, com as mesmas colunas. Credencial expirada volta com o `expires_at`: a função não filtra pela hora do banco, e a aplicação confere a expiração com o `Clock`. O estado da conta e o da organização voltam como estão (`active` ou `deactivated`), para a aplicação decidir. O `app_bootstrap` lê só as colunas que o corpo usa: as de `api_credential`, menos nome e instantes que não a expiração e a revogação, e `id` e `status` de `account` e de `organization`.

As duas funções da âncora servem ao job de checkpoint, que lê a trilha sem contexto de tenant. Elas não devolvem tenant, conteúdo, tipo de evento, ator nem payload, e filtram pelo ambiente pedido: cabeças e eventos de `production` nunca aparecem na chamada de `sandbox`, nem o inverso. O `app_bootstrap` lê só as colunas que os corpos usam em `audit_chain`, `audit_event` e `audit_checkpoint_leaf`. O job está em `docs/dev/anchor.md`.

A `list_destroyed_key_events(p_after, p_limit)` devolve menos do que as outras: nem a identificação do tenant. Ela serve ao item 3 do verificador de destruição, que compara os eventos de destruição com as lápides do principal sem abrir contexto de tenant. Devolve os `key_ref` depois de `p_after` (nulo = do início), em ordem, até `p_limit`, de 1 a 10.000; fora disso, `AT005`. O `app_bootstrap` lê só `event_type` e `payload` de `audit_event`. O corpo usa operadores qualificados (`OPERATOR(pg_catalog.=)`), e o `BootstrapCatalogIT` confere que um operador-isca de igualdade de texto não faz entrar evento de outro tipo.

A `claim_jobs` usa o `clock_timestamp()` do banco e não recebe o instante de quem chama. O lease é conferido pelo instante resultante: `lease_until` precisa ficar depois de agora e no máximo 24 horas depois, ou a função recusa com `JQ001`.

## Funções de transição da fila

O estado de `job` (`status`, `attempts`, `run_at`, `lease_until`, `lease_token`, `last_error`, `finished_at`) muda só por função. A V6 tirou de `app_worker` e `app_seal` o `SELECT` de tabela e todo `UPDATE` em `job` e devolveu o `SELECT` por coluna, sem o `lease_token`. `SELECT *` em `job` falha para esses papéis; o código lista as colunas. Um `REVOKE` de coluna não tira o privilégio que um `GRANT` de tabela deu, por isso o caminho é revogar o de tabela e conceder por coluna.

Token de lease: cada reivindicação da `claim_jobs` grava em `job.lease_token` um uuid novo de `gen_random_uuid()` (versão 4, do gerador criptográfico do PostgreSQL) e o devolve só a quem reivindicou. Nunca UUIDv7, que é previsível em parte. Os papéis de runtime não leem a coluna. O token existe só com o job em execução, e toda transição o apaga. O código não o escreve em log, em `last_error`, em payload nem em mensagem de exceção.

| Função | Muda para | Regras |
|---|---|---|
| `complete_job(job, token, finished_at)` | `done` | `finished_at` vem do `Clock` da aplicação |
| `reschedule_job(job, token, delay, error)` | `pending` | `run_at = clock_timestamp() + delay`; atraso nulo, ou `run_at` que não fique depois de agora e no máximo 24 horas depois, gera erro `JQ002` sem mudar a linha |
| `fail_job(job, token, finished_at, error)` | `failed` | `error` com até 500 caracteres |
| `release_job(job, token)` | `pending` | Tira de `attempts` a tentativa que a reivindicação somou, sem passar de zero para baixo; `run_at` e `last_error` não mudam |

As quatro são `SECURITY DEFINER`, com dono `app_queue`, `SET search_path = pg_catalog, pg_temp`, nomes qualificados no corpo e `EXECUTE` só para `app_worker` e `app_seal`. Cada uma muda a linha só se `app.scope` for `account`, o job estiver `running` e o token conferir, e devolve se mudou. Token errado, nulo ou de uma reivindicação anterior devolve `false`. O `app_queue` não tem `BYPASSRLS` e a tabela é `FORCE`, então a política filtra pelo contexto que quem chama abriu: sem contexto, ou com o contexto de outra conta, de outra organização ou de outro ambiente, a função muda zero linhas. O escopo `org` veria a linha pela política, e a exigência de `app.scope = 'account'` na função o recusa. O `app_queue` tem `SELECT (id, status, attempts, lease_token)` e `UPDATE` só nas colunas de estado; a política não pede privilégio nas colunas de tenant. As mensagens de erro das funções são fixas, sem dado de tenant.

O teto de 1 dia do atraso é o mesmo do lease da `claim_jobs`, e as duas funções o conferem no instante resultante, nunca comparando intervalos. A comparação de intervalos do PostgreSQL conta o mês como 30 dias e o ano como 360, enquanto a soma a um `timestamptz` usa o calendário: `'-100 years 36001 days'` vale 1 dia na comparação e leva o instante a mais de 500 dias no passado. A configuração `okei.jobs.backoff-max` acima de 1 dia é recusada na subida.

A `reschedule_job` trava a linha do job (`FOR UPDATE`) antes de ler o relógio que define o `run_at`. Se outra sessão segura a linha, a função espera, e o `run_at` gravado fica depois do instante em que a trava chegou. A `complete_job`, a `fail_job` e a `release_job` não leem o relógio do banco.

A `release_job` desfaz a reivindicação de um job que não começou. O banco não sabe se o tratador começou, e quem garante isso é quem chama. Se um job começado for devolvido por engano, o token dele deixa de valer, a `complete_job` devolve `false` e a transação do tratador é desfeita. Duas devoluções simultâneas tiram uma tentativa só: a segunda espera a trava da linha e a relê já sem o token. Isso vale em `READ COMMITTED`, o isolamento que o worker usa; em `REPEATABLE READ` a segunda falharia com `40001`. O lease vencido que ninguém reivindicou de novo ainda é devolvido, porque o token continua na linha.

O job devolvido fica com o `run_at` que tinha e volta à frente da fila do tipo. Para adiar um job que não pode rodar agora, use a `reschedule_job` com atraso: com a `release_job`, ele seria reivindicado e devolvido em laço, sem espera e sem gastar tentativa.

Aplicação da V6: ela revoga o `UPDATE` de que o código anterior precisa e recria a `claim_jobs` na mesma transação, sem passo intermediário. Aplique com as instâncias de `worker` e de selo paradas e a fila drenada.

- A V6 define `SET LOCAL lock_timeout = '5s'` e trava `job`. Se outra sessão usa a tabela e a trava não chega em 5 segundos, ela desiste com erro `JQ004` (`could not lock table job within 5 seconds`), sem ficar parada nem enfileirar as outras sessões atrás dela. Pare as sessões que usam `job` e aplique de novo.
- Job em `running` com lease vencido, pelo relógio do banco, volta a `pending` dentro da V6, com o mesmo número de tentativas e `last_error = 'lease expired'`; a quantidade sai como aviso no log da migração. Com os workers parados, ninguém mais destravaria esse job.
- Job em `running` com lease ainda válido faz a V6 recusar com erro `JQ003`, e nada muda. Espere o job terminar ou o lease vencer e aplique de novo.

Fila com lease criada depois separa as mudanças em expandir, migrar e contrair.

Limite declarado: um worker com SQL arbitrário no contexto da conta continua lendo e processando o que o contexto mostra, inclusive o payload dos jobs da conta, e continua podendo chamar a `claim_jobs`, que só entrega job pendente vencido ou com lease vencido. Ele não estende nem antecipa lease, não devolve à fila job que não reivindicou e não agenda `run_at` no passado. Com o token de uma reivindicação própria, ele pode reagendar esse job por até 1 dia.

## Lista de funções SECURITY DEFINER

As únicas funções `SECURITY DEFINER` do banco estão em `okei-platform/src/test/resources/db/security-definer-functions.txt`, em duas listas: `bootstrap`, com dono `app_bootstrap`, e `transition`, com dono `app_queue`. Cada linha traz a lista, o schema, o nome, os argumentos de identidade (`pg_get_function_identity_arguments`), o dono e os papéis com `EXECUTE`.

Para acrescentar uma função à lista:

1. criar a função na migração como `app_migrator`, com `SECURITY DEFINER`, `SET search_path = pg_catalog, pg_temp` e nomes qualificados no corpo;
2. depois do `RESET ROLE`, revogar o `EXECUTE` de `PUBLIC`, concedê-lo só aos papéis que precisam e, por último, trocar o dono para o `app_bootstrap` ou o `app_queue`;
3. acrescentar a linha ao arquivo da lista;
4. acrescentar o cenário de ataque da função ao `BootstrapCatalogIT`, com o resultado esperado e o segundo nome do corpo que o ataque imita.

O `BootstrapCatalogIT` falha se o catálogo tiver uma função `SECURITY DEFINER` fora da lista, em qualquer schema fora de `pg_catalog` e `information_schema`, ou se faltar uma função listada.

## Produção e sandbox

Produção e sandbox dividem o mesmo deployment e o mesmo banco. O ambiente faz parte do tenant: cada conta é de um ambiente só, e a mesma organização tem contas nos dois. As barreiras abaixo separam os dois ambientes, e cada uma tem o teste que a prova.

### Política

Toda tabela de tenant com a coluna `environment` compara essa coluna com `app.env` no `USING` e no `WITH CHECK` da política `tenant_isolation`. No escopo `org`, a organização vê só as linhas do ambiente do contexto; no escopo `account`, a conta de um ambiente aberta com o ambiente do outro não vê nada. O `INSERT` com o ambiente diferente do contexto é recusado pelo `WITH CHECK`. A tabela `organization` não tem ambiente, porque a organização tem contas dos dois, e só o escopo `org` a vê. A `storage_location` tem ambiente e não é de tenant: guarda as rotas de storage.

### Trio

A chave estrangeira composta `(account_id, organization_id, environment)` para `account (id, organization_id, environment)` recusa gravar a conta de um ambiente com o `environment` do outro, com `23503`, mesmo para quem ignora a RLS.

A `V14__file_storage_location_environment.sql` faz o mesmo com a rota de storage: `storage_location` ganha `UNIQUE (id, environment)`, e `file` referencia `storage_location (id, environment)` por `(storage_location_id, environment)`. Uma linha de `file` de sandbox não guarda a rota de produção, e o inverso: o `app_api` no escopo da conta e o administrador recebem `23503`, o mesmo erro da rota inexistente. Quem ler o objeto pela rota gravada na linha lê sempre o bucket do ambiente da linha.

### Credencial

O ambiente do escopo da requisição vem só da linha da credencial, devolvida pela `resolve_credential`. O prefixo da chave (`ak_live_` ou `ak_test_`) só confere: o prefixo trocado recebe o mesmo 401 da chave desconhecida, também com a linha no cache, e nenhum cabeçalho, parâmetro de consulta, campo do corpo ou `X-Request-Id` muda o ambiente. O cache de credenciais guarda a linha por `key_id`, com o ambiente da linha. A credencial de um ambiente recebe, para o recurso do outro, o mesmo 404 do recurso inexistente, e a credencial de organização com a conta do outro ambiente como conta-alvo recebe o 404 da conta inexistente.

### Fila

A `claim_jobs` devolve o ambiente da linha do job, e o `JobRunner` abre o escopo `account` do job com esse ambiente. O tratador vê só as linhas e os jobs do ambiente do job.

### Rota de storage

A porta de storage escolhe o bucket pelo par (ambiente, classe), em `storage_location`, e não tem bucket padrão: sem rota para o par, a operação falha e nada é gravado. Os buckets seguem o padrão `okei-<ambiente>-<classe>`; no perfil `local` são oito, quatro de produção e quatro de sandbox, e nenhum perfil grava rota de uma classe do sandbox para um bucket de produção.

### Componente de acesso

O `EnvironmentStorageAccess`, de `tenancy.environment`, é o único chamador da `StoragePort`. Ele recebe o `TenantScope` da execução e deriva dele o ambiente, que nenhum método recebe como parâmetro. A chave do objeto começa pelo ambiente, com o valor inteiro (`production` ou `sandbox`); o componente monta a chave assim e recusa, antes da porta, chave de outro ambiente, sem o segmento de ambiente, com o segmento abreviado, em maiúsculas ou com sufixo, e chave fora do formato da `ObjectKeys`. A recusa é uma `ObjectKeyRefusedException`, com mensagem fixa por motivo e sem a chave. O `ArchitectureTest` recusa qualquer classe fora de `tenancy.environment` e dos adaptadores de `files` que alcance a `StoragePort`, direto ou por outras classes da aplicação. A regra não pega a porta buscada por reflexão nem um cliente S3 criado à mão; esses casos ficam com a revisão de código.

### O que não atravessa

Nenhum destes alcança o outro ambiente: linha de tabela de tenant, por leitura, escrita, listagem ou remoção; credencial e linha do cache; job e o escopo em que ele roda; objeto de storage, pela chave ou pela rota; URL pré-assinada de PUT, que o storage recusa com outro bucket ou outra chave no caminho. O log e os rótulos de métrica das requisições entre ambientes não trazem rótulo de recurso, conta, organização nem `key_id`.

Limite declarado: um papel de runtime com SQL arbitrário pode trocar `app.env` com `set_config` na própria transação, como pode montar qualquer contexto (seção "Contexto de tenant"). A troca mostra só as linhas do ambiente novo da mesma organização, nunca as de outra organização, e o `TenantContext` da aplicação recusa escopo de outro ambiente na mesma transação com `SCOPE_CHANGED`.

### O que uma mudança futura prova

Toda tabela de tenant nova com `environment` entra na lista fixa do `EnvironmentCatalogIT`, com a condição de ambiente na política e a chave composta. Toda rota nova da API com recurso entra na suíte que confere o 404 entre ambientes. Todo módulo que grava objeto usa o `EnvironmentStorageAccess`, com a chave montada por ele. Todo cache ou chave de idempotência novo inclui o ambiente na chave e prova, com o mesmo valor nos dois ambientes, que um não serve o outro.

### Verificação

`SandboxIsolationIT` (pela cadeia real da API, num Tomcat de uma thread, e por um worker `app_worker` no mesmo banco) confere o 404 igual ao do recurso inexistente em leitura, escrita, listagem e remoção nos dois sentidos, com o controle de 200 no próprio ambiente; a credencial de organização com a conta do outro ambiente; os valores forjados em cabeçalho, consulta, corpo e `X-Request-Id`; o prefixo trocado; o cache com as duas credenciais de mesmo nome; a troca de ambiente na transação recusada; o job de cada ambiente no próprio escopo; e o log e as métricas sem valor de tenant.

`EnvironmentCatalogIT` confere, com a lista fixa das tabelas com `environment` e iscas numa transação desfeita (tabela nova sem política nem chave, política sem a condição de ambiente, chave removida), que cada tabela tem a condição e a chave, e que `file` tem a chave composta para a rota de storage; e, como `app_api` e `app_worker` com SQL direto, o isolamento entre os ambientes no escopo `org` e no `account`, o `WITH CHECK`, o trio e o contexto montado à mão com `set_config`.

`EnvironmentKeyPrefixTest` confere o prefixo com um corpus fixo, e `EnvironmentStorageAccessTest` confere o componente com uma porta espiã e um corpus fixo de chaves. `EnvironmentStorageIT`, no SeaweedFS do Compose, confere o bucket de cada ambiente nas quatro classes, a ausência com o escopo do outro ambiente, a URL pré-assinada e a falta de rota. `StorageRoutingIT` confere as rotas de cada perfil.

## Verificação

`RlsCatalogIT` confere no catálogo:

- as tabelas de tenant são as de uma lista fixa no teste, e as que têm `account_id` também; quem cria tabela de tenant acrescenta a linha;
- toda tabela de tenant tem `relrowsecurity` e `relforcerowsecurity`;
- toda tabela de tenant tem uma única política, `tenant_isolation`, permissiva, para todos os comandos e todos os papéis, com `USING` e `WITH CHECK` iguais à expressão da variante dela (padrão, `account` ou `organization`). A expressão de cada variante fica fixa no teste, nunca lida das migrações: o teste cria uma política de referência com esse texto numa transação desfeita e compara a saída do `pg_get_expr`. Iscas cobrem política sem a condição de `app.xact_id`, segunda política permissiva, política `RESTRICTIVE`, `WITH CHECK` ausente, `ELSE true` no `CASE` do escopo, política só de `SELECT` ou só para um papel e tabela só com `organization_id` e sem RLS;
- toda tabela de tenant com `account_id` tem a chave composta para `account (id, organization_id, environment)`, validada; onde `account_id` aceita nulo, e na própria `account`, há também `organization_id` para `organization (id)`. Uma isca tira o `WITH CHECK` e as duas chaves de `api_credential`, numa transação desfeita;
- nenhum papel de runtime tem `UPDATE` em `organization_id`, `account_id` ou `environment` de tabela de tenant, nem no `id` de `organization` e de `account`;
- em `organization` e `account`, os papéis de runtime têm exatamente a matriz de grants fixa no teste: `SELECT` para `app_api`, `app_worker` e `app_seal`, e nada para o `app_validator`; em `idempotency_record`, a matriz descrita em "Registro de idempotência"; em `outbox_event`, a matriz descrita em "Outbox", com uma isca de `UPDATE (dispatched_at)`, de `DELETE` e de leitura pelo `app_validator`; em `notification`, a matriz descrita em "Notificações", com uma isca de `UPDATE (status)` e de leitura pelo `app_worker`, de `INSERT` pelo `app_api` e de leitura pelo `app_validator`;
- nenhum papel de runtime é dono de tabela, visão ou sequência, nem tem `TRUNCATE` em tabela de tenant;
- o `app_ops` tem exatamente a matriz fixa no teste, em tabela, coluna e função, e os papéis de runtime leem só `id` e `status` de `operator`; uma isca para cada mutação da matriz (privilégio de tabela em `operator`, `SELECT` em `api_credential`, `EXECUTE` de função de bootstrap, `INSERT` em `organization` para o `app_api`, `BYPASSRLS` do `app_ops`);
- toda relação da aplicação, salvo o histórico do Flyway, é do `app_migrator`, e toda função é do `app_migrator`, do `app_bootstrap` ou do `app_queue`;
- atributos dos papéis, inclusive o `app_queue` sem login e sem `BYPASSRLS`; nenhum papel de runtime nem o `app_migrator` é membro, direto ou por herança, de papel com `SUPERUSER`, `BYPASSRLS`, `CREATEROLE`, `CREATEDB` ou `REPLICATION`, do `app_bootstrap`, do `app_queue`, do `app_migrator`, do dono do banco corrente (`datdba`) ou de dono de schema, relação ou função da aplicação; e ausência de valores `app.*` ou `row_security` gravados por papel. A isca do dono do banco passa o banco a um papel sem atributo e o schema `public` ao `app_migrator`, numa transação desfeita;
- cada papel tem exatamente a filiação da lista do código (`ExpectedRoleMemberships`), só o administrador que migra é membro do `app_migrator`, do `app_bootstrap` e do `app_queue`, com `SET` e `INHERIT`, e só esses três papéis têm `CREATE` no schema `public`;
- as migrações rodam num segundo banco do mesmo cluster e dão ao `app_api` e ao `app_bootstrap` o atributo que falta; com um atributo a mais no `app_api`, elas falham e não o tiram. Uma migração de teste no padrão acima cria objetos com dono `app_migrator`.

`BootstrapCatalogIT` confere a lista de funções `SECURITY DEFINER` contra o catálogo, com iscas para função nova, sobrecarga de função listada, a mesma assinatura em outro schema, função de extensão, função temporária de uma sessão de runtime e função listada removida ou tornada `SECURITY INVOKER`. Confere também o dono, o `EXECUTE` e o `search_path` de cada função listada, com iscas para `search_path` ausente, com `public` na frente ou com `pg_temp` antes de `pg_catalog`; as colunas devolvidas pela `claim_jobs` e pela `resolve_credential`; o `EXECUTE` da `resolve_credential` só para `app_api`, com `42501` para `app_worker`, `app_seal`, `app_validator` e `app_migrator`; e que nenhum papel de runtime é dono de função. O ataque ao `search_path` roda com o papel que executa cada função (`app_worker` nas da fila, `app_api` na `resolve_credential`): cria funções-isca com o nome de `clock_timestamp` e de um segundo nome do corpo de cada função (`gen_random_uuid` na `claim_jobs`, `current_setting` nas de transição, e na `resolve_credential` um operador `=` entre textos sempre verdadeiro), uma vez no `pg_temp`, com `pg_temp, public` no `search_path`, e outra no `public`, com `public` antes de `pg_catalog`. Cada função devolve o mesmo resultado de uma sessão sem o ataque. O PostgreSQL nunca procura função no `pg_temp` por nome sem schema; a variante do `public` é a que alcança um corpo sem `search_path` fixo e com nome sem schema.

`QueueTransitionIT` confere a matriz de grants de coluna de `job` por papel, a recusa de `SELECT lease_token` e de `SELECT *` para `app_worker` e `app_seal`, o ataque de um worker com SQL no contexto da conta contra o job que outro worker roda, o token errado, nulo ou de reivindicação anterior em cada função, os limites do atraso, as mensagens de erro sem dado de tenant, o contexto ausente, de conta irmã, de outra organização, de outro ambiente e de escopo `org`, a recusa do `EXECUTE` para `app_api`, `app_validator`, `app_migrator` e `PUBLIC`, o token versão 4 novo a cada reivindicação e parâmetros de texto com SQL tratados como valor.

As tabelas-isca dos outros testes ficam fora do catálogo que o `RlsCatalogIT` varre: cada teste sobe o próprio contêiner, e a do `TenancySchemaIT` também tem a chave composta.

`CredentialSchemaIT` cria três organizações, uma desativada, com contas irmãs, uma conta desativada, produção e sandbox, e credenciais pelo gerador de produção: de conta, de organização, revogada, expirada e com expiração futura. Confere as colunas fixas de `api_credential` e as de texto; o hash com 32 bytes, o formato e a unicidade do `key_id` e o `accounts:manage` recusado na credencial de conta; que o segredo, a chave e os bytes do segredo não estão em nenhuma coluna de nenhuma tabela, com o hash e o `key_id` achados como controle e uma isca que copia o segredo para o nome; como `app_api`, o escopo `account` só com as credenciais da conta, o `org` com as da organização no ambiente, produção e sandbox separados, zero linhas sem contexto ou com contexto incompleto, e a recusa da escrita fora do contexto; a conta de outra organização e a de outro ambiente recusadas com o mesmo erro da conta inexistente; o `SELECT` do hash recusado e a matriz de privilégios fixa; e, na `resolve_credential`, as colunas e os valores de cada estado, a mesma resposta vazia para revogada, desconhecida e entradas malformadas, o ambiente igual ao prefixo da chave, a função ignorando o contexto de quem chama e a recusa aos outros papéis.

`TenantContextFunctionIT` cria uma tabela-isca num schema de teste, com a política acima, e confere zero linhas sem contexto ou com contexto incompleto, isolamento entre contas irmãs, organizações e ambientes, recusa de escrita fora do contexto, contexto sem a marca da transação ou com a marca de outra, conexão reaproveitada do pool, `app.*` gravado na sessão que volta na conexão reaproveitada sem dar acesso, e as combinações que a função recusa.

`TenancySchemaIT` cria duas organizações, contas irmãs de produção e uma conta de sandbox, e uma tabela-isca no padrão com a chave composta. Confere, como `app_api`, `app_worker` e `app_seal`, zero linhas em `organization` e `account` sem contexto ou com contexto incompleto, e a recusa do `INSERT` pelo `WITH CHECK` nesses casos; contas irmãs, organizações e ambientes que não se veem; o escopo `account` sem nenhuma linha de `organization`; o contexto com a organização de uma e a conta de outra, aceito pela função e sem nenhuma linha; ambiente malformado; os valores aceitos e os padrões das colunas; e o `job` com conta de outra organização recusado pela chave com o mesmo erro da conta inexistente. Para exercitar o `WITH CHECK`, o teste concede `INSERT` ao papel numa transação desfeita.

`TenantContextIT` sobe a aplicação com a configuração automática real, como `app_api`, e confere as duas barreiras em testes separados: zero linhas sem contexto no banco e recusa do repositório de tenant sem escopo, antes do SQL. Confere também a conexão reaproveitada de um pool de uma conexão depois de commit, rollback e exceção, e depois de um repositório-isca que grava `app.*` na sessão; as validações do escopo e a recusa do banco; contas irmãs, organizações e ambientes; a recusa sem transação ativa e a leitura em transação somente leitura; a reabertura com o mesmo escopo e com escopo diferente; a `REQUIRES_NEW` com e sem o `TenantContext`; o método de repositório com `@Transactional` próprio em `REQUIRES_NEW` e `NOT_SUPPORTED`; os ganchos depois do commit e do rollback, por listener transacional e por sincronização, ordenados antes da marca; a transação nova aberta dentro desses ganchos, que não devolve a marca, e a aberta antes do commit, que devolve; o `TenantContext` chamado no `afterCompletion` depois de uma transação nova, que não abre contexto, não grava e não deixa outro tenant visível ao SQL direto; a thread reaproveitada, as tarefas assíncronas e as threads virtuais sem escopo; oito threads com quatro contas de duas organizações em 800 transações, conferidas por dado; e as mensagens e o log JSON dos caminhos de erro sem identificador de tenant nem SQL.

`TenantJobIT` roda jobs pela fila como `app_worker`, com pool de uma conexão: o tratador lê só a linha da conta do job; dois jobs de organizações diferentes, na mesma conexão e na mesma thread, não herdam nada; o tratador que lança exceção não deixa contexto para o job seguinte; o job com ambiente inválido não chega ao tratador; e a reivindicação roda sem contexto.

`EnvelopeTenantIsolationIT` cria uma linha em cada tabela do envelope na conta A pelos repositórios no `TenantContext`, como `app_api`, e confere, como `app_api` e `app_worker` com SQL direto, zero linhas lidas, mudadas e apagadas e o `INSERT` recusado pela política nos contextos da conta irmã, de outra organização e da conta A em `sandbox`, com o contexto de A em produção como controle.

Os testes da trilha (`AuditImmutabilityIT`, `AuditChainHeadIT`, `AuditActorIT` e `AuditOrganizationScopeIT`) conferem, pelo papel de runtime real, a RLS de `audit_chain` e de `audit_event`: zero linhas sem contexto, a conta irmã, a outra organização e o outro ambiente sem acesso, o `WITH CHECK` na escrita fora do contexto e a linha da organização só no escopo `org`.

`SchemaConstraintsIT` confere as colunas fixas de `idempotency_record`, a lista fixa das colunas de texto e binárias (nenhuma de corpo nem de estado), os índices, o `23505` de duas linhas iguais com a mesma chave aceita em produção e no sandbox, as iscas de cada `CHECK` e a ausência dos dois hashes em `pg_statistic` depois do `ANALYZE`. `RlsCatalogIT` confere a matriz de grants da tabela, com uma isca de `UPDATE (resource_id)` para `app_api`, e uma isca sem RLS forçada, sem `WITH CHECK` e sem as duas chaves. `IdempotencyAttackIT` ataca a tabela por SQL direto como `app_api`.

Toda migração que cria tabela de tenant precisa manter esses testes verdes.
