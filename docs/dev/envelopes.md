# Tabelas do envelope e máquinas de estado

A `V10__envelopes.sql` cria as sete tabelas do envelope: `file`, `envelope`, `document`, `signer`, `signature_field`, `signing_link` e `signing_session`. Todas são tabelas de tenant, com a política padrão de `docs/dev/tenant-isolation.md`, RLS forçada, dono `app_migrator` e a chave composta para `account`. Este guia descreve as colunas, as quatro máquinas de estado, a imutabilidade do conteúdo e os grants por papel.

## Tabelas

T são as colunas de tenant: `organization_id`, `account_id` e `environment`, `NOT NULL` nas sete tabelas e copiadas da conta na criação. Os ids são `uuid` gerados pela aplicação (UUIDv7); nenhuma coluna é `serial` nem `identity`. Os instantes vêm do `Clock` da aplicação, sem `DEFAULT` do relógio do banco.

| Tabela | Colunas |
|---|---|
| `file` | `id`, T, `storage_location_id`, `storage_key`, `declared_size_bytes`, `size_bytes`, `sha256`, `pages`, `status`, `rejection_code`, `created_at`, `expires_at` |
| `envelope` | `id`, T, `external_reference`, `signing_order`, `deadline_at`, `allows_refusal`, `otp_moment`, `status`, `created_at`, `status_changed_at`, `concluding_at`, `concluded_at`, `refused_at`, `expired_at`, `canceled_at`, `cancel_reason`, `retention_until`, `image_retention_until`, `purged_at`, `version`, `created_xact` |
| `document` | `id`, `envelope_id`, T, `position`, `name`, `file_id`, `sha256_original`, `sha256_pre_seal`, `sha256_sealed_revision`, `dtbs_sha256`, `sha256_final`, `storage_key_original`, `storage_key_pre_seal`, `storage_key_final`, `status` |
| `signer` | `id`, `envelope_id`, T, `external_reference`, `role`, `signing_position`, `status`, `required_evidence` (jsonb), `otp_required`, `notifications` (jsonb), `key_ref`, `name_enc`, `email_enc`, `phone_enc`, `email_masked`, `phone_masked`, `viewed_at`, `signed_at`, `refused_at`, `canceled_at`, `created_at` |
| `signature_field` | `id`, `document_id`, `signer_id`, T, `page`, `x`, `y`, `width`, `height` |
| `signing_link` | `id`, `signer_id`, T, `token_sha256`, `origin`, `status`, `blocked_until`, `read_until`, `replaced_by`, `created_at` |
| `signing_session` | `id`, `signing_link_id`, T, `session_sha256`, `expires_at`, `created_at` |

`created_xact` é a transação que criou o envelope (`xid8`), gravada pelo gatilho de inserção; ela decide a inserção tardia (seção "Imutabilidade").

### Chaves

- Toda tabela tem `(account_id, organization_id, environment)` para `account (id, organization_id, environment)`. Um envelope com a conta de uma organização e o `organization_id` de outra é recusado com `23503`, também pelo `app_api` com o contexto montado com o trio errado.
- As tabelas filhas referenciam a mãe pelo id e pelo trio de tenant: `document` e `signer` para `envelope`, `document` para `file`, `signature_field` para `document` e para `signer`, `signing_link` para `signer`, `signing_session` para `signing_link`. Uma linha não aponta para a mãe de outra conta.
- `signing_link.replaced_by` referencia `signing_link (id, signer_id)`: o substituto é link do mesmo signatário. Na reemissão, o link antigo sai de `active`, o novo é gravado e só depois o antigo recebe o `replaced_by`.

### Índices únicos

| Índice | Regra |
|---|---|
| `signing_link_token_sha256_key` | `token_sha256` único na tabela inteira, entre tenants: a busca do link pelo hash é global. |
| `signing_session_session_sha256_key` | `session_sha256` único na tabela inteira. |
| `document_file_id_key` | Um arquivo vira um documento só. |
| `document_position_key` | `(envelope_id, position)`: uma posição por documento no envelope. A posição do signatário (`signing_position`) não tem índice único e se repete no envelope paralelo. |
| `signing_link_active_key` | No máximo um link `active` por signatário entre os de origem `creation` ou `reissue`. Os envios da plataforma (`platform_invite` e `platform_reminder`) ficam fora. |

Índices de consulta: `(account_id, environment, created_at, id)` e `(account_id, external_reference)` em `envelope`, `retention_until` em `envelope` só com `purged_at` nulo, `(organization_id, account_id)` em todas e índices nas colunas que apontam para a mãe (`envelope_id`, `document_id`, `signer_id`, `signing_link_id`).

### Restrições de domínio

- `status` de cada tabela só no vocabulário da seção "Máquinas de estado"; `signing_order` em `parallel` ou `sequential`; `otp_moment` em `before_content` ou `before_signing`; `role` em `party` ou `witness`; `origin` em `creation`, `reissue`, `platform_invite` ou `platform_reminder`.
- Hashes (`sha256`, `sha256_original` e os de selo, `token_sha256`, `session_sha256`) com 32 bytes. `size_bytes` e `declared_size_bytes` não negativos, `pages` positivo; no campo, página positiva, largura e altura positivas e coordenadas finitas (os limites recusam NaN e infinito). `signing_position` positivo e `position` do documento não negativo.
- Chaves de objeto (`storage_key` e as três do documento) no formato da `ObjectKeys`: segmentos com letras ASCII, dígitos, `.`, `_` e `-`, sem `.` nem `..`, até 1024 caracteres. Espaço, `@` e acento não entram.
- Colunas `*_enc` com pelo menos 29 bytes, o tamanho mínimo do texto cifrado de campo (versão, nonce e tag). Texto claro curto, como um e-mail ou telefone, é recusado; texto claro longo passa pelo `CHECK`, e a regra que impede gravá-lo é a cifra na aplicação. O signatário tem e-mail ou telefone cifrado, e cada `*_masked` existe só junto da coluna cifrada dela.
- `external_reference` e `document.name` com 1 a 255 caracteres; `envelope.cancel_reason` com 1 a 500 caracteres; `rejection_code` em `snake_case` com até 64 caracteres.
- Coerência de estado no envelope: `concluding_at` presente só em `concluding` e `completed`, `concluded_at` só em `completed`, `refused_at` só em `refused`, `expired_at` só em `expired`, `canceled_at` só em `canceled`, e o inverso; `cancel_reason` só em `canceled`; `status_changed_at` não antes de `created_at`. No signatário: `signed_at`, `refused_at` e `canceled_at` só no estado deles, e `viewed_at` presente em `viewed`. No arquivo: `valid` com tamanho, hash e páginas, e `rejection_code` só em `rejected`.

### Estatística do planejador

As colunas pessoais, pseudonimizadas e secretas ficam com `SET STATISTICS 0`: `signer.name_enc`, `email_enc`, `phone_enc`, `email_masked`, `phone_masked` e `external_reference`, `envelope.external_reference` e `cancel_reason`, `document.name`, `signing_link.token_sha256` e `signing_session.session_sha256`. Com o alvo 0, o `ANALYZE` não grava amostra desses valores em `pg_statistic`. O `SchemaConstraintsIT` confere o `attstattarget` de cada uma contra lista fixa e roda o `ANALYZE` com linhas nas sete tabelas: nenhuma linha dessas colunas em `pg_statistic`, e a de `envelope.status` aparece como controle. Coluna nova com dado desse tipo entra na lista e na migração.

### Texto em claro

As únicas colunas de texto livre são as `*_masked`, `external_reference`, `document.name`, `envelope.cancel_reason` e `rejection_code`; as outras colunas de texto têm domínio fechado ou o formato de chave de objeto. `document.name` e `cancel_reason` ficam em claro, fora de log, métrica, outbox e trilha, e são anulados no expurgo. Nome, e-mail e telefone do signatário só ficam nas `*_enc` e, mascarados, nas `*_masked`.

## Máquinas de estado

As quatro máquinas ficam em `envelopes.state`, em tipos puros: `StateMachine`, as enumerações de estado e `StateMachines`, sem Spring, JDBC nem `TenantContext` (regra do `ArchitectureTest`, transitiva, com iscas a um e a dois saltos). O mesmo estado de origem e destino não é transição. Uma transição fora da tabela lança `InvalidStateTransitionException` (409, código `invalid_state_transition`), com mensagem fixa e sem dado do recurso.

| Máquina | Origem | Destinos |
|---|---|---|
| envelope | `in_progress` | `concluding`, `refused`, `expired`, `canceled` |
| envelope | `concluding` | `completed` |
| documento | `pending` | `sealing`, `no_final` |
| documento | `sealing` | `completed` |
| signatário | `pending` | `viewed`, `signed`, `refused`, `canceled` |
| signatário | `viewed` | `signed`, `refused`, `canceled` |
| link | `active` | `blocked`, `replaced`, `read_only`, `inactive` |
| link | `blocked` | `active`, `replaced`, `inactive` |
| link | `read_only` | `inactive` |

Os outros estados não têm saída: `completed`, `refused`, `expired` e `canceled` no envelope, `completed` e `no_final` no documento, `signed`, `refused` e `canceled` no signatário, `replaced` e `inactive` no link. `concluding` não aceita cancelamento nem expiração.

Cascata: quando o envelope vai a `refused`, `expired` ou `canceled`, o signatário em `pending` ou `viewed` vai a `canceled` e o documento em `pending` vai a `no_final`. `StateMachines.cascadeOf` declara a regra; quem muda o estado do envelope grava a cascata na mesma transação.

Vocabulário: o valor de cada estado é o mesmo na coluna `status` e no JSON da API, sem tipo de mapeamento. Cada enumeração guarda só o texto e o serializa com `@JsonValue`. `canceled` tem um `l`. O arquivo tem `awaiting_upload`, `valid` e `rejected`, na `FileStatus` do módulo `files`.

### A tabela no banco

A função `status_transition_allowed(machine, from, to)` guarda a mesma tabela, e um gatilho `BEFORE` em `envelope`, `document`, `signer` e `signing_link` a confere em cada `UPDATE`. O gatilho roda depois que o `UPDATE` travou a linha e compara com a versão travada (`OLD`): duas transações que mudam o mesmo envelope não partem do mesmo estado, e a segunda vê o estado que a primeira gravou. Erros, com mensagem fixa:

| SQLSTATE | Motivo |
|---|---|
| `EN001` | Mudança de estado fora da tabela, ou linha inserida fora do estado inicial (`in_progress`, `pending`, `pending`, `active`). |
| `EN002` | Instante incoerente: no envelope, a transição grava `status_changed_at` não anterior ao atual e o instante do novo estado igual a ele, sem mudar os instantes já gravados (por exemplo, apagar `concluding_at` na ida a `completed`); no signatário, cada instante é gravado uma vez, na transição. Sem mudança de estado, nenhum instante muda. |
| `EN003` | Conteúdo imutável (seção "Imutabilidade"). |

O UPDATE que mantém o estado e os instantes passa, como a nova tentativa de selo em `sealing`. Nada além do estado e dos instantes é conferido pelo gatilho de transição; as outras colunas ficam com os grants e o gatilho de imutabilidade.

### Quem grava o estado

O repositório chama a máquina antes do `UPDATE` e grava só se a linha ainda está no estado de origem (`WHERE id = ? AND status = ?`); o banco repete a conferência. `status_changed_at` e o instante do novo estado vêm do `Clock` do chamador.

Regra única de tempo: o instante do `Clock` é truncado no microssegundo antes de ir ao banco, nunca arredondado (`DatabaseTime.toColumn`). `.123456999` grava `.123456`, e um relógio que não volta grava instantes que não voltam.

## Imutabilidade

Depois de criado, o conteúdo do envelope não muda pelos papéis de runtime:

- Grants: nenhum papel de runtime tem `UPDATE` em `id`, nas colunas T, em `created_at`, `token_sha256`, `session_sha256`, `key_ref`, `created_xact`, `document.file_id`, `document.sha256_original`, `document.position`, `document.envelope_id`, `signer.role`, `signer.signing_position`, `signer.envelope_id`, em `signature_field` nem nas colunas de configuração do envelope. Nenhum tem `DELETE` nem `TRUNCATE` nas sete tabelas; o expurgo é função própria. A tentativa é recusada com `42501`.
- Inserção tardia: documento, signatário e campo só entram no envelope na transação que o criou. O gatilho de inserção do envelope grava `created_xact = pg_current_xact_id()`, sem grant de `INSERT` nem de `UPDATE` na coluna, e os gatilhos de inserção de `document`, `signer` e `signature_field` exigem que o envelope (do documento e do signatário, no campo, que precisam ser do mesmo envelope) tenha `created_xact` igual à transação corrente. A leitura passa pela RLS de quem insere. Fora disso: `EN003`. Link e sessão entram depois, na reemissão e na abertura da página.
- Contato do signatário: os `*_enc` e `*_masked` mudam só com o signatário em `pending` ou `viewed` (correção de contato no reenvio). Em `signed`, `refused` ou `canceled`: `EN003`.
- Arquivo: depois de sair de `awaiting_upload`, estado, local, chave, tamanhos, hash, páginas e código de recusa não mudam (`EN003`).

Os gatilhos valem para todo papel, inclusive o dono e o administrador. O expurgo, que anula `document.name`, `cancel_reason` e os mascarados, chega com função própria e com a regra de gatilho dela.

Limite declarado: `created_xact` compara ids de transação de 64 bits, que não se repetem no mesmo cluster. Numa restauração lógica (`pg_dump` e `pg_restore`) para um cluster novo, o contador recomeça e uma transação nova pode receber o id gravado num envelope antigo, e só a transação com esse id aceitaria conteúdo nele. A restauração física e o `pg_upgrade` preservam o contador. Depois de uma restauração lógica, o procedimento avança o contador do cluster novo além do maior `created_xact` antes de liberar a aplicação.

## Grants por papel

Matriz fixa no `EnvelopeImmutabilityIT`. Colunas não listadas ficam sem o privilégio. O privilégio de tabela só aparece onde a linha diz "todas".

| Papel | Tabela | `SELECT` | `INSERT` | `UPDATE` |
|---|---|---|---|---|
| `app_api` | `file` | todas | `id`, T, `storage_location_id`, `storage_key`, `declared_size_bytes`, `status`, `created_at`, `expires_at` | `status`, `size_bytes`, `sha256`, `pages`, `rejection_code` |
| `app_api` | `envelope` | todas | `id`, T, `external_reference`, `signing_order`, `deadline_at`, `allows_refusal`, `otp_moment`, `status`, `created_at`, `status_changed_at`, `retention_until`, `image_retention_until`, `version` | `status`, `status_changed_at`, os cinco instantes de transição, `cancel_reason`, `version` |
| `app_api` | `document` | todas | `id`, `envelope_id`, T, `position`, `name`, `file_id`, `sha256_original`, `storage_key_original`, `status` | `status` |
| `app_api` | `signer` | todas | todas, menos os quatro instantes | `status`, os quatro instantes, `*_enc` e `*_masked` |
| `app_api` | `signature_field` | todas | todas | nenhuma |
| `app_api` | `signing_link` | todas, menos `token_sha256` | `id`, `signer_id`, T, `token_sha256`, `origin`, `status`, `created_at` | `status`, `blocked_until`, `read_until`, `replaced_by` |
| `app_api` | `signing_session` | todas, menos `session_sha256` | todas | nenhuma |
| `app_worker` | `file`, `envelope`, `document`, `signer`, `signature_field` | todas | nenhuma | `envelope`: `status`, `status_changed_at`, os cinco instantes, `version`; `document`: `status`; `signer`: `status`, `canceled_at` |
| `app_worker` | `signing_link` | todas, menos `token_sha256` | as mesmas do `app_api` | `status`, `read_until` |
| `app_seal` | `document` | todas | nenhuma | `status` e as colunas de selo (`sha256_pre_seal`, `sha256_sealed_revision`, `dtbs_sha256`, `sha256_final`, `storage_key_pre_seal`, `storage_key_final`) |

O `app_worker` não tem acesso a `signing_session`, o `app_seal` não tem acesso às outras seis tabelas, e o `app_validator` não tem acesso a nenhuma. Os gatilhos chamam `status_transition_allowed` com o papel de quem grava: `app_api`, `app_worker` e `app_seal` têm `EXECUTE` nela.

## Repositórios

`EnvelopeRepository` e `SigningLinkRepository` (`envelopes.internal`) e `FileRepository` (`files.internal`) implementam `TenantScoped` e só rodam no contexto aberto pelo `TenantContext`. Gravam as linhas novas no estado inicial e mudam o estado pela máquina. Nenhum lê os hashes de token e de sessão.

Falha de gravação: toda exceção do JDBC sai como `TableAccessException`, só com a tabela, a operação e o SQLSTATE, sem a causa. Para os papéis de runtime, o PostgreSQL já omite a linha recusada da mensagem, porque as tabelas têm RLS; o administrador, que não passa pela RLS, recebe `Failing row contains (...)` com a linha inteira. O repositório não anexa a mensagem em nenhum dos dois casos.

## Verificação

| Teste | O que confere |
|---|---|
| `SchemaConstraintsIT` | Colunas, tipos e nulabilidade contra lista fixa; colunas T `NOT NULL`; ids sem `serial`, `identity` nem padrão; colunas de texto e `jsonb` contra lista fixa; índices pela definição do catálogo; cada índice único com isca e controle, inclusive o hash de token repetido entre tenants (só o mesmo hash colide); cada `CHECK` com isca, com os gatilhos e as chaves desligados na transação, e controles que passam; a chave composta contra o trio incoerente pelo `app_api`; contato em claro recusado pelo `app_api`; falhas de gravação pelos repositórios sem a linha na exceção nem no log. |
| `RlsCatalogIT` | As sete tabelas na lista fixa, com a política padrão e a chave composta; isca com a política de `envelope` sem `environment` e `signer` sem a chave. |
| `EnvelopeTenantIsolationIT` | Linhas da conta A criadas pelo caminho real (repositórios no `TenantContext`, como `app_api`); `app_api` e `app_worker` na conta irmã, em outra organização e na conta A em `sandbox` leem zero linhas, mudam e apagam zero linhas e têm o `INSERT` com o trio de A recusado pela política; no contexto de A em produção, as operações alcançam a linha. |
| `EnvelopeTransitionIT` | Todos os pares de cada máquina pelo `app_api`, e os do `app_worker` nas colunas dele, com relógio em segundo inteiro, `.500` e microssegundos; os casos de `EN002`; estado inicial; truncamento no microssegundo; 16 transações por rodada, 8 de cancelamento e 8 de conclusão sobre o mesmo envelope, 200 rodadas, três execuções, com exatamente um vencedor por rodada. |
| `TransitionParityIT` | Cada par de cada máquina, inclusive o mesmo estado, com o mesmo veredito no Java, na função de tabela e no `UPDATE` direto do `app_api`. |
| `EnvelopeImmutabilityIT` | Matriz de grants fixa; troca de documento, hash, posição, envelope, papel, `key_ref`, posição do signatário, campo, hash de link e de sessão, configuração do envelope e chave de arquivo recusadas com `42501` para `app_api`, `app_worker` e `app_seal`; nenhum `DELETE`; arquivo `valid` imutável; contato que muda em `pending` e `viewed` e não depois; inserção tardia recusada e a da mesma transação aceita; campo com documento e signatário de envelopes diferentes recusado. |
| `StateMachineTest` | Cada par de cada máquina contra a tabela fixa, a mensagem fixa do erro, os estados terminais e a cascata. |
| `StatusVocabularyTest` | Valor de cada estado igual à lista fixa no JSON e no `CHECK` da migração, um único texto por estado e nenhum tipo de mapeamento nos módulos. |
| `LogPiiScanTest` | Falha de `INSERT` e `UPDATE` em cada repositório com o driver devolvendo a linha inteira: nem o log nem a exceção trazem os canários de contato cifrado, chave de objeto, referência, nome do documento, motivo e código de recusa. |
