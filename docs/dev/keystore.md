# Keystore, KMS local e WORM

Este guia descreve o material de chave que protege o dado pessoal do signatário: o keystore separado, a `KmsPort`, o `KeyService`, a `WormPort`, a destruição de chave com as lápides em três fontes, a união das lápides, o verificador de destruição, a reescrita diária e o que cada adaptador local prova e não prova.

## Keystore

O keystore é uma segunda instância PostgreSQL, com credenciais próprias e migrações Flyway em `okei-platform/src/main/resources/db/keystore/`. O histórico do Flyway fica no próprio banco do keystore, separado do principal, e as versões do keystore não disputam a numeração de `db/migration`. As migrações rodam com o administrador da instância, porque a V1 cria os papéis.

| Tabela | Colunas |
|---|---|
| `kek` | `version` (chave primária, a partir de 1), `wrapped_data_key`, `created_at`, `retired_at` |
| `signer_key` | `key_ref` (UUID aleatório, chave primária), `account_id`, `environment` (`production` ou `sandbox`), `wrapped_key` (60 bytes), `kek_version`, `created_at` |
| `tombstone_log` | `key_ref`, `destroyed_at`, `reason` |
| `maintenance_run` | `task` (só `signer_key_rewrite`), `succeeded_at`: última execução bem-sucedida de cada tarefa |

A V2 tira o `DELETE` direto do `ks_app` e cria a função `destroy_signer_key`; a V3 cria o papel `ks_maintainer`; a V4 tira as colunas secretas das estatísticas do planejador; a V5 cria a `maintenance_run` e os prazos de sessão do `ks_app`. Nenhuma tabela tem dado pessoal. Os instantes vêm do `Clock` da aplicação.

| Papel | Uso | Grants |
|---|---|---|
| `ks_migrator` | Dono das tabelas; nunca usado em runtime | Dono |
| `ks_app` | Runtime dos perfis `api`, `worker` e `seal` | `SELECT` e `INSERT` em `kek`, `signer_key` e `tombstone_log`; `EXECUTE` em `destroy_signer_key`; nenhum `UPDATE` nem `DELETE` |
| `ks_maintainer` | Reescrita diária da `signer_key`, no perfil `worker` | Só `MAINTAIN` na `signer_key` (PostgreSQL 17 ou posterior); `SELECT`, `INSERT` e `UPDATE` na `maintenance_run`; `EXECUTE` em `secret_column_statistics` |

Os três papéis são `LOGIN`, sem `SUPERUSER`, `BYPASSRLS`, `CREATEROLE`, `CREATEDB` nem `REPLICATION`, e a migração não define senha: o ambiente cria e injeta as três. Só os três papéis e o administrador abrem conexão com o banco do keystore (`CONNECT` revogado de `PUBLIC`). Os papéis `app_*` não existem no keystore, os `ks_*` não existem no principal, e nenhuma tabela de um banco aparece no outro. Um gatilho recusa `UPDATE`, `DELETE` e `TRUNCATE` em `tombstone_log` de qualquer papel, inclusive do dono e do administrador. O dono e o administrador ainda conseguem desligar o gatilho (`ALTER TABLE ... DISABLE TRIGGER`, `session_replication_role`); o gatilho protege do uso comum, e as outras duas fontes de lápide cobrem o resto.

O `KeystoreMigrationIT` confere, com listas fixas no teste, as colunas e os tipos, a matriz de grants, os atributos dos papéis, a separação entre os dois bancos e o gatilho do `tombstone_log`.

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

Dois caches em memória, com validade de 60 s contada da gravação pelo `Clock` injetado, sem renovação na leitura: a chave do signatário por `key_ref` e a KEK de dados por versão. A entrada vale em 59,999 s e some em 60 s; com a chave em cache, a leitura não vai ao keystore nem ao KMS. Uma varredura num agendador próprio, a cada segundo, remove as entradas vencidas sem esperar alguém pedir o mesmo `key_ref`. O array guardado é zerado no vencimento, na retirada, quando outra gravação o substitui e no fim da instância. Zerar é higiene de melhor esforço: a JVM pode ter copiado os bytes antes, e a cópia devolvida a quem chamou é responsabilidade de quem chamou. Cada entrada tem a própria trava: a cópia que a leitura devolve e a zeragem acontecem sob ela, e uma leitura que encontra a entrada já zerada por outra thread (substituída, retirada, varrida ou vencida) volta vazia e lê de novo do keystore. Nenhuma leitura devolve bytes zerados nem meio zerados; o `KeyCacheConcurrencyTest` e o `KeyServiceConcurrencyTest` conferem isso com leitores, gravadores, varredura e o relógio pulando o limite dos 60 s ao mesmo tempo. `toString`, exceções e log nunca trazem byte de chave, de `wrapped_key`, de AAD nem da chave mestra.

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

A `WormPort` fica na raiz de `shared` e o adaptador local em `shared.adapters.worm`. A porta tem:

| Operação | O que faz |
|---|---|
| `putIfAbsent(chave, conteúdo)` | Grava só se a chave não existir e devolve o identificador da versão. A segunda gravação sai com `WormObjectExistsException`, e o primeiro conteúdo fica. |
| `read(chave, versão)` | Conteúdo de uma versão; vazio se a chave ou a versão não existe. |
| `list(prefixo)` | Chaves que começam pelo prefixo, em ordem, sem temporários. |
| `versions(chave)` | Versões da chave, da mais antiga para a mais nova. |
| `requireValidKey(chave)` | Recusa a chave fora da regra com `InvalidWormKeyException`. |

A chave tem segmentos separados por `/`, cada um com letras minúsculas, dígitos, `.`, `_` e `-`, começando por letra ou dígito, até 512 caracteres. Barra no início ou no fim, segmento vazio, `..` e maiúsculas são recusados. A porta não tem método de apagar, de mudar retenção nem de configurar o bucket; o `WormPortContractTest` confere a assinatura pública da interface e do adaptador local contra uma lista fixa.

Quem lê a WORM para provar algo usa a versão mais antiga de cada chave e trata mais de uma versão como adulteração. Cada módulo monta só as chaves do próprio prefixo: `tombstones/{ambiente}/{key_ref}` na `privacy` e `checkpoints/` na `audit`.

### Adaptador local

O `LocalWormAdapter` grava num diretório: escreve um arquivo temporário em `.incoming` e cria a chave com um link físico, que falha se a chave existe. Uma queda no meio não deixa objeto parcial na chave, outra instância sobre o mesmo diretório vê os objetos e também recusa a sobrescrita, e o arquivo gravado fica só para leitura. Cada chave tem uma versão, `1`. O bean existe só no modo local e só nos perfis `api`, `worker` e `seal`; no `validator` não há bean da WORM. O diretório vem de `okei.worm.local.directory`: `.okei-local/worm` no perfil `local`, relativo ao diretório de trabalho e criado na primeira gravação; nos testes, um diretório temporário.

O mesmo teste de contrato roda contra o adaptador local e contra um duplo de teste, só em `src/test`, que acrescenta versões a uma chave como uma gravação sem condição num bucket versionado.

O adaptador local não prova:

- imutabilidade diante de quem tem acesso ao sistema de arquivos, que apaga ou troca os arquivos;
- Object Lock em modo compliance e a retenção de cada versão;
- escrita condicional do provedor, nem a versão nova criada por gravação sem condição;
- separação por identidade, em que cada módulo só grava no próprio prefixo.

Esses pontos são conferidos no provedor real.

## Destruição de chave

A `KeyDestruction` (`privacy`, só no perfil `worker`, com o banco principal, o keystore e uma `WormPort`) destrói a chave do signatário em quatro passos, nesta ordem, cada um idempotente:

1. objeto de lápide na WORM, `tombstones/{ambiente}/{key_ref}`, com o JCS de `key_ref`, `destroyed_at` (ISO-8601 em UTC, com milissegundos) e `reason`, gravado só se a chave não existir;
2. no banco principal, numa transação própria, a linha de `signer_key_tombstone` com `ON CONFLICT (key_ref) DO NOTHING` e a chamada do `KeyDestructionHook`, com `COMMIT` antes do passo 3;
3. no keystore, numa transação, a função `destroy_signer_key`, que grava a lápide no `tombstone_log` e apaga a linha de `signer_key` juntas;
4. depois do `COMMIT` do keystore, a chave sai do cache da instância.

O `destroyed_at` é lido uma vez do `Clock` por quem chama, truncado em milissegundos e gravado igual nas três fontes. Os motivos são `retention` (fim da retenção), `data_subject` (pedido do titular aceito) e `controller` (decisão do controlador), iguais nas três fontes. Quando a WORM já tem a lápide, os passos 2 e 3 usam a dela: repetir a destruição com outro motivo ou outro instante não muda nada, e cada fonte guarda a primeira lápide. Destruir um `key_ref` que não existe grava só as lápides.

A ordem WORM, principal, keystore deixa um estado seguro numa queda depois de qualquer passo: a lápide existe antes de a chave sair, e nunca há chave apagada sem a lápide da WORM. A queda depois do passo 1 ou 2 deixa a chave no keystore com lápide; repetir a destruição conclui. A queda antes do `COMMIT` do keystore desfaz o `DELETE` e o `tombstone_log` juntos.

Com a WORM fora do ar, a destruição não começa: sai `KeyDestructionPendingException`, nada é gravado no principal nem no keystore e a chave continua abrindo. Com o principal fora, só a lápide da WORM fica; com o keystore fora, ficam a WORM e o principal, com a chave ainda no keystore. Nos dois casos a repetição conclui.

### Sem transação de quem chama

A destruição recusa ser chamada com transação do banco principal ativa na thread (`DestructionInTransactionException`), antes de qualquer escrita, inclusive a da WORM. O motivo: o passo 2 precisa de `COMMIT` próprio antes do passo 3, e dentro da transação de quem chama o principal só confirmaria no fim dela, depois do keystore. O job do expurgo chama a destruição fora da transação dele.

### Gancho e escopo

O `KeyDestructionHook` é chamado dentro da transação do passo 2, só quando a lápide do principal foi inserida nela e o signatário é conhecido, com a lápide, o escopo e o ator. Quem grava ali usa o mesmo `DataSource` do principal e entra na transação: uma exceção do gancho desfaz a lápide e para a destruição antes do keystore. O gancho padrão não faz nada; o evento de destruição da trilha liga nele. O `DestructionScopeResolver` diz o signatário e o escopo da trilha de um `key_ref`; o padrão não conhece nenhum, e sem signatário conhecido só a lápide é gravada e o relatório marca o `key_ref`. A `privacy` não depende da `audit`: a dependência vai da `audit` para a `privacy`, pelo gancho (`ArchitectureTest`).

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
| 4 | `anchor_extra_version` | Cada chave de `tombstones/` tem uma única versão | Não se corrige; investigação |

O item 3 (lápide e evento da trilha um para um) entra por uma `DestructionVerifier.Check`, que soma achados sem mudar os outros itens. A saída é o relatório, a métrica `okei.privacy.destruction.verifier.findings` com o rótulo `alert` (uma série por alerta, sem `key_ref` em rótulo), o contador `okei.privacy.destruction.verifier.runs` com `result` e uma linha de log por alerta com o nome e a contagem. O `worker` roda o verificador uma vez por dia (`okei.privacy.destruction-verifier.cron`, padrão `0 30 3 * * *` em UTC), com ShedLock; quem chama também o roda ao fim de cada lote do expurgo e no fim do runbook.

## Reescrita diária

O `DELETE` deixa a tupla morta na página, e o `VACUUM` comum compacta a página sem zerar o espaço livre: no teste com a chave destruída como última tupla da página, os 60 bytes da `wrapped_key` continuaram no arquivo da tabela depois do `VACUUM` comum. A `KeystoreRewrite` reescreve a `signer_key` com `VACUUM (FULL, VERBOSE)` pelo papel `ks_maintainer` e `lock_timeout` curto (`okei.keystore.rewrite.lock-timeout`, padrão 500 ms). A reescrita grava a tabela num arquivo novo só com as linhas vivas. As rodadas são de hora em hora (`okei.keystore.rewrite.cron`, padrão `0 0 * * * *` em UTC, com ShedLock), e a reescrita só roda quando a última bem-sucedida, gravada na tabela `maintenance_run` do keystore (V5), tem 23 h ou mais: uma reescrita por dia, e uma rodada que falha é repetida na hora seguinte. Conta como sucesso só a reescrita que não copiou tupla morta e que deixou as colunas secretas sem estatística. Uma transação aberta antes da destruição, que ainda enxerga a tupla morta, faz a reescrita copiá-la; o `VERBOSE` informa "dead row versions cannot be removed yet", a rodada sai como `DEAD_ROWS_KEPT`, soma em `okei.keystore.rewrite.dead.rows.kept` e é repetida na hora seguinte. Para nenhuma sessão do runtime segurar esse horizonte, o `ks_app` tem `idle_in_transaction_session_timeout` de 60 s e `statement_timeout` de 30 s (V5); slots de replicação e sessões de administração ficam com o alerta de horizonte da operação. Sem a trava, a reescrita falha por `lock_timeout` sem deixar as escritas do `ks_app` esperando além dele. O `MAINTAIN` também deixa o `ks_maintainer` fazer `LOCK TABLE`, `CLUSTER` e `REINDEX` na `signer_key`: com essa credencial dá para prender a tabela, o que é indisponibilidade, não acesso a chave.

| Métrica ou alerta | Significado |
|---|---|
| `okei.keystore.rewrite.duration` | Duração das reescritas bem-sucedidas; acima de 5 s, o método muda |
| `okei.keystore.rewrite.last.success` | Instante da última reescrita bem-sucedida gravada em `maintenance_run`, em segundos desde a época. O alerta de verdade é sobre ela: agora menos o máximo entre as instâncias acima de 24 h, o que pega também o agendamento que não roda |
| `okei.keystore.rewrite.failures` | Rodadas que falharam |
| `okei.keystore.rewrite.overdue` e o log `keystore_rewrite_overdue` | Sinal da própria rodada: ela falhou 24 h ou mais depois da última reescrita bem-sucedida gravada (ou da subida da instância, se nunca houve uma); o reinício não zera a contagem |
| `okei.keystore.rewrite.dead.rows.kept` | Tuplas mortas que a reescrita teve de copiar; a rodada não conta como sucesso |
| `okei.keystore.rewrite.secret.statistics` e o log `keystore_secret_statistics` | Coluna secreta com estatística do planejador ou alvo diferente de 0; a rodada falha |

O papel vem de `okei.keystore.maintenance.username` e `.password` (no perfil `local`, `ks_maintainer` com `OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD`), no banco de `okei.keystore.datasource.url` ou de `okei.keystore.maintenance.url`. O tamanho medido é de cerca de 193 bytes por chave com o índice, com 10 mil chaves.

### Estatísticas do planejador

O `ANALYZE`, inclusive o do autovacuum, guarda amostras das colunas em `pg_statistic` (até 101 valores no histograma), e a reescrita não mexe nelas. Sem cuidado, uma `wrapped_key` amostrada sobrevive à destruição e à reescrita, e qualquer papel com `SELECT` na tabela a lê por `pg_stats`. A V4 do keystore põe alvo de estatística 0 nas colunas de material secreto (`signer_key.wrapped_key` e `kek.wrapped_data_key`), o que tira a coluna do `ANALYZE`, e apaga com `pg_clear_attribute_stats` o que já estava gravado: o alvo 0 sozinho não apaga as estatísticas antigas. Toda coluna `bytea` do keystore precisa estar nessa lista, e o `KeystoreMigrationIT` confere a lista, o alvo 0 e a ausência de linha em `pg_statistic` depois de um `ANALYZE`. Depois do `VACUUM FULL`, a reescrita chama `secret_column_statistics()` (só uma contagem, pelo `ks_maintainer`) e, se houver estatística ou alvo diferente de 0, a rodada falha com o alerta `keystore_secret_statistics` e a métrica `okei.keystore.rewrite.secret.statistics`. O `KeystoreRewriteIT` também procura os 60 bytes no arquivo de `pg_statistic` e no TOAST dela (`pg_toast_2619`) depois da destruição, de um `ANALYZE`, da reescrita e de um `CHECKPOINT`.

## Janela da chave destruída

A destruição não apaga as cópias de recuperação do keystore. Depois dela, a chave embrulhada continua no WAL arquivado, nos backups-base e nos snapshots, e quem lê essas cópias ou os arquivos do banco e também tem `Decrypt` da KEK de dados no KMS reconstrói a chave. A união das lápides não protege desse caso, porque quem lê o WAL não passa por ela. A reescrita diária reduz a janela; ela não a fecha.

| Momento | O que existe | Quem reconstrói a chave |
|---|---|---|
| `COMMIT` do passo 3 | A linha sai da `signer_key`; outra instância serve a chave do cache por até 60 s | Ninguém pela aplicação, fora o cache de até 60 s |
| Até a reescrita diária (no máximo 24 h) | A chave na tupla morta ou no espaço livre da página, no WAL e nas páginas do backup-base | Quem lê os arquivos do keystore, o WAL arquivado ou um backup e tem `Decrypt` no KMS |
| Da reescrita até 7 dias depois dela | A chave no WAL arquivado, nos backups-base e nos snapshots anteriores à reescrita | Quem lê ou restaura essas cópias e tem `Decrypt` no KMS |
| Sem prazo, até a mitigação do `pg_wal` existir | A chave no `pg_wal` ativo do primário e do standby: o segmento reciclado guarda os bytes antigos até o WAL voltar a ele | Quem lê os arquivos do keystore (primário ou standby) e tem `Decrypt` no KMS |
| Depois de 8 dias | A chave não existe em nenhuma cópia de recuperação; o `pg_wal` ativo e os blocos liberados seguem os parágrafos abaixo | Ninguém pelas cópias de recuperação |

A janela das cópias de recuperação é de no máximo 8 dias depois da destruição: até 24 h até a reescrita, mais os 7 dias de retenção das cópias do keystore. Uma rodada da reescrita que falha é repetida na hora seguinte, e uma rodada que copiou tupla morta não conta como reescrita.

O `pg_wal` ativo não tem prazo hoje. O PostgreSQL recicla os segmentos de WAL depois dos checkpoints e mantém os já usados; um segmento reciclado guarda os bytes antigos até o WAL voltar a ele e escrever por cima. A configuração de WAL (`checkpoint_timeout`, `min_wal_size`, `wal_keep_size`) não limita esse tempo: num keystore com pouca escrita, o segmento pode guardar a chave destruída indefinidamente. O standby recebe o mesmo WAL e tem o mesmo problema. A mitigação é um job que, depois da reescrita diária, roda `pg_switch_wal()` e `CHECKPOINT` até dar uma volta inteira nos segmentos do `pg_wal`, para que todo segmento que tinha a chave seja reescrito. Com ele, o prazo da chave no `pg_wal` fica em até 24 h no primário e até 48 h no standby. Esse job ainda não existe neste código; até ele chegar, o `pg_wal` ativo fica fora da janela de 8 dias. Os blocos de disco que a reescrita libera no volume do primário e do standby não são zerados e não têm prazo. Só o provedor lê esses blocos, e o que eles guardam é a chave embrulhada, que sem `Decrypt` no KMS não abre.

As estatísticas do planejador não guardam a chave: as colunas secretas têm alvo de estatística 0 (V4) e a reescrita confere a ausência delas.

Quem controla a janela:

- a retenção das cópias do keystore no provedor (WAL, backups-base e snapshots automáticos com no máximo 7 dias; snapshot manual e cópia entre regiões negados por IAM);
- o IAM do banco, que diz quem lê o WAL arquivado, baixa ou restaura backup e lê os arquivos, inclusive o `pg_wal` ativo; nenhum papel de runtime tem essas permissões;
- o job de volta nos segmentos do `pg_wal` depois da reescrita, quando existir, que limita o tempo da chave no `pg_wal` ativo a 24 h no primário e 48 h no standby;
- a política e a auditoria do KMS, que dizem quem tem `Decrypt` da KEK de dados e registram cada chamada;
- a separação das duas custódias: ninguém tem ao mesmo tempo acesso às cópias do keystore e `Decrypt` no KMS.

A simulação local não prova a retenção real das cópias, o bloqueio de snapshot por IAM nem o Object Lock da WORM; isso é conferido no provedor real.

