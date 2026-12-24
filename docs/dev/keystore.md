# Keystore, KMS local e WORM

Este guia descreve o material de chave que protege o dado pessoal do signatário: o keystore separado, a `KmsPort`, o `KeyService`, a `WormPort`, a destruição de chave com as lápides em três fontes, a união das lápides, o verificador de destruição, a reescrita diária e o que cada adaptador local prova e não prova.

## Keystore

O keystore é uma segunda instância PostgreSQL, com credenciais próprias e migrações Flyway em `okei-platform/src/main/resources/db/keystore/`. O histórico do Flyway fica no próprio banco do keystore, separado do principal, e as versões do keystore não disputam a numeração de `db/migration`. As migrações rodam com o administrador da instância, porque a V1 cria os papéis.

| Tabela | Colunas |
|---|---|
| `kek` | `version` (chave primária, a partir de 1), `wrapped_data_key`, `created_at`, `retired_at` |
| `signer_key` | `key_ref` (UUID aleatório, chave primária), `account_id`, `environment` (`production` ou `sandbox`), `wrapped_key` (60 bytes), `kek_version`, `created_at`; particionada por hash de `key_ref` em 16 partições, `signer_key_p00` a `signer_key_p15` |
| `tombstone_log` | `key_ref`, `destroyed_at`, `reason` |
| `maintenance_run` | `task` (`signer_key_rewrite` ou `wal_cycle`), `succeeded_at` (nulo até a primeira conclusão), `pending_since`, `beat`: estado das tarefas de manutenção; a reescrita por partição não grava mais na linha `signer_key_rewrite`, e a linha `wal_cycle` guarda o ciclo de WAL (V8) |
| `signer_key_rewrite` | `partition_remainder` (0 a 15, chave primária), `last_success_at`, `last_attempt_at`, `consecutive_failures`, `last_error_code`: estado da reescrita de cada partição; as 16 linhas nascem na V6 |

A V2 tira o `DELETE` direto do `ks_app` e cria a função `destroy_signer_key`; a V3 cria o papel `ks_maintainer`; a V4 tira as colunas secretas das estatísticas do planejador; a V5 cria a `maintenance_run` e os prazos de sessão do `ks_app`; a V6 particiona a `signer_key`, cria a `signer_key_rewrite` e faz o `ks_app` planejar cada comando com os valores (`plan_cache_mode = force_custom_plan`). A V7 refaz as duas `secret_column_statistics` sobre `pg_inherits`, sem travar as partições. A V8 abre a `maintenance_run` para o ciclo de WAL (`CHECK` de `task` com `wal_cycle`, `succeeded_at` nulável, `pending_since` e `beat bigint NOT NULL DEFAULT 0`, e a linha `wal_cycle`) e dá ao `ks_maintainer` os grants do WAL. Nenhuma tabela tem dado pessoal. Os instantes vêm do `Clock` da aplicação.

| Papel | Uso | Grants |
|---|---|---|
| `ks_migrator` | Dono das tabelas; nunca usado em runtime | Dono |
| `ks_app` | Runtime dos perfis `api`, `worker` e `seal` | `SELECT` e `INSERT` em `kek`, `tombstone_log` e na tabela pai `signer_key`; nada nas partições, na `signer_key_rewrite` nem na `maintenance_run`; `EXECUTE` em `destroy_signer_key`; nenhum `UPDATE` nem `DELETE`; nenhum grant de WAL nem papel predefinido |
| `ks_maintainer` | Reescrita diária da `signer_key`, no perfil `worker` | Só `MAINTAIN` em cada partição da `signer_key` (PostgreSQL 17 ou posterior), nada na pai; `SELECT` na `signer_key_rewrite` e `UPDATE` só nas quatro colunas de estado; `SELECT`, `INSERT` e `UPDATE` na `maintenance_run`; `EXECUTE` nas duas formas de `secret_column_statistics`; para o ciclo de WAL, `EXECUTE` em `pg_switch_wal()` e `pg_ls_waldir()` e o papel `pg_checkpoint`, nenhum outro papel predefinido |

Os três papéis são `LOGIN`, sem `SUPERUSER`, `BYPASSRLS`, `CREATEROLE`, `CREATEDB` nem `REPLICATION`, e a migração não define senha: o ambiente cria e injeta as três. Só os três papéis e o administrador abrem conexão com o banco do keystore (`CONNECT` revogado de `PUBLIC`). Os papéis `app_*` não existem no keystore, os `ks_*` não existem no principal, e nenhuma tabela de um banco aparece no outro. Um gatilho recusa `UPDATE`, `DELETE` e `TRUNCATE` em `tombstone_log` de qualquer papel, inclusive do dono e do administrador. O dono e o administrador ainda conseguem desligar o gatilho (`ALTER TABLE ... DISABLE TRIGGER`, `session_replication_role`); o gatilho protege do uso comum, e as outras duas fontes de lápide cobrem o resto.

O `KeystoreMigrationIT` confere, com listas fixas no teste, as colunas e os tipos, a matriz de grants (na pai e em cada partição, e por coluna na `signer_key_rewrite`), as restrições, o dono e a chave primária de cada partição, os atributos dos papéis, a separação entre os dois bancos e o gatilho do `tombstone_log`. Para o ciclo de WAL, confere as tarefas aceitas na `maintenance_run` (isca: tarefa fora da lista sai com 23514), a linha `wal_cycle`, os papéis de que cada papel do keystore é membro (o `ks_maintainer` só do `pg_checkpoint`), uma lista fixa de papéis predefinidos que nenhum deles tem (`pg_read_server_files`, `pg_read_all_data`, `pg_monitor` e outros) e as funções do `pg_catalog` com grant a papel do keystore. Pelos papéis reais: o `ks_maintainer` lista o `pg_wal`, mas `pg_read_binary_file` sobre um segmento sai com 42501; o `ks_app` recebe 42501 em `pg_switch_wal()`, `pg_ls_waldir()`, `CHECKPOINT` e na `maintenance_run`.

### Partições da `signer_key`

A `signer_key` é particionada por hash de `key_ref` em 16 partições (`PARTITION BY HASH`, módulo 16, restos 0 a 15), `signer_key_p00` a `signer_key_p15`. O motivo é a reescrita diária: o `VACUUM FULL` prende a tabela que reescreve enquanto copia, e com 16 partições ele reescreve uma partição por vez e prende só um dezesseis avos das chaves de cada vez. O número veio da revisão de arquitetura, que pediu entre 16 e 64; com 10 milhões de chaves, cada partição fica com cerca de 625 mil.

O número de partições e os nomes ficam na migração, nunca em propriedade, e mudam só por migração nova. O PostgreSQL não converte tabela comum em particionada nem muda o módulo de uma tabela particionada: a conversão é recriar a tabela. A V6 faz isso numa migração só, porque a tabela está vazia em todo ambiente, em vez de expandir, migrar e contrair. Ela confere que a `signer_key` está vazia, apaga a tabela e a cria de novo particionada, na mesma transação; com linha na tabela, ela recusa com uma mensagem que manda recriar o ambiente (`docker compose down -v`), sem `key_ref` nem chave, e nada muda. No ambiente local, rode o comando da mensagem com o projeto e as portas do clone: `docker compose --env-file .okei-local/ports.env down -v`. Mudar o número depois de haver dado exige reescrever a tabela inteira com o serviço no ar; antes de haver dado, é barato.

A conversão tocou: a tabela (apagada e criada de novo com as mesmas colunas, restrições e nomes de restrição), os grants da tabela (refeitos na pai, e o `MAINTAIN` em cada partição), o alvo de estatística e as estatísticas da `wrapped_key` (na pai e em cada partição), a `secret_column_statistics()` (refeita para a árvore de partições, com uma forma nova por partição) e o papel `ks_app` (`plan_cache_mode`). A `destroy_signer_key` resolve `public.signer_key` pelo nome na hora de rodar, não registra dependência e continuou igual: o `DELETE` dela na pai cai na partição da chave. Nenhuma chave estrangeira aponta para a `signer_key`.

Cada partição nasce com as proteções da pai: chave primária em `key_ref` (índice em cada partição), as restrições de ambiente e dos 60 bytes e a chave estrangeira para `kek` (herdadas), dono `ks_migrator`, `STATISTICS 0` na `wrapped_key`, nenhum grant ao `ks_app` e `MAINTAIN` ao `ks_maintainer`. No PostgreSQL 18, a partição criada depois não herda o alvo de estatística nem os grants da pai, e a pai com alvo diferente de 0 grava a estatística de herança (`inherited` verdadeiro) com amostras de todas as partições, mesmo com as partições em 0; por isso a V6 põe o alvo 0 explicitamente na pai e em cada partição. O privilégio padrão da V1 (só tira o `EXECUTE` de funções de `PUBLIC`) não chega às tabelas: uma partição criada depois pelo `ks_migrator` não dá nada ao `ks_app` (registrado pelo `KeystorePartitionGuardIT`).

Partição nova só existe por migração, com o mesmo bloco da V6. A partição desanexada com `DETACH PARTITION` sai da lista da reescrita e da verificação com as chaves dentro e nunca mais é reescrita; quem desanexa uma partição apaga a tabela na mesma migração. A partição criada à mão (pelo dono ou pela administração) é apontada pela verificação de partições abaixo; quem a encontrar a desfaz por migração, recriando as proteções.

A leitura por `key_ref` toca só a partição dele: o plano poda as outras, e as travas da leitura ficam na pai e nessa partição. Com comando preparado, o plano genérico (que o PostgreSQL escolhe a partir da sexta execução) trava todas as partições ao executar e espera a que está sendo reescrita; no PostgreSQL 18.7 a sexta leitura preparada de uma chave de outra partição esperou a reescrita. Por isso o `ks_app` tem `plan_cache_mode = force_custom_plan` (V6): cada execução é planejada com o valor, a poda deixa só a partição da chave, e a leitura de outra partição não espera. O `KeystorePartitionIT` mede isso com a reescrita de uma partição parada.

### Perfis e configuração

O keystore e o `KeyService` existem só nos perfis `api`, `worker` e `seal`, que importam o `application-keystore.yml` (tamanho do pool e prazo de conexão). O pool vem de `okei.keystore.datasource.url`, `.username` e `.password`, com o papel `ks_app`; ele nunca é o `DataSource` primário, não entra no health e só abre conexão na primeira consulta. Sem URL, usuário e senha, sem nenhum `KmsPort`, ou com a URL igual à do banco principal, esses perfis não sobem. No perfil `validator` não há bean nem leitura de `okei.keystore.*`, e a regra transitiva do `ArchitectureTest` recusa qualquer caminho do `validator` até a `privacy`, o keystore, a `KmsPort`, a `WormPort` ou o pacote `shared.adapters.worm`.

Com `okei.keystore.flyway.enabled=true`, a aplicação aplica as migrações de `db/keystore` na subida com o usuário de `okei.keystore.flyway.user` e `.password`. O perfil `local` liga isso com o administrador do keystore do Compose. Fora dele, as migrações do keystore rodam como um passo de implantação com o administrador da instância.

## Chave do signatário

O `KeyService` (`privacy`) gera, embrulha, desembrulha e deriva:

- `create(conta, ambiente)` gera a chave com 32 bytes de `SecureRandom` e um `key_ref` UUID aleatório (versão 4), nunca derivado de dado do signatário, embrulha com a KEK de dados ativa e grava a linha em `signer_key`;
- `subkeys(key_ref)` devolve as três subchaves, da chave em cache ou desembrulhada da linha;
- `evict(key_ref)` retira a chave do cache da instância na hora;
- `retire(key_ref)` retira de vez, usado pela destruição: depois dele, uma leitura do keystore que começou antes não grava a chave no cache.

O embrulho é AES-256-GCM com nonce aleatório de 12 bytes e tag de 16; a coluna guarda `nonce || cifrado || tag`, 60 bytes. A AAD é `key_ref || account_id || ambiente`: os 16 bytes de cada UUID e 1 byte fixo do ambiente (`0x01` para `production`, `0x02` para `sandbox`), sem separador. Uma linha copiada para outro `key_ref` ou outra conta, com a conta ou o ambiente trocados, com `key_ref` e conta trocados de lugar, com a `wrapped_key` de outro signatário ou apontando para outra KEK não abre: sai `KeyUnwrapException`, e linha ausente sai `SignerKeyNotFoundException`. As mensagens não trazem byte de chave, de `wrapped_key` nem de AAD. Falha do JDBC no keystore sai como `KeystoreAccessException`, só com a operação e o SQLSTATE e sem a causa, porque o detalhe do PostgreSQL numa violação de restrição traz a linha inteira; o pool também liga `logServerErrorDetail=false`.

A KEK de dados é gerada pelo KMS na primeira chave e guardada embrulhada em `kek`, com o contexto `okei-kek-v<versão>`; a ativa é a de maior versão sem `retired_at`. KEK aberta por outro KMS (outra chave mestra) sai `KeyUnwrapException` na etapa da KEK.

### Subchaves

HKDF-SHA256 (RFC 5869) sem sal, com o rótulo como `info` e 32 bytes de saída: `trail-hmac-v1` (HMAC da trilha), `field-enc-v1` (cifra de campo) e `image-enc-v1` (cifra de imagem). O `KeyMaterialTest` roda os casos 1 e 3 da RFC e confere que as três subchaves são diferentes entre si e da chave.

### Cache de 60 s

Dois caches em memória, com validade de 60 s contada da gravação pelo `Clock` injetado, sem renovação na leitura: a chave do signatário por `key_ref` e a KEK de dados por versão. A entrada vale em 59,999 s e some em 60 s; com a chave em cache, a leitura não vai ao keystore nem ao KMS. Uma varredura num agendador próprio, a cada segundo, remove as entradas vencidas sem esperar alguém pedir o mesmo `key_ref`. O array guardado é zerado no vencimento, na retirada, quando outra gravação o substitui e no fim da instância. Zerar é higiene de melhor esforço: a JVM pode ter copiado os bytes antes, e a cópia devolvida a quem chamou é responsabilidade de quem chamou. Cada entrada tem a própria trava: a cópia que a leitura devolve e a zeragem acontecem sob ela, e uma leitura que encontra a entrada já zerada por outra thread (substituída, retirada, varrida ou vencida) volta vazia e lê de novo do keystore. Nenhuma leitura devolve bytes zerados nem meio zerados; o `KeyCacheConcurrencyTest` e o `KeyServiceConcurrencyTest` conferem isso com leitores, gravadores, varredura e o relógio pulando o limite dos 60 s ao mesmo tempo. O `KeyServiceConcurrencyTest` aprova por correção: nenhuma chave perdida, nenhuma subchave diferente entre as leituras e um serviço novo sem cache, nenhuma subchave diferente da verdadeira em oito chaves quentes (calculada antes da corrida por um serviço sem concorrência) e nenhuma falha de leitura ou de criação. A corrida para em 10 mil chaves criadas e 100 mil leituras, depois de pelo menos 200 saltos de relógio de 61 s (um a cada 200 leituras), 500 `evict` de chave quente com leitura dela em andamento e 1 milhão de leituras de chave quente. O mínimo de leituras quentes é a margem da prova: com a cópia do cache fora da trava da entrada, a leitura quente com subchave errada apareceu perto de uma vez a cada 30 mil numa máquina carregada (média de carga entre 20 e 40), e a taxa cai quando a carga cai. Com 1 milhão, as 20 execuções com essa mutação ficaram vermelhas, com 22 a 47 leituras erradas cada e média de 31, o que deixa a chance de a mutação passar verde abaixo de uma em um milhão. Se os mínimos não chegam em 50 vezes o volume de leituras, o teste falha por cobertura; o teto de 10 min existe só contra travamento. O volume antigo (200 mil chaves e 1 milhão de leituras) roda com `-Dokei.keys.concurrency.volume=true`, fora do `verify`. A contagem de cada execução fica em `okei-platform/target/key-service-concurrency.txt`. `toString`, exceções e log nunca trazem byte de chave, de `wrapped_key`, de AAD nem da chave mestra.

## KMS

A `KmsPort` fica em `privacy`, com duas operações: `generateDataKey(contexto)` gera a KEK de dados (32 bytes) e devolve a forma em claro e a embrulhada pela chave mestra; `unwrapDataKey(embrulho, contexto)` desembrulha. O contexto é a AAD do embrulho e liga a KEK à versão dela. A chave mestra fica dentro do KMS: nenhum método a devolve, e o `toString` e as exceções (`KmsException`) não mostram bytes. Perfil `api`, `worker` ou `seal` sem nenhum `KmsPort` não sobe. O adaptador do provedor chega com a configuração de produção.

### KMS local e chave mestra

O `LocalKmsAdapter`, em `privacy.adapters.kms`, embrulha com AES-256-GCM a chave mestra de desenvolvimento, que o `scripts/dev-credentials.sh` gera em `.okei-local/kms/master.key` (32 bytes aleatórios, diretório 700, arquivo 600, nunca refeita). Ela não entra em nenhum `compose/<serviço>.env`, porque nenhum contêiner a usa. O caminho vem de `okei.kms.local.master-key-file`, uma lista separada por vírgula em que vale o primeiro arquivo que existe; o perfil `local` aponta a raiz do repositório e o diretório do módulo. O adaptador recusa subir quando o arquivo:

- está fora de `.okei-local/kms/master.key`;
- falta ou é link simbólico;
- não tem exatamente 32 bytes;
- ou o diretório `kms` dá permissão a grupo ou a outros, onde o sistema de arquivos é POSIX.

O bean existe só no modo local e só nos perfis `api`, `worker` e `seal`. Nos testes, a chave mestra nasce em código a cada execução num diretório temporário, e o `.okei-local/` do repositório nunca é lido.

## Modo local

Os adaptadores locais deste guia (KMS e WORM) só existem no modo local: perfil `local` ou `test` ativo e, junto, `okei.environment` igual a `local` ou `test` (`LocalEnvironmentGuard.isLocalMode`). Os dois são `@LocalAdapter` e `@Profile({"local", "test"})` e não repetem a regra. O `LocalEnvironmentGuard` recusa a subida em toda combinação parcial; a lista está em `docs/dev/ambiente-local.md`.

## WORM

A `WormPort` fica na raiz de `shared`, e os adaptadores, em `shared.adapters.worm`: o local, descrito abaixo, e o do provedor, descrito em `docs/dev/anchor.md`. A porta tem:

| Operação | O que faz |
|---|---|
| `putIfAbsent(chave, conteúdo)` | Grava só se a chave não existir e devolve o identificador da versão. A segunda gravação sai com `WormObjectExistsException`, e o primeiro conteúdo fica. |
| `read(chave, versão)` | Conteúdo de uma versão; vazio se a chave ou a versão não existe. |
| `list(prefixo)` | Chaves que começam pelo prefixo, em ordem, sem temporários. |
| `versions(chave)` | Versões da chave, da mais antiga para a mais nova. |
| `retention(chave, versão)` | Só leitura: modo de bloqueio e fim da retenção da versão, como o provedor reporta; vazio se a chave ou a versão não existe. |
| `bucketLock(ambiente)` | Só leitura: modo e retenção padrão do bloqueio de objeto do bucket do ambiente (`WormEnvironment`, `production` ou `sandbox`). |
| `requireValidKey(chave)` | Recusa a chave fora da regra com `InvalidWormKeyException`. |

A chave tem segmentos separados por `/`, cada um com letras minúsculas, dígitos, `.`, `_` e `-`, começando por letra ou dígito, até 512 caracteres. Barra no início ou no fim, segmento vazio, `..` e maiúsculas são recusados. A porta não tem método de apagar, de mudar retenção nem de configurar o bucket; as duas consultas só leem. O `WormPortContractTest` confere a assinatura pública da interface e dos dois adaptadores contra uma lista fixa. O adaptador local reporta o modo simulado (`SIMULATED`), sem data, nas duas consultas; ele só vale no modo local. O uso das consultas na subida do `worker` e na verificação completa está em `docs/dev/anchor.md`.

Quem lê a WORM para provar algo usa a versão mais antiga de cada chave e trata mais de uma versão como adulteração. Cada módulo monta só as chaves do próprio prefixo: `tombstones/{ambiente}/{key_ref}` na `privacy` e `checkpoints/` na `audit`.

### Adaptador local

O `LocalWormAdapter` grava num diretório: escreve um arquivo temporário em `.incoming` e cria a chave com um link físico, que falha se a chave existe. Uma queda no meio não deixa objeto parcial na chave, outra instância sobre o mesmo diretório vê os objetos e também recusa a sobrescrita, e o arquivo gravado fica só para leitura. Cada chave tem uma versão, `1`. O bean existe só no modo local e só nos perfis `api`, `worker` e `seal`; no `validator` não há bean da WORM. O diretório vem de `okei.worm.local.directory`: `.okei-local/worm` da raiz do repositório no perfil `local` (a propriedade lista a raiz e o diretório do módulo, e vale o `.okei-local` que tem o `ports.env`), resolvido como caminho absoluto e criado na primeira gravação; nos testes, um diretório temporário.

O mesmo teste de contrato roda contra o adaptador local, contra o do provedor (sobre um servidor S3 simulado e sobre o SeaweedFS do Compose) e contra um duplo de teste, só em `src/test`, que acrescenta versões a uma chave como uma gravação sem condição num bucket versionado.

O adaptador local não prova:

- imutabilidade diante de quem tem acesso ao sistema de arquivos, que apaga ou troca os arquivos;
- Object Lock em modo compliance e a retenção de cada versão;
- escrita condicional do provedor, nem a versão nova criada por gravação sem condição;
- separação por identidade, em que cada módulo só grava no próprio prefixo.

Esses pontos são conferidos no provedor real.

## Destruição de chave

A `KeyDestruction` (`privacy`, só no perfil `worker`, com o banco principal, o keystore e uma `WormPort`) destrói a chave do signatário em quatro passos, nesta ordem, cada um idempotente:

1. objeto de lápide na WORM, `tombstones/{ambiente}/{key_ref}`, com o JCS de `key_ref`, `destroyed_at` (ISO-8601 em UTC, com milissegundos) e `reason`, gravado só se a chave não existir: a destruição lista as versões antes de gravar, e com uma já lá não grava nada (o que sobra no provedor sem escrita condicional está em `docs/dev/anchor.md`);
2. no banco principal, numa transação própria, a linha de `signer_key_tombstone` com `ON CONFLICT (key_ref) DO NOTHING` e a chamada do `KeyDestructionHook`, com `COMMIT` antes do passo 3;
3. no keystore, numa transação, a função `destroy_signer_key`, que grava a lápide no `tombstone_log` e apaga a linha de `signer_key` juntas;
4. depois do `COMMIT` do keystore, a chave sai do cache da instância.

O `destroyed_at` é lido uma vez do `Clock` por quem chama, truncado em milissegundos e gravado igual nas três fontes. Os motivos são `retention` (fim da retenção), `data_subject` (pedido do titular aceito) e `controller` (decisão do controlador), iguais nas três fontes. Quando a WORM já tem a lápide, os passos 2 e 3 usam a dela: repetir a destruição com outro motivo ou outro instante não muda nada, e cada fonte guarda a primeira lápide. Destruir um `key_ref` que não existe grava só as lápides.

A ordem WORM, principal, keystore deixa um estado seguro numa queda depois de qualquer passo: a lápide existe antes de a chave sair, e nunca há chave apagada sem a lápide da WORM. A queda depois do passo 1 ou 2 deixa a chave no keystore com lápide; repetir a destruição conclui. A queda antes do `COMMIT` do keystore desfaz o `DELETE` e o `tombstone_log` juntos.

Com a WORM fora do ar, a destruição não começa: sai `KeyDestructionPendingException`, nada é gravado no principal nem no keystore e a chave continua abrindo. Com o principal fora, só a lápide da WORM fica; com o keystore fora, ficam a WORM e o principal, com a chave ainda no keystore. Nos dois casos a repetição conclui.

### Sem transação de quem chama

A destruição recusa ser chamada com transação do banco principal ativa na thread (`DestructionInTransactionException`), antes de qualquer escrita, inclusive a da WORM. O motivo: o passo 2 precisa de `COMMIT` próprio antes do passo 3, e dentro da transação de quem chama o principal só confirmaria no fim dela, depois do keystore. O job do expurgo chama a destruição fora da transação dele.

### Gancho e escopo

O `KeyDestructionHook` é chamado dentro da transação do passo 2, só quando a lápide do principal foi inserida nela e o signatário é conhecido, com a lápide, o escopo e o ator. Quem grava ali usa o mesmo `DataSource` do principal e entra na transação: uma exceção do gancho desfaz a lápide e para a destruição antes do keystore. O gancho padrão não faz nada; no perfil `worker`, a `audit` liga nele o evento `signer.key_destroyed` (`docs/dev/audit.md`). Com o signatário conhecido e o `TenantContext`, a transação do passo 2 é aberta no contexto da conta do envelope, que o `DestructionScope` traz (organização e conta), para o evento gravar na trilha na mesma transação da lápide. O `DestructionScopeResolver` diz o signatário e o escopo da trilha de um `key_ref`; o padrão não conhece nenhum, e sem signatário conhecido só a lápide é gravada e o relatório marca o `key_ref`. A `privacy` não depende da `audit`: a dependência vai da `audit` para a `privacy`, pelo gancho (`ArchitectureTest`).

### Só a destruição apaga chave

O `ks_app` não tem `DELETE` na `signer_key`. A linha sai só pela função `destroy_signer_key` (`SECURITY DEFINER`, dono `ks_migrator`, `search_path` fixo), que grava o `tombstone_log` e apaga no mesmo comando; ela recusa motivo fora dos três. Foi escolhida no lugar de um gatilho de restrição adiado porque tira o privilégio em vez de conferir depois, e porque o `DELETE` e a lápide ficam no mesmo comando, sem depender de quem chama abrir a transação. O dono e o administrador ainda apagam direto; as outras duas fontes e o verificador cobrem esse caso.

### Cache e chave destruída

A instância que destrói retira a chave do cache de vez depois do `COMMIT` do keystore. Outra instância que tinha a chave em cache ainda a serve por até 60 s contados da gravação no cache, e deixa de servir em 60 s. Na instância que destrói não há corrida: quem lê do keystore pega um tíquete do cache antes da leitura, e a retirada definitiva recusa a gravação de toda leitura com tíquete anterior a ela, zerando o valor. Um desembrulho que leu a linha antes do `COMMIT` devolve a chave a quem o chamou, porque começou antes da destruição, mas não a põe de volta no cache. A marca da retirada dura 10 minutos e sai na varredura. O `KeyDestructionCacheTest` segura uma leitura entre a linha lida e a gravação no cache durante a destruição inteira e roda leitores contra a destruição de 200 chaves; nenhuma leitura que começa depois da destruição devolve a chave.

## União das lápides

A `TombstoneUnion` é a operação de completar que o runbook de restauração chama. Ela lê as três fontes (`signer_key_tombstone` do principal, `tombstone_log` do keystore e `tombstones/` da WORM) e, para cada `key_ref` da união, usa o instante mais antigo entre as fontes e o motivo da WORM, do principal ou do `tombstone_log`, nessa ordem. Primeiro apaga do keystore, numa transação, toda chave com lápide em qualquer fonte, pela mesma função do passo 3, que grava o `tombstone_log` que falta; depois completa a WORM e o principal repetindo os passos 1 e 2, com o gancho. A chave restaurada sai antes, para não depender da WORM nem do principal no ar.

O relatório traz os `key_ref` apagados, as lápides completadas em cada fonte, os `key_ref` sem signatário no principal, os que não puderam ir à WORM por falta de ambiente e as gravações pendentes. A WORM ou o principal fora do ar não impedem a chave de sair; repetir a união completa o resto. Uma lápide que só sobreviveu no `tombstone_log` reconstrói o motivo nas outras duas.

Testes: `TombstoneUnionIT` (só o principal, só o `tombstone_log` e só a WORM sobrevivendo) e `DestructionRestoreIT`, com PITR de verdade nas duas instâncias (backup-base, WAL arquivado e ponto nomeado): o principal restaurado para antes da destruição traz o HMAC e o texto cifrado com os mesmos bytes e não traz a chave; na restauração combinada a chave volta e decifra o dado de teste até a união rodar.

## Verificador de destruição

O `DestructionVerifier` (`privacy`, sem tenant) cobra:

| Item | Alerta | O que confere | Correção |
|---|---|---|---|
| 1 | `destroyed_key_present` | Nenhum `key_ref` com lápide em qualquer fonte existe em `signer_key` | Repetir a destruição |
| 2 | `key_destruction_incomplete` | As três fontes têm o mesmo conjunto de `key_ref`, com o mesmo motivo, e o instante do principal e do `tombstone_log` é igual ao da WORM | Repetir a destruição |
| 3 | `key_destruction_incomplete` | Toda lápide do principal tem exatamente um evento `signer.key_destroyed`, e todo evento desse tipo tem a lápide | Não se corrige repetindo a destruição; investigação |
| 4 | `anchor_extra_version` | Cada chave de `tombstones/` tem uma única versão | Não se corrige; investigação |

O item 3 (lápide e evento da trilha um para um) entra por uma `DestructionVerifier.Check` da `audit`, que soma achados sem mudar os outros itens e lê os eventos pela função `list_destroyed_key_events` (`docs/dev/audit.md`). Os achados dele caem no mesmo alerta do item 2, mas repetir a destruição não os corrige: com a lápide já gravada o gancho não é chamado, e um evento sem lápide ganharia um segundo evento. Por isso a cobrança se declara não corrigível, o relatório lista esses `key_ref` em `toInvestigate`, e o log leva uma linha própria do alerta com `correctable=false` e a contagem; a linha com `correctable=true` conta só os achados que a repetição corrige. A saída é o relatório, a métrica `okei.privacy.destruction.verifier.findings` com o rótulo `alert` (uma série por alerta, sem `key_ref` em rótulo), o contador `okei.privacy.destruction.verifier.runs` com `result`, o gauge `okei.privacy.destruction.verifier.last.success` com o instante da última verificação que chegou ao fim, com ou sem achado (ausente depois da subida até a primeira), e uma linha de log por alerta com o nome e a contagem. O `worker` roda o verificador uma vez por dia (`okei.privacy.destruction-verifier.cron`, padrão `0 30 3 * * *` em UTC), com ShedLock; quem chama também o roda ao fim de cada lote do expurgo e no fim do runbook.

## Reescrita diária

O `DELETE` deixa a tupla morta na página, e o `VACUUM` comum compacta a página sem zerar o espaço livre: no teste com a chave destruída como última tupla da página, os 60 bytes da `wrapped_key` continuaram no arquivo da partição depois do `VACUUM` comum, nas 16 partições. A `KeystoreRewrite` reescreve a `signer_key` uma partição por vez, com `VACUUM (FULL, VERBOSE)` em cada partição pelo nome, pelo papel `ks_maintainer` e com `lock_timeout` curto (`okei.keystore.rewrite.lock-timeout`, padrão 500 ms). A reescrita grava a partição num arquivo novo só com as linhas vivas.

A lista de partições vem do catálogo (`pg_inherits`), em ordem de resto, e não de constante: a partição criada à mão também guarda chave e também é reescrita. A lista e a verificação leem só o catálogo (o limite sai do texto de `relpartbound`, sem `pg_get_expr`, que abriria a partição), e toda sessão da rodada (catálogo, estado e reescrita) tem o `lock_timeout` da reescrita. Uma partição presa em `ACCESS EXCLUSIVE` por outra sessão (o administrador, o dono, um `VACUUM FULL` que ficou no servidor depois da queda do `worker` ou um `LOCK TABLE` do próprio `ks_maintainer`) faz só a reescrita dela falhar com `LOCK_TIMEOUT`; as outras seguem, e a presa cai na nova tentativa e no alerta de atraso. Pelo mesmo motivo, a `secret_column_statistics` percorre `pg_inherits` em vez de `pg_partition_tree`, que trava todas as partições (V7). Cada partição é reescrita pelo nome, para ter o resultado, a falha, a nova tentativa e o `lock_timeout` de cada uma. No PostgreSQL 18, o `VACUUM FULL` na tabela pai, sem `MAINTAIN` nela, só avisa que pula a pai e reescreve as partições uma a uma, cada uma na sua transação; o `ks_maintainer` não tem `MAINTAIN` na pai.

Durante a reescrita da partição k, a trava `AccessExclusiveLock` fica só na partição k, nos índices e no TOAST dela; nenhuma outra partição e nem a pai ficam presas. As leituras de chave das outras 15 partições seguem sem esperar. A leitura de uma chave da partição k espera o `lock_timeout` mais a duração da cópia e depois devolve a chave certa; o cache de chaves de 60 s cobre parte dessas leituras. A destruição de uma chave da partição k espera a trava da mesma forma e, em geral, conclui depois da cópia. Se passar do prazo, sai com `KeystoreAccessException` com SQLSTATE 55P03 (`lock_timeout` da sessão, quando houver) ou 57014 (`statement_timeout` de 30 s do `ks_app`), no estado admitido (lápide na WORM e no principal, chave ainda no keystore), e repetir a destruição conclui. Quem chama a destruição com nova tentativa trata esses dois SQLSTATE como pendência repetível.

As rodadas são de 15 em 15 minutos (`okei.keystore.rewrite.cron`, padrão `0 */15 * * * *` em UTC, com ShedLock). Uma partição é reescrita quando a última reescrita bem-sucedida dela tem 23 h ou mais, ou nunca houve; assim as 16 são reescritas na mesma rodada, uma vez por dia. A partição que falha é tentada de novo no mesmo dia, depois do intervalo de nova tentativa (`okei.keystore.rewrite.retry-interval`, padrão 15 min), e as outras não são refeitas. A rodada não deriva além de 24 h: cada partição volta a ser reescrita entre 23 h e 23 h 15 min depois da anterior, então a reescrita de uma partição nunca passa das 24 h por causa do agendamento, só por falha.

Conta como sucesso só a reescrita que trocou o arquivo da partição (o `relfilenode` mudou), não copiou tupla morta e deixou as colunas secretas sem estatística. Uma transação aberta antes da destruição, que ainda enxerga a tupla morta, faz a reescrita copiá-la; o `VERBOSE` informa "dead row versions cannot be removed yet", a partição sai como `DEAD_ROWS_KEPT`, conta como reescrita incompleta e é tentada de novo, e o relógio das 24 h dela não reinicia. A estimativa de tupla morta do catálogo (`n_dead_tup`) não decide nada: toda partição vencida é reescrita. O autovacuum também segura a partição enquanto roda (por exemplo logo depois de muitas inserções): com o `lock_timeout` de 500 ms, menor que o `deadlock_timeout` de 1 s que faria o servidor cancelar o autovacuum, a reescrita dessa partição perde a trava e é tentada de novo no intervalo. Sem `MAINTAIN` numa partição, o `VACUUM` só avisa e pula; a reescrita vê o arquivo igual e conta `NOT_REWRITTEN`. Para nenhuma sessão do runtime segurar o horizonte de limpeza, o `ks_app` tem `idle_in_transaction_session_timeout` de 60 s e `statement_timeout` de 30 s (V5); slots de replicação e sessões de administração ficam com o alerta de horizonte da operação. O `MAINTAIN` também deixa o `ks_maintainer` fazer `LOCK TABLE`, `CLUSTER` e `REINDEX` nas partições: com essa credencial dá para prender uma partição, o que é indisponibilidade, não acesso a chave.

### Limites dos agendamentos

Fora do modo local, o `worker` não sobe com um destes `cron` desligado (`-`), inválido, que nunca dispara ou que deixa passar mais que o teto entre dois disparos, medidos em UTC nos 366 dias seguintes à subida:

| Propriedade | Padrão | Maior intervalo entre disparos |
|---|---|---|
| `okei.keystore.rewrite.cron` | `0 */15 * * * *` | 1 h |
| `okei.privacy.destruction-verifier.cron` | `0 30 3 * * *` | 1 dia |

A nova tentativa e o prazo da trava da reescrita também têm limite, inclusivo:

| Propriedade | Padrão | Piso | Teto |
|---|---|---|---|
| `okei.keystore.rewrite.retry-interval` | 15 min | 1 min | 1 h |
| `okei.keystore.rewrite.lock-timeout` | 500 ms | 1 ms | 5 s |

Acima de 1 h, as novas tentativas de uma partição não cabem no dia; abaixo de 1 min, a reescrita disputa a trava do keystore sem parar. Enquanto a reescrita espera a trava exclusiva, as transações do keystore na mesma partição ficam na fila atrás dela, e por isso o prazo é curto. Ele chega ao servidor em milissegundos inteiros, e zero desliga o prazo: abaixo de 1 ms a espera não teria fim.

A mensagem nomeia a propriedade e o limite, sem o valor, e `spring.autoconfigure.exclude` não desliga a recusa. No modo local as quatro são livres. A recusa cobre a configuração e não o controle parado por outra causa, que aparece pela idade da última execução concluída (seção "Alertas e métricas"). A tabela com as propriedades da âncora e a conta da janela estão em `docs/dev/anchor.md`.

### Estado da rodada

O estado de cada partição fica na tabela `signer_key_rewrite` do keystore, uma linha por resto: `last_success_at`, `last_attempt_at`, `consecutive_failures` e `last_error_code` (código fixo: `lock_timeout`, `dead_rows_kept`, `secret_statistics`, `not_rewritten` ou `failed`, nunca a mensagem do servidor). Como o `VACUUM FULL` não roda em transação, o estado é gravado numa transação própria logo depois de cada partição. Se o `worker` cai no meio da rodada, a execução seguinte, no mesmo dia, reescreve só as partições que faltam; uma queda entre a reescrita e a gravação faz a partição ser reescrita de novo, o que é inofensivo. Se o servidor derruba a sessão do `VACUUM FULL`, a partição fica intacta (mesmo arquivo e mesmas linhas) e a nova tentativa conclui. Partição que o catálogo lista sem linha na tabela é tratada como nunca reescrita. O `ks_maintainer` lê a tabela e atualiza só as quatro colunas de estado; não insere, não apaga e não muda o resto. O `ks_app` não tem acesso.

Um `last_success_at` ou `last_attempt_at` no futuro, gravado com o relógio adiantado, conta como prazo vencido: a partição é reescrita na rodada seguinte, em vez de esperar a data passar. Se essa reescrita falha, a partição sai na hora como atrasada, porque a data não diz quando foi a última. No ciclo de WAL vale o mesmo para a nova tentativa e para o atraso do `pending_since`. A rodada soma um em `okei.security.control.clock.anomaly` (`docs/dev/anchor.md`).

### Ciclo de WAL

A reescrita tira a chave da tabela, mas não do `pg_wal`: o segmento de WAL com a inserção, o `DELETE` e as páginas da chave é reciclado depois do checkpoint, renomeado para um nome futuro com os bytes dentro, e só é sobrescrito quando o WAL chega de novo a ele. Num keystore com pouca escrita isso não tem prazo em tempo. O ciclo de WAL (`KeystoreWalCycle`) dá prazo: ao fim da rodada, o mesmo job do `worker`, com o `ks_maintainer`, repete um batimento, `pg_switch_wal()` e `CHECKPOINT` até dar uma volta nos segmentos guardados.

O batimento é um `UPDATE ... SET beat = beat + 1` na linha `wal_cycle` da `maintenance_run`, numa transação própria, antes de cada troca. A troca preenche com zeros o resto do segmento, e sem WAL novo desde a troca anterior o `pg_switch_wal()` não muda de segmento; o batimento gera esse WAL. Só conta a troca que mudou de segmento. O ciclo conclui com duas condições:

1. K trocas, com K = ⌈(`max_wal_size` + `wal_keep_size`) / `wal_segment_size`⌉ + 2. Os valores são lidos do servidor a cada ciclo, pela mesma fonte da visão `pg_settings` (a função `pg_show_all_settings()`, só leitura), nunca de constante no código.
2. Conferência por `pg_ls_waldir()`: depois de uma troca, nenhum segmento com nome até o segmento em que o ciclo começou (que não é anterior ao do fim da rodada), e o segmento atual já passou do maior nome listado naquela vez, que inclui os segmentos reciclados à frente.

A conclusão grava `succeeded_at` e zera `pending_since`, numa transação própria. Um slot de replicação ou o `wal_keep_size` que segura um segmento antigo impede a condição 2: depois de K trocas o ciclo para, fica pendente (`RETAINED`) e é tentado de novo no intervalo da nova tentativa da reescrita (`okei.keystore.rewrite.retry-interval`). Falha do servidor no meio do ciclo, inclusive a sessão derrubada, também deixa o ciclo pendente.

O estado fica no keystore, fora da memória do `worker`. `pending_since` é o fim da rodada que pediu o ciclo: a transação que grava o sucesso da última partição pendente do dia na `signer_key_rewrite` também põe `pending_since` na linha `wal_cycle`, se ele estiver nulo (um pedido que já existe não é adiantado). Uma queda entre as duas gravações não perde o pedido, porque elas são uma transação só. A rodada só termina quando a última partição pendente conclui, inclusive por nova tentativa, porque a partição reescrita copia a chave das versões que ficaram e gera WAL com ela; com uma partição pendente, o ciclo não começa. Se o `worker` cai antes ou no meio do ciclo, a execução seguinte, depois que o ShedLock expira, faz o ciclo inteiro de novo sem reescrever as partições já feitas. `beat` só conta batimentos.

O `ks_maintainer` faz o ciclo sem superusuário: `EXECUTE` em `pg_switch_wal()` e `pg_ls_waldir()`, o papel `pg_checkpoint` e o `UPDATE` na `maintenance_run` que a V5 já dava. Ele lista o `pg_wal`, mas não lê o conteúdo: não tem `pg_read_server_files` nem `EXECUTE` em `pg_read_binary_file`. O `ks_app` não tem nenhum desses grants nem acesso à `maintenance_run`. A configuração de WAL do keystore no provedor (`max_wal_size` de no máximo 256 MB, `wal_keep_size` 0, só o slot da alta disponibilidade), a disponibilidade desses grants a papel sem superusuário e a cifra em repouso são conferidas no provedor, fora deste código.

Custo: K segmentos de WAL por dia, quase todos zeros, arquivados e retidos por 7 dias com o resto do WAL. Com segmento de 16 MB e `max_wal_size` de 256 MB, K = 18 e uns 288 MB por dia. O keystore de teste sobe com `max_wal_size` de 256 MB pelo mesmo motivo.

O `KeystoreWalCycleIT` procura os 60 bytes da `wrapped_key` destruída nos arquivos do `pg_wal` copiados do contêiner, como administrador do teste. Controle: depois de uma rajada de escrita que faz o anel crescer, a rodada sem o ciclo e uma troca com `CHECKPOINT` deixam a chave num segmento reciclado, com nome à frente do atual; com o ciclo, nenhum arquivo do `pg_wal` traz os bytes, e o número de trocas segue o K de `max_wal_size` 64 MB (K = 6) e 128 MB (K = 10). O teste também derruba o processo antes e no meio do ciclo, derruba a sessão do ciclo com `pg_terminate_backend` e segura os segmentos com um slot físico de teste. O harness de teste não tem standby: o prazo do standby não tem teste automatizado aqui e é conferido no provedor. O construtor da `KeystoreRewrite` que aceita ciclo nulo existe só para o controle desse teste; o `KeystoreWorkerWalCycleIT` sobe o contexto do perfil `worker` com o keystore configurado e confere que a rodada do bean da reescrita, depois da última partição, pede o ciclo e o conclui (`succeeded_at` no instante do relógio e `pending_since` nulo). Uma ligação que passe o ciclo nulo deixa esse teste vermelho.

### Alertas e métricas

As métricas da reescrita têm um rótulo só, `partition`, com o resto da partição (0 a 15), ou `other` para partição fora do módulo 16; nunca `key_ref`. A da verificação de partições usa o mesmo rótulo também com `parent`, `kek`, `tombstone_log`, `maintenance_run` e `signer_key_rewrite`, para os desvios que não são de uma partição.

| Métrica ou alerta | Significado |
|---|---|
| `okei.keystore.rewrite.duration` | Duração da reescrita bem-sucedida de cada partição, que é o tempo de `ACCESS EXCLUSIVE` dela; o limiar do histograma é o teto de 5 s |
| `okei.keystore.rewrite.slow` e o log `keystore_rewrite_slow` | Reescrita de uma partição acima do teto de 5 s |
| `okei.keystore.rewrite.last.success` | Instante da última reescrita bem-sucedida de cada partição, em segundos desde a época. A série da partição não existe enquanto ela não tem reescrita gravada |
| `okei.keystore.rewrite.round.last.success` | Instante em que a rodada do dia terminou, em segundos desde a época, sem rótulo: o da última partição que faltava, pela mesma regra que pede o ciclo de WAL. É o valor do controle no `security_control_stale`, que pega também o agendamento que não roda (`docs/dev/anchor.md`) |
| `okei.keystore.rewrite.overdue.flag`, `okei.keystore.rewrite.overdue` e o log `keystore_rewrite_overdue` | Sinal da própria rodada, partição a partição: a última reescrita bem-sucedida da partição tem 24 h ou mais (ou a subida da instância, se nunca houve uma). O limite é 24 h exatas por partição, sem margem; o reinício não zera a contagem |
| `okei.keystore.rewrite.failures` | Reescritas de uma partição que falharam |
| `okei.keystore.rewrite.incomplete` e `okei.keystore.rewrite.dead.rows.kept` | Reescrita que teve de copiar tupla morta, e quantas; não conta como sucesso |
| `okei.keystore.rewrite.secret.statistics` e o log `keystore_secret_statistics` | Coluna secreta da pai, da partição ou da `kek` com estatística do planejador ou alvo diferente de 0; a reescrita da partição falha |
| `okei.keystore.partition.unprotected` e o log `keystore_partition_unprotected` | Verificação de partições: número de itens que falharam na partição ou na tabela; o log traz o rótulo e o item |
| `okei.keystore.app.plan.unprotected` e o log `keystore_app_plan_unprotected` | O `ks_app` perdeu o `plan_cache_mode = force_custom_plan` do papel (1) ou o tem (0) |
| `okei.keystore.wal.cycle.overdue.flag`, `okei.keystore.wal.cycle.overdue` e o log `keystore_wal_cycle_overdue` | Ciclo de WAL pendente há 24 h ou mais, contadas de `pending_since` (o fim da rodada), sem margem, como o da reescrita; inclui o segmento retido por slot ou `wal_keep_size`. O flag volta a 0 na conclusão |
| `okei.keystore.wal.cycle.switches` | Trocas de segmento feitas pelo ciclo |
| `okei.keystore.wal.cycle.ring` | O K lido no último ciclo |
| `okei.keystore.wal.cycle.last.success` | Instante da última conclusão do ciclo, em segundos desde a época. A série não existe enquanto nenhum ciclo concluiu |
| `okei.keystore.wal.cycle.failures` | Tentativas do ciclo que não concluíram |

Na subida do `worker`, antes da primeira rodada, os três instantes de conclusão saem do estado gravado no keystore. Se a subida cai no meio de uma rodada do dia, ou com uma partição atrasada, o fim da última rodada inteira não está gravado, e o `okei.keystore.rewrite.round.last.success` mostra o instante da partição mais antiga. Com alguma partição sem nenhuma reescrita gravada, ele não existe. Com o keystore fora do ar na subida, os três aparecem na primeira rodada que o ler.

As métricas do ciclo de WAL não têm rótulo. Nenhuma métrica, log ou mensagem de falha do ciclo traz LSN, nome de segmento ou nome de arquivo do `pg_wal`; a falha sai com o desfecho (`RETAINED`, `NO_SWITCH`, `RING_NOT_PASSED` ou `FAILED`), o número de trocas e o SQLSTATE.

### Verificação de partições

A `KeystorePartitionVerifier` (`privacy`, sem tenant) roda no começo de cada rodada da reescrita, pelo `ks_maintainer`, e confere pelo catálogo, contra a lista fixa do código: existem exatamente as 16 partições de hash da migração, com módulo 16 e restos 0 a 15 (itens `bound` e `missing`), e cada uma tem `STATISTICS 0` (`attstattarget = 0`) na `wrapped_key` (`statistics`), a chave primária em `key_ref` (`primary_key`), o dono `ks_migrator` (`owner`) e o `MAINTAIN` do `ks_maintainer` (`maintain`). Os privilégios de tabela e de coluna (`relacl` e `attacl`, sem o dono) da pai e de cada partição são comparados com a matriz: na partição, só o `MAINTAIN` do `ks_maintainer`; na pai, só `SELECT` e `INSERT` de tabela do `ks_app`; nenhum privilégio de coluna. Privilégio a mais do `ks_app` ou de `PUBLIC`, inclusive de coluna e o herdado de outro papel (`has_table_privilege` e `has_any_column_privilege`), é `app_grants`; de outro papel, `extra_grants`. Um `GRANT UPDATE (wrapped_key)` numa partição deixaria o `ks_app` sobrescrever as chaves dela sem lápide, com um `UPDATE` sem filtro. A verificação também aponta índice de expressão ou parcial (`expression_index`), estatística estendida (`extended_statistics`) e partição que é ela mesma particionada (`subpartition`): os dois primeiros guardam valores das colunas em `pg_statistic` e `pg_statistic_ext_data`, por fora do alvo de estatística da coluna, e as folhas da subpartição ficam fora da verificação e da reescrita. Privilégio com opção de repasse (`WITH GRANT OPTION`) também é desvio, mesmo quando o privilégio é o da matriz. A verificação aponta ainda visão sobre a pai ou sobre uma partição (`dependent_view`, por `pg_depend` e `pg_rewrite`): com grant ao `ks_app`, uma visão atualizável deixa apagar chave sem lápide. Na pai, aponta privilégio padrão de tabelas do `ks_migrator` (`default_privileges`, em `pg_default_acl`), que a partição criada depois herdaria, e função `SECURITY DEFINER` que o `ks_app` executa além da `destroy_signer_key` (`app_functions`), porque ela roda com o privilégio do dono. Todos esses caminhos exigem DDL do dono ou da administração. Os desvios da pai saem com o rótulo `parent`. Cada desvio sai no log `keystore_partition_unprotected` com a partição e o item e soma na métrica `okei.keystore.partition.unprotected`. A ausência de linha em `pg_stats` não entra na verificação: a visão esconde a coluna de quem não tem `SELECT` nela, e o `ks_maintainer` veria sempre zero; ela fica nos testes, como dono.

A mesma verificação confere em `pg_db_role_setting` que o `ks_app` tem `plan_cache_mode = force_custom_plan`, no papel ou neste banco, sem ajuste deste banco que o troque. O ajuste mora no catálogo da instância: um `pg_dump` do banco não o leva, e recriar o papel ou trocar de instância o perde sem erro. Sem ele, a sexta leitura ou destruição numa conexão do pool volta a esperar a partição em reescrita. A perda sai no log `keystore_app_plan_unprotected` e na métrica `okei.keystore.app.plan.unprotected`. O ajuste feito na sessão (`SET` ou `options` da conexão) não aparece no catálogo e fica fora da verificação; a configuração da aplicação não define nenhum. O próprio `ks_app` consegue trocar os padrões do papel (`ALTER ROLE ks_app RESET plan_cache_mode`, e o mesmo vale para o `statement_timeout` e o `idle_in_transaction_session_timeout`): quem controla uma sessão do `ks_app` tira o ajuste, e a verificação aponta a perda na rodada seguinte, não no momento da troca. O valor é comparado sem diferença de maiúsculas.

Gatilhos (item `trigger`): a verificação lê `pg_trigger` de seis tabelas, a pai, cada partição que o catálogo lista, a `kek`, a `tombstone_log`, a `maintenance_run` e a `signer_key_rewrite`, e compara com a lista fixa do código. Fora os gatilhos internos do sistema (`tgisinternal`, os das chaves estrangeiras), só existem os dois da `tombstone_log`: `tombstone_log_append_only` (antes de `UPDATE` ou `DELETE`, por linha) e `tombstone_log_no_truncate` (antes de `TRUNCATE`, por comando), os dois com a função `public.tombstone_log_append_only()` e habilitados. A comparação é pela tabela, pelo nome, pelo momento, pelo nível, pelos eventos, pela condição (`WHEN`, colunas ou argumentos), pela função com o esquema e pelo estado habilitado: outro gatilho, ou um dos dois com outra função (inclusive uma de mesmo nome em outro esquema), outro momento, outro evento, desabilitado ou ausente, é desvio, com o rótulo da tabela (`parent`, o resto da partição, `kek`, `tombstone_log`, `maintenance_run` ou `signer_key_rewrite`). A função de um gatilho roda com o privilégio do dono dela quando é `SECURITY DEFINER`, e o PostgreSQL não confere o `EXECUTE` de quem dispara o gatilho: um gatilho `AFTER INSERT` na pai com uma função assim deixa a inserção de chave pelo `ks_app` esvaziar a `signer_key` sem lápide, e o item `app_functions` não vê a função. O mesmo vale para a `kek` e a `tombstone_log`, que o `ks_app` grava, e para a `maintenance_run` e a `signer_key_rewrite`, que o `ks_maintainer` grava a cada rodada. O gatilho de linha criado na pai é clonado em cada partição e aparece na pai e nas 16; o de comando fica só na pai.

Funções `SECURITY DEFINER` (item `app_functions`): a verificação olha todos os esquemas, inclusive `pg_catalog` e `information_schema`, onde o administrador também cria função, e deixa de fora só as funções do sistema, pelo identificador (`oid` abaixo de 16384, onde começam os objetos criados depois do `initdb`). Conta a função que o `ks_app` executa direto, por `PUBLIC` ou por papel herdado. A exceção é só a `destroy_signer_key` de `public` com os tipos `(uuid, timestamptz, text)`: outra `destroy_signer_key`, com outros tipos de argumento, é desvio.

Corpo da `destroy_signer_key` (item `destroy_function`): a verificação calcula o hash SHA-256 do texto do corpo (`prosrc`, em UTF-8) da função de `public` com os tipos `(uuid, timestamptz, text)` e compara com o valor fixo do código. Confere também o `SECURITY DEFINER` (`prosecdef`), o `search_path` fixo (`proconfig` igual a `search_path=pg_catalog, pg_temp`, como o catálogo o guarda) e o dono `ks_migrator`. Função ausente ou qualquer diferença é desvio no rótulo `parent`. Um corpo trocado por `CREATE OR REPLACE FUNCTION`, com a mesma assinatura, o mesmo dono e os mesmos grants, deixa o `ks_app` apagar chave sem lápide pelo único caminho de remoção que ele tem. Trocar o `search_path` reabre o desvio que o corpo fixo fecha (um operador ou uma função em `public` passaria na frente do de `pg_catalog`); outro dono ou `SECURITY INVOKER` faz a destruição falhar. O hash, o `proconfig` e o dono esperados estão também, por literal, no `KeystorePartitionGuardIT`. Uma migração que mude a função atualiza o hash do código e o do teste junto com ela; até as duas mudarem, o controle do teste fica vermelho.

Regras (item `rule`): a verificação lê `pg_rewrite` das mesmas seis tabelas dos gatilhos e compara com uma lista fixa, hoje vazia, porque nenhuma migração cria regra nelas. Qualquer regra é desvio, com o rótulo da tabela. A ação de uma regra roda com o privilégio do dono da tabela, junto com o comando de quem grava: uma regra `ON INSERT` na pai com `DO ALSO DELETE` faz a inserção de chave pelo `ks_app` esvaziar a `signer_key`, e uma `ON UPDATE` na `maintenance_run` faz o batimento do `ks_maintainer` apagar as chaves. A regra de outra tabela ou visão que cita a pai ou uma partição continua com o item `dependent_view`. Uma regra numa partição só reescreve o comando que nomeia a partição, e a inserção pela pai não passa por ela, mas também é apontada, com o número da partição.

Funções do `ks_maintainer` (item `maintainer_functions`): a verificação aponta função `SECURITY DEFINER` criada depois do `initdb` que o `ks_maintainer` executa, direto, por `PUBLIC` ou por papel herdado, no rótulo `parent`. A exceção é fixa, por esquema, nome e tipos: as duas `secret_column_statistics` de `public`, sem argumento e com `regclass`, que as migrações dão a ele. Uma restrição `CHECK` na `maintenance_run` que chame uma função assim roda com o privilégio do dono dela a cada gravação de estado da rodada. O corpo das duas `secret_column_statistics` fica fora, como o de qualquer outra função.

O que continua fora da verificação: o corpo de qualquer outra função; a função comum (sem `SECURITY DEFINER`) que o `ks_app` executa, porque roda com o privilégio dele; o `EXECUTE` da `destroy_signer_key`, conferido só no CI pelo `KeystoreMigrationIT`; e tabela nova do keystore, que só entra na leitura de gatilhos quando a lista fixa for atualizada junto com a migração que a cria. Uma partição desanexada por `DETACH PARTITION` sai do job e da verificação com as chaves dentro, porque os dois leem as partições que o catálogo lista. A verificação lê só o catálogo, que qualquer papel lê, e roda como `ks_maintainer`, sem grant novo. A sessão do `ks_maintainer` fixa o `search_path` em `pg_catalog, pg_temp`, a mesma sessão da reescrita e do ciclo de WAL: com o caminho padrão (`"$user", public`), um operador criado em `public` pelo dono, com os tipos exatos de uma comparação que em `pg_catalog` pede conversão (por exemplo `>=` de `oid` com inteiro, ou `||` de `name`), ganharia do de `pg_catalog`, e a verificação devolveria o que o dono quisesse. Por isso toda tabela nas consultas leva o esquema, e o nome da partição vai qualificado ao `VACUUM`. Os achados não trazem `key_ref`, corpo de função, hash, `proconfig` nem texto de gatilho: só o rótulo e o item.

A reescrita continua em toda partição que o catálogo lista, inclusive a criada à mão, porque ela também guarda chave. A que o `ks_maintainer` não alcança falha na reescrita e cai no alerta de atraso. Uma partição sem `STATISTICS 0` é reescrita, mas a reescrita dela não conta, pela conferência de estatísticas. O `KeystorePartitionGuardIT` faz os ataques pelo dono e pela administração: partição recriada no mesmo resto sem `STATISTICS 0`, partição criada sob um privilégio padrão que dá `DELETE` ao `ks_app` (o ataque funciona: o `ks_app` apaga a chave sem lápide, e a verificação aponta), partição sem `MAINTAIN`, tabela comum anexada com `ATTACH PARTITION`, resto sem partição (a inserção de chave desse resto falha) e partições de outro módulo. Para os gatilhos, as funções `SECURITY DEFINER` e a `destroy_signer_key`, cada cenário mostra primeiro o dano, numa transação desfeita, pelo `ks_app` (ou pelo `ks_maintainer`, nas duas tabelas de estado) e depois o desvio apontado, e desfaz o que fez. Nos dois cenários do gatilho de lápide (trocado de função ou desabilitado), o `ks_app` não tem `UPDATE` nem `DELETE` na `tombstone_log`, e o dano mostrado é o dono apagar uma lápide.

### Teto e medição

O teto é de 5 s de `ACCESS EXCLUSIVE` por partição com 10 milhões de chaves: o limite de 5 s da reescrita aplicado a cada partição. Ele é o limiar da métrica `okei.keystore.rewrite.duration` (`KeystoreRewrite.DURATION_CEILING`) e do alerta `keystore_rewrite_slow`. Medição acima do teto leva a mais partições, por migração nova antes de haver dado, ou à troca do método.

O `KeystoreRewriteLoadIT` mede, com o volume de `okei.keystore.load.rows` (padrão pequeno no CI; 1 milhão e 10 milhões na medição abaixo), três repetições de cada partição: a duração do `VACUUM FULL`, a espera da leitura da própria partição, a latência das outras 15, o tamanho antes e depois, o WAL por partição e da rodada, e a máquina. O espaço livre que a reescrita pede é o de uma partição, não o da tabela.

Medição de 19 de dezembro de 2026, num Mac aarch64 com Docker de 10 núcleos e 8 GB e disco local, `postgres:18` (18.7) com `shared_buffers` de 128 MB e `max_wal_size` de 1 GB. A máquina estava dividida com os contêineres de outros projetos, com média de carga entre 7 e 15. Três repetições de cada uma das 16 partições por execução; tempos em milissegundos. O contêiner padrão do Testcontainers sobe com `fsync` desligado, o que deixa a reescrita mais rápida que no Compose e no keystore de verdade; o `KeystoreRewriteLoadIT` sobe o servidor com `fsync`, `synchronous_commit` e `full_page_writes` ligados e confere isso. A medição que vale contra o teto é a de `fsync` ligado; as quatro primeiras linhas, de antes dessa correção, ficam como registro.

| Volume | `VACUUM FULL` por partição (mínimo, mediana, máximo) | Espera máxima da leitura da própria partição | Outras 15 partições durante a reescrita (p50, p99) | Linha de base sem reescrita (p50, p99) |
|---|---|---|---|---|
| 1 milhão, `fsync` desligado | 69, 108, 251 | 234 | 0,36, 3,44 | 0,23, 0,42 |
| 10 milhões, `fsync` desligado, execução A | 1.133, 1.940, 12.795 | 12.715 | 0,54, 10,46 | 0,34, 1,19 |
| 10 milhões, `fsync` desligado, execução B | 589, 1.189, 2.746 | 2.688 | 0,37, 3,74 | 0,35, 1,62 |
| 10 milhões, `fsync` desligado, execução C | 500, 807, 1.226 | 1.209 | 0,34, 2,33 | 0,25, 0,77 |
| 10 milhões, `fsync` ligado | 926, 1.281, 2.335 | 2.319 | 0,43, 2,77 | 0,27, 0,45 |
| 10 milhões, `fsync` ligado, `max_wal_size` de 256 MB, execução A | 990, 1.797, 4.159 | 4.108 | 0,55, 7,22 | 0,47, 3,19 |
| 10 milhões, `fsync` ligado, `max_wal_size` de 256 MB, execução B | 1.720, 2.804, 5.730 | 5.682 | 0,76, 11,71 | 0,54, 4,10 |

Na execução A, três partições seguidas da segunda repetição levaram entre 10,3 s e 12,8 s, acima do teto de 5 s; as outras 45 amostras ficaram entre 1,1 s e 4,0 s. Nas execuções B e C, nenhuma passou de 2,8 s. Com `fsync` ligado, nenhuma das 48 amostras passou de 2,4 s.

As duas últimas linhas são a medição com o `max_wal_size` de 256 MB, o valor que o keystore gerenciado vai usar; o `KeystoreRewriteLoadIT` confere esse valor no servidor, além de `fsync`, `synchronous_commit` e `full_page_writes` ligados. As duas foram tiradas em 23 de dezembro de 2026, no mesmo Mac (Docker de 10 núcleos e 8 GB, disco local), com `postgres:18` (18.7) e `shared_buffers` de 128 MB, com a máquina dividida com os contêineres e os testes de outros projetos: média de carga entre 15 e 19 durante as três repetições de cada execução. Cada repetição teve 13 checkpoints durante a rodada (por volume de WAL, nenhum com 1 GB), e cada partição viu no máximo um. Na execução A, nenhuma das 48 amostras passou do teto: o máximo foi 4,2 s e três passaram de 3 s. Na execução B, quatro das 48 passaram do teto, com 5,0 s, 5,3 s, 5,7 s e 5,7 s, todas em partições que tiveram um checkpoint durante a reescrita, e a mediana foi de 2,8 s. Com 256 MB, o teto de 5 s não fica garantido nesta máquina; a saída (mais partições ou outro método de reescrita) é decisão de arquitetura, e a medição no provedor fica com a configuração dele. A trava vista em `pg_locks` ficou de 13 a 235 ms abaixo da duração do comando na execução A. Cada partição gerou cerca de 106 MB de WAL e a rodada 1.696 MB nas duas; o `pg_wal` terminou com 257 MB. A carga dos 10 milhões levou 1.053 s e 1.698 s, com a tabela de 1.421 MB e os índices de 382 MB antes e 301 MB depois da reescrita.

Com 10 milhões de chaves, a tabela tem 1.421 MB e os índices 384 MB antes da reescrita e 301 MB depois; cada partição tem 89 MB de tabela e 24 MB de índice, e é esse o espaço livre que a reescrita de uma partição pede. Cada partição gera cerca de 106 MB de WAL, e a rodada inteira 1.694 MB. Com 1 milhão, 143 MB de tabela e 38 MB de índice, 11 MB de WAL por partição e 169 MB por rodada. A carga de 10 milhões por `generate_series` levou de 200 a 425 s, e o contêiner usou no máximo cerca de 480 MB de memória.

O papel vem de `okei.keystore.maintenance.username` e `.password` (no perfil `local`, `ks_maintainer` com `OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD`), no banco de `okei.keystore.datasource.url` ou de `okei.keystore.maintenance.url`. O tamanho medido é de cerca de 193 bytes por chave com o índice, com 10 mil chaves numa tabela sem partição; com 16 partições e só 10 mil chaves, as páginas incompletas de cada partição sobem a conta para cerca de 290 bytes, e com volume real ela volta para perto de 193.

### Estatísticas do planejador

O `ANALYZE`, inclusive o do autovacuum, guarda amostras das colunas em `pg_statistic` (até 101 valores no histograma), e a reescrita não mexe nelas. Sem cuidado, uma `wrapped_key` amostrada sobrevive à destruição e à reescrita, e qualquer papel com `SELECT` na tabela a lê por `pg_stats`. A V4 do keystore põe alvo de estatística 0 nas colunas de material secreto (`signer_key.wrapped_key` e `kek.wrapped_data_key`), e a V6 põe `STATISTICS 0` na `wrapped_key` da pai e de cada uma das 16 partições, o que tira a coluna do `ANALYZE`, e apaga com `pg_clear_attribute_stats` o que já estava gravado: o alvo 0 sozinho não apaga as estatísticas antigas. Toda coluna `bytea` do keystore precisa estar nessa lista, e o `KeystoreMigrationIT` confere a lista, o alvo 0 e a ausência de linha em `pg_statistic` depois de um `ANALYZE`. Depois do `VACUUM FULL` de cada partição, a reescrita chama `secret_column_statistics(partição)` (só uma contagem, da pai, da partição e da `kek`, pelo `ks_maintainer`) e, se houver estatística ou alvo diferente de 0, a reescrita da partição falha com o alerta `keystore_secret_statistics` e a métrica `okei.keystore.rewrite.secret.statistics`. O `KeystoreRewriteIT` também procura os 60 bytes no arquivo de `pg_statistic` e no TOAST dela (`pg_toast_2619`) depois da destruição, de um `ANALYZE`, da reescrita e de um `CHECKPOINT`.

## Janela da chave destruída

A destruição não apaga as cópias de recuperação do keystore. Depois dela, a chave embrulhada continua no WAL arquivado, nos backups-base e nos snapshots, e quem lê essas cópias ou os arquivos do banco e também tem `Decrypt` da KEK de dados no KMS reconstrói a chave. A união das lápides não protege desse caso, porque quem lê o WAL não passa por ela. A reescrita diária reduz a janela; ela não a fecha.

| Momento | O que existe | Quem reconstrói a chave |
|---|---|---|
| `COMMIT` do passo 3 | A linha sai da `signer_key`; outra instância serve a chave do cache por até 60 s | Ninguém pela aplicação, fora o cache de até 60 s |
| Até a reescrita diária da partição da chave (no máximo 24 h) | A chave na tupla morta ou no espaço livre da página da partição, no WAL e nas páginas do backup-base | Quem lê os arquivos do keystore, o WAL arquivado ou um backup e tem `Decrypt` no KMS |
| Da reescrita até 7 dias depois dela | A chave no WAL arquivado, nos backups-base e nos snapshots anteriores à reescrita | Quem lê ou restaura essas cópias e tem `Decrypt` no KMS |
| Até o ciclo de WAL depois da rodada: T0 + 24 h no primário e T0 + 48 h no standby | A chave no `pg_wal` ativo: o segmento reciclado guarda os bytes antigos até o WAL voltar a ele | Quem lê os arquivos do keystore (primário ou standby) e tem `Decrypt` no KMS |
| Depois de 8 dias | A chave não existe em nenhuma cópia de recuperação nem no `pg_wal`; os blocos de disco liberados seguem o parágrafo abaixo | Ninguém pelas cópias de recuperação |

A janela das cópias de recuperação é de no máximo 8 dias depois da destruição: até 24 h até a reescrita da partição da chave, mais os 7 dias de retenção das cópias do keystore. O prazo conta por partição: cada uma é reescrita uma vez por dia, a que falha é tentada de novo no mesmo dia, e a que copiou tupla morta não conta como reescrita. Se a reescrita de uma partição falha por mais de um dia, a janela dessa partição passa de 8 dias; o alerta `keystore_rewrite_overdue` com o rótulo dela existe por isso.

O `pg_wal` ativo tem prazo pelo ciclo de WAL depois de cada rodada diária (seção "Ciclo de WAL"). T0 é a destruição: a rodada do dia reescreve a partição da chave até T0 + 24 h, e o ciclo que vem logo depois sobrescreve os segmentos do `pg_wal` do primário que tinham a chave. O standby recebe os mesmos zeros, mas recicla os segmentos no próprio restartpoint, que pode cair depois do ciclo do dia; o ciclo do dia seguinte cobre esse caso, e o prazo do standby é T0 + 48 h. Os dois cabem nos 8 dias. Sem o ciclo, a configuração de WAL (`checkpoint_timeout`, `min_wal_size`, `max_wal_size`, `wal_keep_size`) não dá prazo em tempo: o prazo seria o tamanho do anel vezes o tempo de encher um segmento. Ciclo pendente além de 24 h sai no alerta `keystore_wal_cycle_overdue`, e o prazo só vale enquanto o ciclo conclui. O prazo do primário tem teste automatizado (`KeystoreWalCycleIT`); o do standby não tem, porque o harness de teste não tem réplica, e é conferido no provedor junto da configuração de WAL e dos grants. Os blocos de disco liberados (segmento apagado, arquivo antigo da tabela) não são zerados e não têm prazo; eles ficam com o provedor, que é quem lê o dispositivo de bloco, e o que guardam é a chave embrulhada, que sem `Decrypt` no KMS não abre.

As estatísticas do planejador não guardam a chave: as colunas secretas têm alvo de estatística 0 (V4) e a reescrita confere a ausência delas.

Quem controla a janela:

- a retenção das cópias do keystore no provedor (WAL, backups-base e snapshots automáticos com no máximo 7 dias; snapshot manual e cópia entre regiões negados por IAM);
- o IAM do banco, que diz quem lê o WAL arquivado, baixa ou restaura backup e lê os arquivos, inclusive o `pg_wal` ativo; nenhum papel de runtime tem essas permissões;
- o ciclo de WAL depois da reescrita, com o alerta `keystore_wal_cycle_overdue`, e a configuração de WAL do keystore no provedor, que juntos limitam o tempo da chave no `pg_wal` ativo a 24 h no primário e 48 h no standby;
- a política e a auditoria do KMS, que dizem quem tem `Decrypt` da KEK de dados e registram cada chamada;
- a separação das duas custódias: ninguém tem ao mesmo tempo acesso às cópias do keystore e `Decrypt` no KMS.

A simulação local não prova a retenção real das cópias, o bloqueio de snapshot por IAM nem o Object Lock da WORM; isso é conferido no provedor real.

