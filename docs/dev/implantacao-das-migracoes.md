# Implantação das migrações

O banco principal e o keystore têm cada um a sua cadeia de migrações do Flyway: `db/migration` e `db/keystore`, com históricos separados. A cadeia é a mesma em todo banco, local, de teste e gerenciado. Quem migra é o administrador do banco, e ele não precisa ser superusuário. Este guia diz o que ele precisa ter, o que as migrações criam, alteram e só conferem, e o que cada falha quer dizer.

## Pré-condições do administrador do banco principal

| Pré-condição | Por quê |
|---|---|
| Dono do banco | O `REVOKE CREATE ON SCHEMA public FROM PUBLIC` e as concessões no schema dependem da posse. A V1 confere a posse antes de tudo. |
| `CREATEROLE` | A V1, a V6 e a V22 criam os papéis da aplicação. |
| `BYPASSRLS` | O `app_bootstrap` tem `BYPASSRLS`, e só quem tem o atributo o dá a outro papel. |

`SUPERUSER` não é preciso, e fora do ambiente local o administrador não pode tê-lo, nem ter `SET` ou `ALTER SYSTEM` no parâmetro `session_replication_role`, direto ou por filiação. Com qualquer um deles, uma sessão grava sem disparar os gatilhos. O `worker` confere isso no dono do banco, nos membros diretos do `app_migrator` e nos papéis da aplicação, e acusa o desvio no item `role` (`docs/dev/gatilhos-do-banco.md`).

O administrador do Compose local e o dos contêineres de teste são superusuários, e a mesma cadeia passa com eles. No ambiente local o `worker` sobe e registra `main_trigger_changed: table none fails role`, que ali é esperado.

Critério de escolha do ambiente de banco: o administrador que ele entrega precisa receber esses atributos e a posse do banco, sem superusuário e sem o privilégio no `session_replication_role`, próprio ou de um papel do ambiente de que ele seja membro, e nenhum papel interno do ambiente pode ser membro dos papéis donos que ele cria. Se um ambiente não atender, ele não serve sem uma revisão da arquitetura. Para conferir os membros antes da escolha, aplique as migrações num banco de teste do ambiente e rode a consulta de "Quem concedeu uma filiação".

## Pré-condições do administrador do keystore

| Pré-condição | Por quê |
|---|---|
| Dono do banco do keystore | O `CONNECT` tirado de `PUBLIC` e dado aos papéis do keystore depende da posse. A V1 do keystore confere a posse antes de tudo. |
| `CREATEROLE` | A V1 e a V3 do keystore criam os três papéis `ks_*`. Nenhum deles tem `BYPASSRLS`, e o administrador também não precisa dele. |
| Repassar `EXECUTE` em `pg_switch_wal()` e em `pg_ls_waldir()` | A V8 do keystore concede as duas ao `ks_maintainer`, para o ciclo de WAL. |
| Repassar o papel `pg_checkpoint` | A V8 o concede ao `ks_maintainer`, para o `CHECKPOINT` do ciclo. |

`SUPERUSER` também não é preciso. Num PostgreSQL sem alteração, os três direitos de WAL são de um superusuário, que os dá assim, com o nome do administrador no lugar de `keystore_admin`:

```sql
-- no banco do keystore: o direito de uma função vale só no banco em que foi dado
GRANT EXECUTE ON FUNCTION pg_catalog.pg_switch_wal() TO keystore_admin WITH GRANT OPTION;
GRANT EXECUTE ON FUNCTION pg_catalog.pg_ls_waldir() TO keystore_admin WITH GRANT OPTION;
-- vale no cluster inteiro
GRANT pg_checkpoint TO keystore_admin WITH ADMIN TRUE, INHERIT FALSE, SET FALSE;
```

Com essas opções, o administrador só repassa o `pg_checkpoint` e não roda `CHECKPOINT` ele mesmo. Nas duas funções, o PostgreSQL não separa o direito de repassar do direito de executar.

## Antes da primeira migração de um banco novo

As migrações não olham o privilégio padrão nem a configuração por papel que já estavam no banco. Um `ALTER DEFAULT PRIVILEGES` anterior à V1 dá a um papel privilégio em toda tabela que a cadeia cria, sem nenhum aviso. Confira as duas coisas em cada banco, o principal e o do keystore, antes de migrar:

```sql
-- privilégio padrão: nenhuma linha
SELECT pg_get_userbyid(defaclrole) AS de_quem, defaclobjtype AS objeto, defaclacl AS privilegios
  FROM pg_default_acl;
-- configuração por papel
SELECT coalesce(r.rolname, 'todos') AS papel, coalesce(d.datname, 'todos') AS banco, s.setconfig
  FROM pg_db_role_setting s
  LEFT JOIN pg_roles r ON r.oid = s.setrole
  LEFT JOIN pg_database d ON d.oid = s.setdatabase;
```

O `pg_default_acl` precisa estar vazio. Se não estiver, tire o privilégio com `ALTER DEFAULT PRIVILEGES ... REVOKE`, como quem o deu. No `pg_db_role_setting`, nenhum papel da aplicação aparece, com uma exceção: num cluster em que outro banco já migrou, os papéis de runtime trazem `statement_timeout` e `idle_in_transaction_session_timeout`, e o `ks_app`, também `lock_timeout` e `plan_cache_mode`, gravados pelas migrações. Outra configuração sai com `ALTER ROLE ... RESET`.

Depois de migrar, o `pg_default_acl` tem uma linha por banco, a das V1, que tira de `PUBLIC` o `EXECUTE` das funções do `app_migrator` e do `ks_migrator`.

## O que as migrações fazem com cada papel

Papéis são objetos do cluster, e a mesma cadeia roda em mais de um banco dele. Para cada papel, a migração:

1. cria o papel com os atributos dele, se ele não existe. Outro banco do cluster pode criar o mesmo papel ao mesmo tempo; a recusa chega como `unique_violation`, e a migração segue com o papel que o outro criou;
2. recusa o papel que já existe com um atributo a mais que amplia poder: `SUPERUSER`, `REPLICATION`, `BYPASSRLS`, `CREATEROLE`, `CREATEDB`, ou `LOGIN` no `app_bootstrap` e no `app_queue`, que não conectam. A migração falha com `role <papel> has the <atributo> attribute; remove it before this migration` e não tira o atributo, mesmo que quem migra possa tirá-lo: alguém o deu, e quem opera o banco precisa saber por quê;
3. confere a filiação, sem alterar. Nenhum papel da aplicação é membro de outro papel, e a única exceção é o `ks_maintainer`, membro do `pg_checkpoint`. Uma filiação a mais falha com `role <papel> is a member of <outro>; remove the membership before this migration`. Um `app_api` membro do `app_migrator`, por exemplo, assumiria o dono das tabelas e tiraria a RLS forçada;
4. dá o atributo que só falta: `LOGIN` num papel que conecta, ou `BYPASSRLS` no `app_bootstrap`. Antes do `ALTER ROLE`, o log do Flyway traz o aviso `role <papel> lacks the <atributo> attribute; this migration adds it`. Um papel desligado de propósito com `NOLOGIN` volta a conectar quando as migrações rodam num banco novo do cluster. Se nada falta, não há aviso nem `ALTER ROLE`.

As mensagens nomeiam o papel e o atributo, sem senha. A lista das filiações esperadas fica em `ExpectedRoleMemberships`, no módulo `shared`; o build recusa uma migração com lista diferente.

A migração não define senha. O ambiente cria a senha de cada papel de login e a injeta.

## Filiações do administrador

Quem cria um papel sem ser superusuário recebe do PostgreSQL só o direito de administrá-lo. As migrações precisam de mais, e se concedem o que falta:

| Papel | Opções | Para quê | Onde |
|---|---|---|---|
| `app_migrator` | `SET TRUE, INHERIT TRUE` | Assumir o papel com `SET LOCAL ROLE` e agir como dono do que ele criou | V1 |
| `app_bootstrap` | `SET TRUE, INHERIT TRUE` | Passar a ele as funções de bootstrap e, depois, dar e tirar o `EXECUTE` delas | V1 |
| `app_queue` | `SET TRUE, INHERIT TRUE` | O mesmo, com as funções de transição da fila | V6 |
| `ks_migrator` | `SET TRUE, INHERIT TRUE` | O mesmo que o `app_migrator`, no keystore | V1 do keystore |

O `app_bootstrap` e o `app_queue` têm também `CREATE` no schema `public`, porque o PostgreSQL o exige do novo dono de uma função. Os dois são `NOLOGIN`, e só o administrador que migra é membro deles. A herança não dá ao administrador acesso novo a dado: ele já herda o `app_migrator` e já tem `BYPASSRLS`.

### Custódia da credencial do administrador

Essas filiações são permanentes. Nenhuma migração as revoga no fim, porque a seguinte precisa delas, e o administrador também administra todo papel que criou. Na prática, a credencial dele equivale à posse de todas as tabelas e funções da aplicação. Quem a tem pode reescrever o corpo das funções `SECURITY DEFINER`, como a `resolve_credential` e a `claim_jobs`, que os papéis de runtime executam. No keystore vale o mesmo com o `ks_migrator` e a `destroy_signer_key`.

O banco não limita esse uso. O controle é a custódia: a credencial do administrador só entra no passo que aplica as migrações, com acesso restrito a quem o roda. Fora do ambiente local, nenhum processo da aplicação precisa dela.

O `RlsCatalogIT` e o `KeystoreMigrationIT` conferem essas filiações pelo catálogo e recusam um membro a mais em qualquer papel da aplicação. No banco implantado, quem confere os membros dos papéis donos é a subida de cada processo (seção "Conferência na subida dos processos").

### Suspeita de vazamento da credencial

Trocar a senha do administrador, ou desativá-lo com `NOLOGIN`, não encerra o acesso. Um papel criado com a credencial continua conectando, com os atributos e a filiação que recebeu, e uma sessão aberta continua aberta. Um papel desses, com `BYPASSRLS` e membro do `app_migrator`, lê a `api_credential` inteira. A credencial também troca a senha dos papéis da aplicação, então o intruso pode estar conectado como um deles. Faça os passos abaixo, nesta ordem, em cada cluster, o do banco principal e o do keystore, como superusuário.

1. Troque a senha do administrador e, depois, encerre as sessões dele com `pg_terminate_backend`.
2. Liste os papéis do cluster:

   ```sql
   SELECT r.rolname AS papel,
          r.rolname = ANY (ARRAY[
            'app_migrator', 'app_api', 'app_worker', 'app_seal', 'app_validator',
            'app_bootstrap', 'app_queue', 'app_ops', 'ks_migrator', 'ks_app', 'ks_maintainer'
          ]) AS esperado,
          r.rolcanlogin AS conecta,
          concat_ws(', ',
            CASE WHEN r.rolbypassrls THEN 'BYPASSRLS' END,
            CASE WHEN r.rolcreatedb THEN 'CREATEDB' END,
            CASE WHEN r.rolcreaterole THEN 'CREATEROLE' END,
            CASE WHEN r.rolreplication THEN 'REPLICATION' END,
            CASE WHEN r.rolsuper THEN 'SUPERUSER' END) AS atributos,
          ARRAY(SELECT g.rolname
                  FROM pg_auth_members m JOIN pg_roles g ON g.oid = m.roleid
                 WHERE m.member = r.oid ORDER BY 1) AS membro_de,
          ARRAY(SELECT c.rolname
                  FROM pg_auth_members m JOIN pg_roles c ON c.oid = m.member
                 WHERE m.roleid = r.oid AND m.grantor = 10 AND m.admin_option
                 ORDER BY 1) AS criado_por
     FROM pg_roles r
    WHERE r.oid >= 16384 -- fora os papéis do próprio PostgreSQL
    ORDER BY esperado, papel;
   ```

   Todo papel com `esperado` falso precisa de explicação, e só o administrador tem uma pronta. Decida por essa coluna: `criado_por` ajuda, mas fica vazia quando quem criou era superusuário ou já foi apagado. Nos papéis esperados, `app_bootstrap` e `app_queue` não conectam, só o `app_bootstrap` tem atributo (`BYPASSRLS`), e só o `ks_maintainer` é membro de outro papel (`pg_checkpoint`).
3. Desative todos os papéis sem explicação numa transação só. Um a um, o que ainda está conectado religa o `LOGIN` do que já foi desativado; o `NOCREATEROLE` tira dele esse poder. Se a lista mostrar que o `app_bootstrap` ou o `app_queue` conecta, ponha `NOLOGIN` nele aqui também:

   ```sql
   BEGIN;
   ALTER ROLE papel_estranho NOLOGIN NOCREATEROLE;
   ALTER ROLE outro_papel_estranho NOLOGIN NOCREATEROLE;
   COMMIT;
   ```

   Só então encerre as sessões de todos eles:

   ```sql
   SELECT pg_terminate_backend(pid) FROM pg_stat_activity
    WHERE usename = ANY (ARRAY['papel_estranho', 'outro_papel_estranho']);
   ```

4. Troque a senha de todos os papéis de login da aplicação e, depois, encerre as sessões deles. A senha nova sozinha não derruba quem já conectou com a antiga. A aplicação cai junto neste passo e reconecta quando os processos sobem com a senha nova:

   ```sql
   SELECT pg_terminate_backend(pid) FROM pg_stat_activity
    WHERE usename = ANY (ARRAY[
      'app_migrator', 'app_api', 'app_worker', 'app_seal', 'app_validator',
      'app_bootstrap', 'app_queue', 'app_ops', 'ks_migrator', 'ks_app', 'ks_maintainer'
    ]);
   ```

5. Em cada banco do cluster, veja o que cada papel estranho possui:

   ```sql
   SELECT pg_describe_object(classid, objid, objsubid) AS objeto
     FROM pg_shdepend
    WHERE refclassid = 'pg_authid'::regclass
      AND refobjid = 'papel_estranho'::regrole
      AND deptype = 'o'
      AND dbid IN (0, (SELECT oid FROM pg_database WHERE datname = current_database()));
   ```

   Devolva o objeto da aplicação ao dono dele com `ALTER ... OWNER TO`. O `DROP OWNED` do passo seguinte apaga tudo o que ainda for do papel, com os dados.
6. Remova o papel. O `DROP OWNED` roda em cada banco do cluster, e o `DROP ROLE`, uma vez, no fim. Um papel criado por outro papel estranho sai antes de quem o criou:

   ```sql
   DROP OWNED BY papel_estranho;
   DROP ROLE papel_estranho;
   ```

7. Compare o `pg_dump -s` de cada banco com o de um banco novo com as mesmas migrações. A lista só mostra papéis; função com o corpo trocado ou a mais, gatilho e concessão direta aparecem aqui. A comparação vem depois dos passos 3 e 4 porque, antes deles, o intruso ainda muda o esquema.
8. Repita a lista do passo 2. Se aparecer um papel sem explicação, volte ao passo 3.

Sem superusuário no ambiente, o administrador com a senha já trocada faz o mesmo. Antes do passo 3, ele herda cada papel estranho, um por vez, primeiro quem criou os outros:

```sql
GRANT papel_estranho TO CURRENT_USER WITH INHERIT TRUE;
```

E, para encerrar as sessões do passo 4, os papéis da aplicação que ele não herda (no keystore, `ks_app` e `ks_maintainer`):

```sql
GRANT app_api, app_worker, app_seal, app_validator, app_ops
  TO CURRENT_USER WITH INHERIT TRUE, SET FALSE;
```

Logo depois do passo 4, ele devolve essa filiação:

```sql
REVOKE app_api, app_worker, app_seal, app_validator, app_ops FROM CURRENT_USER;
```

Ele só alcança papel sobre o qual tem `ADMIN`; o que sobrar pede quem administra o cluster.

## Quem pode criar os papéis

Só o administrador que migra ou um superusuário cria os papéis da aplicação. Um administrador sem superusuário que cria um papel vira membro dele, com `ADMIN`, e não consegue desfazer essa filiação. Se ele não for o administrador que migra, um papel dono criado por ele fica com um membro a mais, e nenhum processo daquele banco sobe.

Um papel que um superusuário criou com os atributos certos passa na migração. O superusuário faz antes o que ela não pode fazer:

```sql
-- banco principal
GRANT app_migrator, app_bootstrap, app_queue TO okei_admin WITH SET TRUE, INHERIT TRUE;
GRANT app_api, app_worker, app_seal, app_validator, app_ops
  TO okei_admin WITH ADMIN TRUE, SET FALSE, INHERIT FALSE;
-- keystore
GRANT ks_migrator TO okei_keystore_admin WITH SET TRUE, INHERIT TRUE;
GRANT ks_app, ks_maintainer TO okei_keystore_admin WITH ADMIN TRUE, SET FALSE, INHERIT FALSE;
```

O `ADMIN` sobre os papéis de runtime é preciso porque as migrações gravam neles ajustes de sessão, como os prazos de `docs/dev/prazos-do-banco.md`. Ele deixa administrar o papel, sem agir como ele nem herdar os direitos dele. O papel que já tem os valores certos passa sem a concessão. Sem o `ADMIN`, a migração dos prazos falha com `has no ADMIN OPTION on` e o nome dos papéis em que falta, e o `HINT` traz o comando pronto. A mensagem é a do PostgreSQL, que nomeia o papel, sem a filiação a um papel dono (`permission denied to grant role`), para dar um atributo que falta ou, no keystore, para os primeiros ajustes do `ks_app` (`permission denied to alter role`). A que falta sobre o `app_queue` depois da V6 tem mensagem própria, na tabela de "Quando a migração falha".

## Troca do administrador que migra

O recomendado é manter o papel e trocar só a senha, com `ALTER ROLE <administrador> PASSWORD`. Se a troca é por suspeita de vazamento, siga "Suspeita de vazamento da credencial". Num banco gerenciado sem superusuário, só a senha se troca: o administrador antigo não consegue passar a posse do banco ao novo.

Trocar o papel é operação de superusuário, em todos os passos. Se quem concede for o administrador antigo, o `DROP ROLE` dele apaga as concessões, e o novo deixa de assumir os papéis donos. O administrador novo precisa antes dos atributos e direitos das pré-condições do banco dele. Faça a troca sem implantação no meio: até o fim, os papéis donos têm dois membros, e um processo que reinicia não sobe. Os que já rodam continuam.

1. No banco principal, como superusuário, com os papéis donos que já existem nele:

   ```sql
   GRANT app_migrator, app_bootstrap, app_queue TO administrador_novo WITH SET TRUE, INHERIT TRUE;
   ALTER DATABASE nome_do_banco OWNER TO administrador_novo;
   ALTER TABLE public.flyway_schema_history OWNER TO administrador_novo;
   DROP ROLE administrador_antigo;
   ```

   No keystore, como superusuário e conectado ao banco dele, há mais um cuidado. O administrador antigo tem os três direitos de WAL das pré-condições, e foi ele quem os repassou ao `ks_maintainer` na V8. O `DROP ROLE` falha enquanto essas concessões existirem. Passe a posse e dê os três direitos ao novo:

   ```sql
   GRANT ks_migrator TO administrador_novo WITH SET TRUE, INHERIT TRUE;
   ALTER DATABASE nome_do_banco OWNER TO administrador_novo;
   ALTER TABLE public.flyway_schema_history OWNER TO administrador_novo;
   GRANT EXECUTE ON FUNCTION pg_catalog.pg_switch_wal() TO administrador_novo WITH GRANT OPTION;
   GRANT EXECUTE ON FUNCTION pg_catalog.pg_ls_waldir() TO administrador_novo WITH GRANT OPTION;
   GRANT pg_checkpoint TO administrador_novo WITH ADMIN TRUE, INHERIT FALSE, SET FALSE;
   ```

   Se a V8 já foi aplicada, dê os três também ao `ks_maintainer`, para ele não os perder com o antigo. Se ela ainda não foi, pule este bloco: o administrador novo os repassa quando a aplicar.

   ```sql
   GRANT EXECUTE ON FUNCTION pg_catalog.pg_switch_wal() TO ks_maintainer;
   GRANT EXECUTE ON FUNCTION pg_catalog.pg_ls_waldir() TO ks_maintainer;
   GRANT pg_checkpoint TO ks_maintainer;
   ```

   Só então tire os do antigo e remova o papel. O `CASCADE` leva junto o que ele tinha repassado:

   ```sql
   REVOKE EXECUTE ON FUNCTION pg_catalog.pg_switch_wal() FROM administrador_antigo CASCADE;
   REVOKE EXECUTE ON FUNCTION pg_catalog.pg_ls_waldir() FROM administrador_antigo CASCADE;
   REVOKE pg_checkpoint FROM administrador_antigo CASCADE;
   DROP ROLE administrador_antigo;
   ```

   Se o `DROP ROLE` falhar, não use `DROP OWNED BY administrador_antigo` para destravá-lo. No keystore, ele tira os três direitos do `ks_maintainer`: o ciclo de WAL passa a falhar com `permission denied`, a subida dos processos não acusa, e aplicar as migrações de novo não os repõe. Se a posse ainda não tiver passado ao novo, ele também apaga a tabela `flyway_schema_history`.

   O `DROP ROLE` falha enquanto algum banco do cluster ainda depender do papel antigo, e a mensagem diz do quê.
2. Ponha o nome novo em `okei.database.migration-role` ou em `okei.keystore.migration-role`.
3. Conectado como o administrador novo, confira que ele assume cada papel dono:

   ```sql
   -- banco principal
   SET ROLE app_migrator;
   SET ROLE app_bootstrap;
   SET ROLE app_queue;
   RESET ROLE;
   -- keystore
   SET ROLE ks_migrator;
   RESET ROLE;
   ```

Confira também, com a consulta de "Quem concedeu uma filiação", que o administrador novo é o único membro dos papéis donos, e quem é membro dele.

A subida dos processos não acusa um administrador que deixou de assumir os papéis donos. Quem acusa é a próxima migração, com `permission denied to set role`.

## Quando a migração falha

| Mensagem | O que fazer |
|---|---|
| `role <administrador> does not own database <banco>; migrations must be applied by the database owner` | Passar a posse do banco a quem migra, com `ALTER DATABASE <banco> OWNER TO <administrador>`. Sem o `CREATE` no schema `public`, a recusa vem antes, na criação do histórico do Flyway (`permission denied for schema public`), pela mesma causa. |
| `permission denied to create role` | Falta um atributo ao administrador, e o detalhe da mensagem diz qual: `CREATEROLE` ou `BYPASSRLS`. |
| `tuple concurrently updated` | Bancos do mesmo cluster migraram ao mesmo tempo e alteraram o mesmo papel. A migração volta inteira: aplicar de novo, ou migrar um banco por vez. |
| `role <papel> has the <atributo> attribute; remove it before this migration` | Descobrir quem deu o atributo e por quê, e tirá-lo com `ALTER ROLE`. `SUPERUSER` e `REPLICATION` pedem um superusuário. Havendo mais de um, a mensagem traz todos. |
| `permission denied to alter role` | Falta um atributo num papel que um superusuário criou, ou o papel é o `ks_app`, e quem migra não tem `ADMIN` sobre ele. Dar o atributo como superusuário, ou fazer a concessão de "Quem pode criar os papéis". |
| `role <administrador> has no ADMIN OPTION on <papéis>; grant it before this migration` | Quem migra não pode dar o `ADMIN` a si mesmo: um superusuário, ou um papel com `ADMIN` sobre os papéis da mensagem, roda o `GRANT` que vem no `HINT`, e a migração roda outra vez. Nenhum prazo ficou gravado. |
| `permission denied to set role "<papel>"` | Quem migra não assume mais esse papel dono, em geral depois de uma troca de administrador. A migração volta inteira, sem mudar nada. Um superusuário concede de novo, com `GRANT <papel> TO <administrador> WITH SET TRUE, INHERIT TRUE`, e a migração roda outra vez. |
| `role <administrador> lacks the SET option on role app_queue; grant it before this migration` | O mesmo caso, acusado antes de a migração criar qualquer coisa. Quem migra não pode dar o papel a si mesmo: um superusuário, ou um papel com `ADMIN` sobre o `app_queue`, dá a concessão de "Quem pode criar os papéis", e a migração roda outra vez. |
| `role <papel> is a member of <outro>; remove the membership before this migration` | Descobrir quem deu a filiação e por quê, e tirá-la como em "Quem concedeu uma filiação". |
| `role ks_maintainer lacks <direito>; the WAL cycle of the keystore cannot run without it` | Ver abaixo. |

Cada migração roda numa transação: a que falha não deixa nada para trás, e a cadeia continua dela depois da correção.

### A conferência dos direitos de WAL do keystore

A `V9__wal_cycle_grants_check.sql` do keystore confere que o `ks_maintainer` executa `pg_switch_wal()` e `pg_ls_waldir()` e tem o papel `pg_checkpoint`. Ela existe porque a V8 pode terminar sem ter concedido: quando o administrador tem algum privilégio na função e não pode repassá-lo, o `GRANT` do PostgreSQL só avisa. É o caso do membro de `pg_monitor` com a `pg_ls_waldir()`.

Sem os três direitos, o ciclo de WAL do keystore não roda, e a chave destruída fica no `pg_wal` sem prazo em tempo. O ambiente não serve para o keystore até um superusuário conceder o que falta direto ao `ks_maintainer`, ou até a escolha do ambiente de banco ser revista. A V8 não roda de novo; depois da concessão, basta aplicar as migrações outra vez.

## Conferência na subida dos processos

A migração só vê o que existia quando ela rodou. Uma concessão feita depois, como um `app_api` membro do `app_migrator`, é pega na subida: cada processo lê do catálogo do PostgreSQL o papel da própria conexão (`current_user`) e recusa subir se ele tiver mais do que a lista do código prevê.

| Processo | Papel no banco principal | Papel no keystore |
|---|---|---|
| `api` | `app_api` | `ks_app` |
| `worker` | `app_worker` | `ks_app` e `ks_maintainer` |
| `seal` | `app_seal` | `ks_app` |
| `validator` | `app_validator` | não usa |
| `ops` | `app_ops` | não usa |

O que a conferência olha em cada conexão:

1. a sessão é do papel com que a conexão age. O PostgreSQL deixa entrar com um papel e agir com outro, por `options` na URL, por `ALTER ROLE ... SET role`, por `ALTER DATABASE ... SET role` ou pelo comando inicial do pool, e um `SET ROLE NONE` devolve o poder do primeiro. O `current_user`, o `session_user` e o `usename` da própria sessão em `pg_stat_activity` precisam ser iguais, ou o processo não sobe;
2. o papel é de runtime. Um administrador, um papel dono ou um papel desconhecido não serve;
3. o papel não é membro direto (`pg_auth_members`) de outro papel, com qualquer opção da concessão. A lista é a mesma das migrações e do teste de catálogo, em `ExpectedRoleMemberships`: vazia para todos, menos para o `ks_maintainer`, que é membro só do `pg_checkpoint`;
4. o papel não tem `SUPERUSER`, `BYPASSRLS`, `REPLICATION`, `CREATEROLE` nem `CREATEDB`;
5. os papéis donos do banco não têm filiação nem atributo além dos que a migração dá. O `app_bootstrap` e o `app_queue` não têm `LOGIN`, e só o `app_bootstrap` tem `BYPASSRLS`. Ele precisa ter: sem o atributo, as funções que leem todos os tenants devolvem vazio, sem erro, e a fila e a âncora param sem avisar. A falta do `LOGIN` no `app_migrator` ou no `ks_migrator` passa, porque nenhum processo conecta com eles;
6. os papéis donos do banco (`app_migrator`, `app_bootstrap` e `app_queue` no principal, `ks_migrator` no keystore) só têm um membro, o administrador que aplica as migrações. Este item olha todos os membros, e por isso um papel de runtime dentro de um papel dono impede a subida de todos os processos daquele banco.

O nome do administrador vem de duas propriedades, obrigatórias fora do modo local para o processo que usa o banco. Elas levam só o nome do papel; a credencial dele continua fora dos processos:

| Propriedade | Variável de ambiente | Banco |
|---|---|---|
| `okei.database.migration-role` | `OKEI_DATABASE_MIGRATION_ROLE` | principal |
| `okei.keystore.migration-role` | `OKEI_KEYSTORE_MIGRATION_ROLE` | keystore |

O limitador de requisições do `api` tem um pool próprio, que conecta com `spring.datasource.url` e `spring.datasource.username`. A conferência lê o papel do pool principal, que `spring.datasource.hikari` pode mudar. Se o usuário ou o endereço dos dois for diferente, o `api` não sobe.

O pool principal conecta só com URL, usuário e senha. Com `spring.datasource.hikari.data-source-class-name` ou `spring.datasource.hikari.credentials-provider-class-name`, ele usaria outro endereço ou outro usuário, que a conferência não vê, e o processo não sobe.

A conferência abre uma conexão própria, que fecha em seguida, antes do servidor HTTP e das tarefas agendadas. A `OkeiApplication` e a ferramenta de operação a importam direto (`DatabaseRoleStartupConfiguration`), e `spring.autoconfigure.exclude` não a desliga: sem o pool do banco, ela conecta com as propriedades da conexão. O processo sem banco configurado não tem papel a conferir. O `okei-seal-signer` não usa banco e não tem esta conferência.

No modo local, a troca de papel na sessão, o limitador e o papel da lista são conferidos do mesmo jeito. O papel fora da lista e o banco fora do ar só escrevem um aviso no log, e sem a propriedade do administrador vale um membro só por papel dono.

Ela não confere privilégio em tabela ou função, configuração por papel, se o papel é o do perfil do processo (só a ferramenta de operação exige o `app_ops`) nem quem é membro do próprio administrador, que se vê pela consulta de "Quem concedeu uma filiação". Uma concessão feita com o processo de pé só aparece na próxima subida.

### Quando um processo recusa a subida

As mensagens começam por `Refusing to start:` e trazem só nomes de papel, de atributo e de propriedade, e o `SQLSTATE`.

| Mensagem | O que fazer |
|---|---|
| `role <papel> is a member of <outro>` | A concessão a mais veio do administrador, ou de quem usou a credencial dele. Descobrir quem a deu e por quê, revogar como em "Quem concedeu uma filiação" e subir de novo. Sem explicação, seguir "Suspeita de vazamento da credencial". |
| `role <papel> has the attribute <atributo>` | O mesmo, com `ALTER ROLE <papel> NO<atributo>`. |
| `owner role <dono> is a member of <outro>` ou `owner role <dono> has the attribute <atributo>` | O mesmo das duas linhas acima, no papel dono. |
| `owner role app_bootstrap lacks the attribute BYPASSRLS` | Descobrir quem o tirou e dar de novo, com `ALTER ROLE app_bootstrap BYPASSRLS`, por quem tem `CREATEROLE`, o próprio `BYPASSRLS` e `ADMIN` sobre o papel, ou por um superusuário. Aplicar as migrações de novo não o repõe. |
| `owner role app_bootstrap does not exist` | Conferir se o endereço é o do banco certo e se ele já recebeu as migrações. É a V1 que cria o papel. |
| `owner role <dono> has the member <papel>` | Revogar como em "Quem concedeu uma filiação", se o membro não é quem aplica as migrações. Se é, a propriedade do administrador tem outro nome. |
| `the connection to the <banco> acts as <papel> but its session belongs to <outro>` | A conexão entra com um papel e troca para outro. Conectar direto com o papel de runtime e tirar a troca de onde ela está: a URL, o pool, o papel ou o banco. |
| `spring.datasource.hikari.data-source-class-name and [...] are not supported` | Tirar as duas propriedades e conectar com `spring.datasource.url`, `username` e `password`. |
| `the rate limiter connects to the main database as <papel> and the connection pool as <outro>`, ou `have different addresses` | Deixar o usuário e a URL só em `spring.datasource`, sem outro valor em `spring.datasource.hikari`. |
| `role <papel> is not a known runtime role` | O processo está com a credencial errada. Usar a do papel de runtime dele. |
| `<propriedade> is required outside the local mode` | Definir a propriedade com o nome do papel que aplica as migrações daquele banco. |
| `the connection role of the <banco> could not be checked` | O banco não respondeu ou recusou a conexão. O `SQLSTATE` diz o motivo: `08001` é rede ou endereço, `28P01` é senha. |

### Quem concedeu uma filiação

O mesmo papel pode receber a mesma filiação de mais de uma pessoa, e o PostgreSQL guarda cada concessão com quem a fez. O `REVOKE <outro> FROM <papel>` só tira a concessão de quem o roda, e a de outra pessoa continua lá. Rodado por um superusuário, ele tira a do superusuário que inicializou o cluster. Esta consulta mostra cada concessão e quem a fez, com qualquer papel que conecte. Troque `administrador_que_migra` pelo nome do administrador daquele banco:

```sql
SELECT papel.rolname AS papel,
       membro.rolname AS membro,
       quem.rolname AS concedido_por,
       m.admin_option, m.inherit_option, m.set_option
  FROM pg_auth_members m
  JOIN pg_roles papel ON papel.oid = m.roleid
  JOIN pg_roles membro ON membro.oid = m.member
  JOIN pg_roles quem ON quem.oid = m.grantor
 WHERE papel.rolname IN ('app_migrator', 'app_bootstrap', 'app_queue', 'ks_migrator')
    OR papel.rolname = 'administrador_que_migra'
    OR membro.rolname IN (
         'app_migrator', 'app_api', 'app_worker', 'app_seal', 'app_validator',
         'app_bootstrap', 'app_queue', 'app_ops', 'ks_migrator', 'ks_app', 'ks_maintainer')
 ORDER BY papel, membro, concedido_por;
```

Depois das migrações, só aparecem o administrador que migra, como membro de cada papel dono, e o `ks_maintainer`, como membro do `pg_checkpoint`. Qualquer outra linha impede a subida, menos a que tem o administrador na coluna `papel`. Para tirar uma linha, use o nome da coluna `concedido_por`:

```sql
REVOKE papel_concedido FROM papel_membro GRANTED BY quem_concedeu CASCADE;
```

Quem roda o comando precisa ter os privilégios de `quem_concedeu`, ou ser superusuário. O `CASCADE` tira também o que o membro concedeu a outros com o `ADMIN` que recebeu; sem ele, o comando falha quando há concessões assim. Rode a consulta de novo no fim.

O comando não tira a filiação automática de quem criou o papel sem ser superusuário. Quem a concede é o superusuário que inicializou o cluster, e o criador não tem os privilégios dele. Ela aparece na consulta com `admin_option` verdadeiro e as outras duas opções falsas. No administrador que migra, ela é esperada.

Quem é membro do administrador que migra tem o poder dele e alcança por ele os papéis donos, e a subida não recusa por isso. Quem está nessa lista administra o banco, e num banco gerenciado pode haver um papel legítimo do ambiente nela. Um papel de runtime é a exceção: a filiação dele ao administrador, direta ou por outro papel, impede a subida do processo que o usa. Confira os membros do administrador antes de escolher o ambiente de banco e a cada troca de administrador, e saiba explicar cada um. A consulta só mostra a filiação direta. Para ver quem é membro de um desses membros, rode de novo com o nome dele.

O membro de um papel dono também pode ser um papel interno do ambiente, que ninguém da equipe criou. A conferência não abre exceção para ele: os processos não sobem, e a escolha do ambiente de banco precisa ser revista. Por isso a consulta roda antes dessa escolha.

## Migração publicada não muda

O Flyway guarda o checksum de cada migração aplicada e recusa a que mudou. Os blocos de papel da V1, da V6 e da V22 do banco principal e da V1 e da V3 do keystore foram corrigidos uma vez, quando só existiam bancos locais e de teste, que se recriam. A exceção vale só para essas cinco migrações e só para essa correção. Nenhuma migração publicada muda depois dela.

O `MigrationChecksumTest` fixa o SHA-256 de cada arquivo das duas cadeias, e o build recusa a edição de uma migração publicada. Quem cria uma migração acrescenta a linha dela à lista no mesmo commit.

A versão nova é sempre maior que a última publicada da cadeia. O Flyway roda sem `outOfOrder`, e num banco que já passou dela uma versão menor faz a migração falhar. As versões puladas ficam numa lista do mesmo teste, e o build recusa a volta de uma delas.

Quem tem um banco local de antes da correção vê o Flyway falhar com `Migration checksum mismatch for migration version 1` e recria o banco com `docker compose down -v`, pelo passo a passo de `docs/dev/ambiente-local.md`, seção "Checksum mismatch: recriar o banco local".

## Regras para migração nova

- Criar papel segue o bloco da V1: `unique_violation` junto de `duplicate_object`, recusa do atributo a mais que amplia poder, aviso antes de dar o que falta, filiação conferida. Nenhuma migração tira atributo de papel. O papel novo entra em `ExpectedRoleMemberships`, como papel de runtime ou papel dono, e a conferência da subida passa a olhá-lo.
- `REVOKE` e `GRANT` numa função vêm antes do `OWNER TO`, ainda como dono das tabelas, e o `OWNER TO` é a última instrução sobre ela. Assim a migração não depende da herança do novo dono.
- A migração que entrega uma função a um dono `NOLOGIN` (`app_bootstrap` ou `app_queue`) confere antes, no começo, `pg_has_role(current_user, <dono>, 'SET')`. Se der falso, ela falha com uma mensagem que nomeia o papel que falta, e o `HINT` traz o `GRANT`, quem pode rodá-lo (um superusuário ou um papel com `ADMIN` sobre o dono) e este guia. O modelo é a migração que cria a `release_job`.

O `MigrationRoleBlocksTest` confere as duas primeiras nas fontes. O `ManagedAdminMigrationIT` e o `ManagedAdminKeystoreMigrationIT` aplicam as duas cadeias com um administrador sem superusuário, em dois bancos do mesmo cluster, e rodam sobre o resultado os testes de catálogo de papéis, funções, RLS e esquema.
