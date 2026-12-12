# Isolamento entre tenants no banco

Toda tabela de tenant tem duas barreiras. A aplicação filtra pelo tenant, e o PostgreSQL aplica uma política de RLS forçada que compara as colunas da linha com o contexto aberto na transação. Este guia descreve a segunda barreira, criada pela `V1__baseline_roles.sql`.

## Papéis

| Papel | Login | Uso |
|---|---|---|
| `app_migrator` | sim | Aplica as migrações e é dono das tabelas. Nunca é usado em runtime. |
| `app_api` | sim | Runtime da API, sempre com contexto de tenant. |
| `app_worker` | sim | Runtime dos jobs, sempre com contexto de tenant. |
| `app_seal` | sim | Runtime do selo, sempre com contexto de tenant. |
| `app_validator` | sim | Runtime do validador público. Lê só a projeção pública, já mascarada. Não executa `open_tenant_context`. |
| `app_bootstrap` | não | Tem `BYPASSRLS` e é dono apenas das funções de bootstrap, as únicas consultas sem contexto de tenant. Ninguém conecta com ele. |

Nenhum papel com login tem `BYPASSRLS`, `SUPERUSER`, `CREATEROLE`, `CREATEDB` ou `REPLICATION`. Nenhum papel de runtime nem o `app_migrator` é membro, direto ou por herança, de um papel privilegiado: o administrador, o `app_bootstrap`, o `app_migrator`, qualquer papel com um desses atributos ou dono de schema, tabela ou função da aplicação. Os atributos não passam por pertencimento, mas o membro pode fazer `SET ROLE` e chegar a eles. A migração não define senha: o ambiente cria a senha e a injeta.

## Quem aplica a V1

A V1 roda com o usuário administrador do banco, que precisa de `CREATEROLE` e de `BYPASSRLS` (no contêiner de teste e no Compose local, é o superusuário da imagem `postgres:18`). Papéis são objetos do cluster: a V1 cria o papel que falta e reaplica os atributos de todos. Ela pode rodar em mais de um banco do mesmo cluster, e reaplicar `LOGIN` reativa um papel que alguém tenha desligado à mão.

Num PostgreSQL gerenciado, em que o administrador não é superusuário, ele precisa ser membro do `app_migrator` (`GRANT app_migrator TO <administrador>`) para as migrações seguintes trocarem de papel.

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

- `organization_id`, `account_id` e `environment` são copiados da conta na criação e não mudam. O `GRANT UPDATE` lista as colunas que podem mudar e deixa as três de fora; em escopo `org`, um `UPDATE` sem essa restrição conseguiria mover a linha entre contas da mesma organização.
- `ENABLE` e `FORCE ROW LEVEL SECURITY` sempre juntos. Sem o `FORCE`, o dono da tabela não passa pela política.
- Uma política por tabela, `tenant_isolation`, permissiva. Uma segunda política permissiva entraria por OR e abriria o acesso.
- Nenhum papel de runtime recebe `TRUNCATE`: a RLS não filtra `TRUNCATE`.
- Variável ausente ou vazia vira `NULL` pelo `NULLIF`, a comparação não é verdadeira e a linha não aparece. Sem contexto, a consulta devolve zero linhas, sem erro. Uma transação sem id atribuído faz `pg_current_xact_id_if_assigned()` devolver `NULL`, com o mesmo efeito.
- A comparação de `app.xact_id` com `pg_current_xact_id_if_assigned()` fica em toda política de tenant. Sem ela, um `SET app.*` de sessão vaza para as transações seguintes da conexão. Um `app.org_id` malformado, possível só por `set_config` direto, gera erro de conversão.
- Índice começando por `(organization_id, account_id)`: `current_setting` é estável na consulta, e a comparação de `organization_id` pode usar o índice.
- Função criada pelo `app_migrator` nasce sem `EXECUTE` para `PUBLIC` (privilégio padrão definido na V1). Cada migração concede o `EXECUTE` a quem precisa.
- Migração com `executeInTransaction=false` (por exemplo `CREATE INDEX CONCURRENTLY`) não aceita `SET LOCAL`. Nela, use `SET ROLE app_migrator` e `RESET ROLE`. O índice segue o dono da tabela.

## Funções de bootstrap

As únicas consultas sem contexto de tenant passam por funções `SECURITY DEFINER` com dono `app_bootstrap`. Cada uma devolve só a identificação necessária para abrir o contexto, tem `search_path` fixo na definição (`SET search_path = pg_catalog, pg_temp`) e usa nomes qualificados no corpo. O `EXECUTE` é revogado de `PUBLIC` e concedido só aos papéis que precisam.

O `app_migrator` não é membro do `app_bootstrap` e não pode lhe passar uma função. A migração cria a função como `app_migrator` e, depois do `RESET ROLE`, o administrador troca o dono e concede ao `app_bootstrap` os privilégios de tabela que o corpo usa.

| Função | Migração | Devolve | Quem executa |
|---|---|---|---|
| `claim_jobs(tipo, limite, lease)` | `V2__jobs.sql` | id do job, organização, conta, ambiente e número da tentativa | `app_worker`, `app_seal` |

## Verificação

`RlsCatalogIT` confere no catálogo:

- toda tabela com `account_id` tem `relrowsecurity` e `relforcerowsecurity`;
- nenhum papel de runtime é dono de tabela, visão ou sequência, nem tem `TRUNCATE` em tabela com `account_id`;
- toda relação da aplicação, salvo o histórico do Flyway, é do `app_migrator`, e toda função é do `app_migrator` ou do `app_bootstrap`;
- atributos dos papéis; nenhum papel de runtime nem o `app_migrator` é membro, direto ou por herança, de papel com `SUPERUSER`, `BYPASSRLS`, `CREATEROLE`, `CREATEDB` ou `REPLICATION`, do `app_bootstrap`, do `app_migrator` ou de dono de schema, relação ou função da aplicação; e ausência de valores `app.*` ou `row_security` gravados por papel;
- a V1 roda num segundo banco do mesmo cluster, e uma migração de teste no padrão acima cria objetos com dono `app_migrator`.

`TenantContextFunctionIT` cria uma tabela-isca num schema de teste, com a política acima, e confere zero linhas sem contexto ou com contexto incompleto, isolamento entre contas irmãs, organizações e ambientes, recusa de escrita fora do contexto, contexto sem a marca da transação ou com a marca de outra, conexão reaproveitada do pool, `app.*` gravado na sessão que volta na conexão reaproveitada sem dar acesso, e as combinações que a função recusa.

Toda migração que cria tabela de tenant precisa manter esses testes verdes.
