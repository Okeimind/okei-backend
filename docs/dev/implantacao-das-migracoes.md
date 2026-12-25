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

Critério de escolha do ambiente de banco: o administrador que ele entrega precisa receber esses atributos e a posse do banco, sem superusuário e sem o privilégio no `session_replication_role`, próprio ou de um papel do ambiente de que ele seja membro. Se um ambiente não os der, ele não serve sem uma revisão da arquitetura.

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

O `RlsCatalogIT` e o `KeystoreMigrationIT` conferem essas filiações pelo catálogo e recusam um membro a mais em qualquer papel da aplicação.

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

## Papéis criados por outro administrador

Um papel que já existe com os atributos certos passa, mesmo que quem migra não tenha `ADMIN` sobre ele. Se foi outro administrador que criou os papéis, ele faz antes o que a migração não pode fazer:

```sql
-- banco principal
GRANT app_migrator, app_bootstrap, app_queue TO okei_admin WITH SET TRUE, INHERIT TRUE;
-- keystore
GRANT ks_migrator TO okei_keystore_admin WITH SET TRUE, INHERIT TRUE;
GRANT ks_app TO okei_keystore_admin WITH ADMIN TRUE, SET FALSE, INHERIT FALSE;
```

O `ADMIN` sobre o `ks_app` é preciso porque a V5 e a V6 do keystore gravam ajustes de sessão nesse papel. Sem uma dessas concessões, a migração falha com a mensagem do PostgreSQL, que nomeia o papel (`permission denied to grant role` ou `permission denied to alter role`).

## Quando a migração falha

| Mensagem | O que fazer |
|---|---|
| `role <administrador> does not own database <banco>; migrations must be applied by the database owner` | Passar a posse do banco a quem migra, com `ALTER DATABASE <banco> OWNER TO <administrador>`. Sem o `CREATE` no schema `public`, a recusa vem antes, na criação do histórico do Flyway (`permission denied for schema public`), pela mesma causa. |
| `permission denied to create role` | Falta um atributo ao administrador, e o detalhe da mensagem diz qual: `CREATEROLE` ou `BYPASSRLS`. |
| `tuple concurrently updated` | Bancos do mesmo cluster migraram ao mesmo tempo e alteraram o mesmo papel. A migração volta inteira: aplicar de novo, ou migrar um banco por vez. |
| `role <papel> has the <atributo> attribute; remove it before this migration` | Descobrir quem deu o atributo e por quê, e tirá-lo com `ALTER ROLE`. `SUPERUSER` e `REPLICATION` pedem um superusuário. Havendo mais de um, a mensagem traz todos. |
| `permission denied to alter role` | Falta um atributo num papel que outro administrador criou, e quem migra não tem `ADMIN` sobre ele. Dar o atributo como quem criou o papel. |
| `role <papel> is a member of <outro>` | Descobrir quem deu a filiação e por quê, e tirá-la com `REVOKE`. |
| `role ks_maintainer lacks <direito>; the WAL cycle of the keystore cannot run without it` | Ver abaixo. |

Cada migração roda numa transação: a que falha não deixa nada para trás, e a cadeia continua dela depois da correção.

### A conferência dos direitos de WAL do keystore

A `V9__wal_cycle_grants_check.sql` do keystore confere que o `ks_maintainer` executa `pg_switch_wal()` e `pg_ls_waldir()` e tem o papel `pg_checkpoint`. Ela existe porque a V8 pode terminar sem ter concedido: quando o administrador tem algum privilégio na função e não pode repassá-lo, o `GRANT` do PostgreSQL só avisa. É o caso do membro de `pg_monitor` com a `pg_ls_waldir()`.

Sem os três direitos, o ciclo de WAL do keystore não roda, e a chave destruída fica no `pg_wal` sem prazo em tempo. O ambiente não serve para o keystore até um superusuário conceder o que falta direto ao `ks_maintainer`, ou até a escolha do ambiente de banco ser revista. A V8 não roda de novo; depois da concessão, basta aplicar as migrações outra vez.

## Migração publicada não muda

O Flyway guarda o checksum de cada migração aplicada e recusa a que mudou. Os blocos de papel da V1, da V6 e da V22 do banco principal e da V1 e da V3 do keystore foram corrigidos uma vez, quando só existiam bancos locais e de teste, que se recriam. A exceção vale só para essas cinco migrações e só para essa correção. Nenhuma migração publicada muda depois dela.

O `MigrationChecksumTest` fixa o SHA-256 de cada arquivo das duas cadeias, e o build recusa a edição de uma migração publicada. Quem cria uma migração acrescenta a linha dela à lista no mesmo commit.

A versão nova é sempre maior que a última publicada da cadeia. O Flyway roda sem `outOfOrder`, e num banco que já passou dela uma versão menor faz a migração falhar. As versões puladas ficam numa lista do mesmo teste, e o build recusa a volta de uma delas.

Quem tem um banco local de antes da correção vê o Flyway falhar com `Migration checksum mismatch for migration version 1` e recria o banco com `docker compose down -v`, pelo passo a passo de `docs/dev/ambiente-local.md`, seção "Checksum mismatch: recriar o banco local".

## Regras para migração nova

- Criar papel segue o bloco da V1: `unique_violation` junto de `duplicate_object`, recusa do atributo a mais que amplia poder, aviso antes de dar o que falta, filiação conferida. Nenhuma migração tira atributo de papel. O papel novo entra em `ExpectedRoleMemberships`.
- `REVOKE` e `GRANT` numa função vêm antes do `OWNER TO`, ainda como dono das tabelas, e o `OWNER TO` é a última instrução sobre ela. Assim a migração não depende da herança do novo dono.

O `MigrationRoleBlocksTest` confere as duas coisas nas fontes. O `ManagedAdminMigrationIT` e o `ManagedAdminKeystoreMigrationIT` aplicam as duas cadeias com um administrador sem superusuário, em dois bancos do mesmo cluster, e rodam sobre o resultado os testes de catálogo de papéis, funções, RLS e esquema.
