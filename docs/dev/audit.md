# Trilha encadeada

Este guia descreve a trilha do módulo `audit`: as tabelas, as cadeias por escopo e ambiente, o evento e o que o hash cobre, o `append`, o catálogo de eventos, o ator, o evento de destruição de chave, o item 3 do verificador de destruição e os limites. O verificador da cadeia e dos checkpoints, no modo só com o banco, está em `docs/dev/audit-verify.md`. O job do checkpoint carimbado, a escrita na WORM e a parada persistente estão em `docs/dev/anchor.md`.

## Tabelas

A `V11__audit_trail.sql` cria quatro tabelas. Nomes em inglês e snake_case; o `AuditImmutabilityIT` confere as colunas, os tipos e os índices únicos por lista fixa.

| Tabela | Colunas |
|---|---|
| `audit_chain` | `environment`, `scope_type`, `scope_id`, `organization_id`, `account_id` (nulo só no escopo `organization`), `last_seq` (padrão 0), `last_hash` (nulo só com `last_seq` 0), `envelope_id` (gerada: o `scope_id` no escopo `envelope`, nula nos outros). Chave primária `(environment, scope_type, scope_id)`; chave estrangeira `(envelope_id, account_id, organization_id, environment)` para `envelope` |
| `audit_event` | `environment`, `scope_type`, `scope_id`, `seq`, `organization_id`, `account_id` (nulo só no escopo `organization`), `prev_hash` (nulo só no `seq` 1), `hash`, `event_type`, `occurred_at`, `actor_type`, `actor_id`, `on_behalf_of`, `payload` (`jsonb`, sempre objeto). Chave primária, que é o índice único, `(environment, scope_type, scope_id, seq)` |
| `audit_checkpoint` | `environment` e `id`, com chave primária `(environment, id)`; `created_at`, `leaf_count` (aceita zero), `merkle_root`, `prev_checkpoint_hash` (nulo só no `id` 1), `checkpoint_hash`, `tsa_token`, `tsa_gen_time`, `worm_key`, `worm_version_id` |
| `audit_checkpoint_leaf` | `environment`, `checkpoint_id`, `leaf_index`, `scope_type`, `scope_id` (o escopo como id opaco), `seq`, `head_hash`, `proof`. Chave estrangeira `(environment, checkpoint_id)` para `audit_checkpoint (environment, id)` |

A cabeça de escopo `envelope` referencia o envelope com o mesmo tenant. Uma conta não cria antes a cabeça de um envelope que ainda não existe, nem a de um envelope de outra conta ou organização (`23503`). Os eventos não têm a chave própria: o gatilho de encadeamento exige o escopo e o tenant da cabeça. Com a chave, o envelope que tem cadeia não pode ser apagado, e o expurgo precisa manter a linha do envelope.

`audit_chain` e `audit_event` são tabelas de tenant, com RLS forçada e a política padrão `tenant_isolation` de `docs/dev/tenant-isolation.md`, inclusive a condição de `app.xact_id`. As duas referenciam `account (id, organization_id, environment)` pela chave composta e `organization (id)` por `organization_id`, como `api_credential`, porque `account_id` aceita nulo.

As tabelas de checkpoint não têm dado de tenant: o ambiente separa a âncora de produção da do sandbox e não identifica tenant. Cada ambiente tem a própria sequência de checkpoints, e a folha que aponta o checkpoint do outro ambiente é recusada pela chave estrangeira. As duas nasceram sem nenhum grant para os papéis de runtime e ficam fora da lista de tabelas de tenant do `RlsCatalogIT`. A `V15__anchor_checkpoint_job.sql` dá `SELECT` e `INSERT` só ao `app_worker`, o papel do job de checkpoint, e acrescenta o gatilho `audit_checkpoint_immutable`, que recusa `UPDATE`, `DELETE` e `TRUNCATE` nas duas para todo papel, inclusive o dono e o administrador. O job lê e grava pelo `DataSource`, sem repositório, como o verificador lê pela conexão de quem chama; o guia dele é `docs/dev/anchor.md`.

## Escopos e cadeias

Cada cadeia é chaveada por ambiente, tipo de escopo e id. Os tipos são uma lista fixa:

| Tipo | `scope_id` | `account_id` | Para quê |
|---|---|---|---|
| `envelope` | id do envelope | a conta do envelope | A trilha de cada envelope |
| `account` | id da conta | a própria conta | Credenciais da conta, resumos e pedidos do titular |
| `organization` | id da organização | nulo | O que não pertence a uma conta: credencial de organização, provisionamento, desativação e reativação da organização e os resumos da credencial de organização |

O escopo `organization` tem uma cadeia por organização e ambiente: a mesma organização em `production` e em `sandbox` tem duas cadeias independentes, cada uma começando em `seq` 1. `account_id` é nulo se e só se o escopo é `organization` (`CHECK` nas duas tabelas), e no escopo `organization` o `scope_id` é o `organization_id` (`CHECK`). No escopo `account`, o `scope_id` é o `account_id`.

A política não muda para a linha da organização: com `account_id` nulo, ela aparece só no contexto `org` da própria organização e do mesmo ambiente. O contexto `account` de qualquer conta da organização, o `org` de outra organização e o contexto do outro ambiente não a veem, e o `append` nesses contextos não acha a cabeça.

## Evento e hash

O hash é `SHA-256(JCS(evento sem o campo hash))`, em hexadecimal minúsculo, com a JCS da raiz de `shared` e o SHA-256 do JDK. Existe um só cálculo, o `EventHash` de `audit.internal`, usado pelo `append` e pelo verificador. O evento hasheado é:

```json
{
  "organization_id": "<uuid>", "account_id": "<uuid> ou null", "environment": "production",
  "scope": "envelope:<uuid>", "seq": 7, "prev_hash": "<hex> ou null",
  "type": "signer.signed", "occurred_at": "2026-12-07T17:03:22.418Z",
  "actor": { "type": "credential", "id": "<uuid>" }, "on_behalf_of": null,
  "data": { }
}
```

O tenant fica no nível de cima. `organization_id`, `account_id` e `environment` estão sempre presentes, com `null` só onde a linha guarda nulo. O mesmo conteúdo em duas contas, ou em dois ambientes, dá hashes diferentes, e um escopo movido para outra conta pelo administrador deixa de recalcular. `occurred_at` sai em UTC com milissegundos; o `append` trunca o instante em milissegundos antes de gravar, e o texto hasheado é função do valor gravado. Os números de `data` lidos de volta do `jsonb` (que os guarda como `numeric`) dão o mesmo hash do momento do `append`.

O que o hash prova: o encadeamento dos eventos de cada escopo e a ligação de cada evento ao tenant e ao ambiente. O que não prova: que cada evento veio de uma ação legítima. Um evento gravado depois do último checkpoint fica sem âncora externa até o checkpoint seguinte.

O `EventHashTest` confere um evento de exemplo contra o hash literal no teste, calculado também pelo pacote Python `rfc8785` 0.1.4 sobre o arquivo `target/audit-hash/event-sample.json` que o teste grava, e confere que mudar cada campo muda o hash.

## Cabeça da cadeia

A cabeça (`audit_chain`) guarda o último `seq` e o último hash do escopo. Ela é protegida por gatilhos, sem função `SECURITY DEFINER`: a função daria a mesma garantia contra o papel de runtime, o dono desligaria uma ou outra, e ela poria mais uma função na lista de funções privilegiadas e tiraria o `append` do padrão do `TenantContext`.

| Gatilho | Tabela | Regra |
|---|---|---|
| `audit_chain_guard` | `audit_chain` | Na criação, só `last_seq = 0` e `last_hash` nulo. Na atualização, só `last_seq` e `last_hash` mudam, com `last_seq` igual ao antigo mais 1 e o evento `(escopo, last_seq novo)` existente, com `hash` igual ao `last_hash` novo e `prev_hash` igual ao `last_hash` antigo. `DELETE` e `TRUNCATE` recusados |
| `audit_event_chains` | `audit_event` | Na inserção, só `seq = last_seq + 1` e `prev_hash = last_hash` da cabeça do escopo, com o mesmo `organization_id` e `account_id` da cabeça. Sem cabeça visível, recusa |
| `audit_event_head_covers` | `audit_event` | No `COMMIT` (gatilho de restrição adiado), recusa o evento que a cabeça não alcançou. Sem ele, um evento gravado sem avançar a cabeça travaria o `append` seguinte do escopo |
| `audit_event_immutable` | `audit_event` | Recusa `UPDATE`, `DELETE` e `TRUNCATE`, para todo papel, inclusive o dono e o administrador. `INSERT ... ON CONFLICT DO UPDATE` para no gatilho de encadeamento e, sem ele, neste |

Os gatilhos são `SECURITY INVOKER`, com `SET search_path = pg_catalog, pg_temp` e nomes qualificados: leem a cabeça e o evento pela RLS de quem grava, e uma tabela temporária com o nome de uma tabela da trilha não os engana. As recusas têm SQLSTATE próprio e mensagem fixa, sem dado: `AT001` (evento imutável), `AT002` (cabeça), `AT003` (evento que não encadeia) e `AT004` (evento que a cabeça não alcançou).

A condição "o evento existe na mesma transação" não é usada: comparar `xmin` falharia com savepoint, e o encadeamento conferido nos gatilhos já impede avançar a cabeça sem evento.

Privilégios dos papéis que chamam o `append` (`app_api`, `app_worker` e `app_seal`; o papel da ferramenta de operação entra quando for criado): `SELECT` e `INSERT` em `audit_chain`, `UPDATE` só em `last_seq` e `last_hash` (o `SELECT ... FOR UPDATE` exige `UPDATE` em alguma coluna) e `SELECT` e `INSERT` em `audit_event`. Nenhum `UPDATE`, `DELETE` nem `TRUNCATE` em `audit_event`. O `app_validator` não tem acesso. O `AuditChainHeadIT` e o `AuditImmutabilityIT` conferem as duas matrizes por lista fixa.

## Append

```java
trail.startChain(AuditScope.envelope(envelopeId));
AppendedEvent event =
    trail.append(AuditScope.envelope(envelopeId), AuditEventTypes.ENVELOPE_CREATED, data);
```

`AuditTrail` é a interface pública. Os dois métodos rodam na transação de negócio de quem chama, aberta pelo `TenantContext`, e o escritor interno tem `@Transactional(propagation = MANDATORY)`. Sem transação ativa, inclusive com `SUPPORTS` sem transação em curso, a chamada falha com `AuditOutsideTransactionException` antes de qualquer SQL.

Criação da cabeça: a cabeça de um escopo novo nasce em `startChain`, chamado por quem cria o escopo, na mesma transação e no contexto da conta, com `last_seq` 0. O `append` não cria cabeça: sem ela, recusa com `CHAIN_NOT_FOUND`. Assim um escopo de outra conta, de outra organização ou do outro ambiente nunca vira uma cadeia nova por engano. Regras do `startChain`:

- `envelope`: contexto `account`, que é a conta do envelope, com o envelope já gravado na mesma transação ou antes;
- `account`: contexto da própria conta ou o `org` da organização dela (a criação da conta é o evento 1 da cadeia da conta, na transação da criação, aberta no escopo `org`);
- `organization`: contexto `org` da própria organização.

O `append`:

1. depois do formato do tipo, copia os dados numa leitura só, em profundidade, e confere e grava essa cópia imutável: um mapa que muda entre as leituras, ou uma lista mexida por quem chamou depois do `append`, não atravessa a conferência;
2. confere, antes de qualquer SQL e nesta ordem: o formato do tipo (dois a quatro nomes em minúsculas separados por ponto); o tipo no catálogo (`UNKNOWN_TYPE`); os dados, dentro dos limites de leitura do `Jcs.parse` (até `Jcs.MAX_NESTING_DEPTH`, 500 níveis de aninhamento, nomes até `Jcs.MAX_NAME_LENGTH` e textos até `Jcs.MAX_STRING_LENGTH` caracteres), nos tipos aceitos pela JCS (sem surrogate isolado e sem inteiro fora de ±(2^53 - 1)) e sem o caractere nulo em texto ou nome, em qualquer nível, que o `jsonb` recusaria com `22P05` derrubando a transação de negócio (`INVALID_EVENT`); o ator declarado; a regra do ator plataforma; e os campos contra o catálogo (`UNKNOWN_FIELD`, `MISSING_FIELD` ou `INVALID_FIELD`). A conferência dos limites vem antes da canonicalização, que percorre o mapa sem limite de profundidade: um mapa fundo demais montado em código sai como `INVALID_EVENT`, e não como `StackOverflowError`. O verificador relê o payload pelo `Jcs.parse`, com as mesmas constantes, e o `append` não grava o que ele não leria;
3. lê o ambiente do contexto de tenant (`TenantContext.currentScope()`) e faz `SELECT organization_id, account_id, last_seq, last_hash FROM audit_chain WHERE (environment, scope_type, scope_id) = (?, ?, ?) FOR UPDATE`;
4. lê o instante do `Clock` depois da trava, truncado em milissegundos;
5. adia para o `COMMIT` a conferência `audit_event_head_covers` (`SET CONSTRAINTS ... DEFERRED`), para o append passar mesmo se quem chama fez `SET CONSTRAINTS ALL IMMEDIATE`, e grava o evento com `seq = last_seq + 1`, `prev_hash = last_hash` e o tenant da cabeça, e atualiza a cabeça, nessa ordem, que é a que os gatilhos exigem;
6. devolve um `AppendedEvent` imutável com o ambiente, o escopo, o `seq`, o hash e o tipo gravados. O outbox usa o `seq` como `sequence`.

Escritores concorrentes no mesmo escopo esperam a trava da cabeça e saem com `seq` contíguo; escopos diferentes não se bloqueiam. Um `append` desfeito por `ROLLBACK` não deixa lacuna. O `AuditAppendConcurrencyIT` roda 50 escritores, cada um com a própria conexão do `app_api`, e mede a latência sem critério de aprovação.

Recusas: `AuditRejectedException` com um motivo (`NO_ACTOR`, `ACTOR_CHANGED`, `PLATFORM_NOT_AUTOMATIC`, `INVALID_EVENT`, `UNKNOWN_TYPE`, `UNKNOWN_FIELD`, `MISSING_FIELD`, `INVALID_FIELD`, `SCOPE_MISMATCH`, `CHAIN_NOT_FOUND`, `CHAIN_EXISTS` ou `WRITE_FAILED`) e mensagem fixa. Toda falha do banco vira `WRITE_FAILED` com o SQLSTATE (`sqlState()`) e sem a causa, porque o texto do PostgreSQL pode trazer a linha recusada com o payload. O log da recusa leva no máximo a operação, o motivo, o tipo do evento (só quando está no formato) e o escopo opaco; nunca o payload, o ator nem o texto do banco.

## Catálogo de eventos

`AuditCatalog` lista os tipos de evento da trilha, os campos de cada tipo com a forma de cada um e duas marcações: tipo automático (o único em que o ator `platform` grava) e tipo de webhook (o escritor do outbox grava todo evento de tipo marcado). O código de negócio usa as constantes de `AuditEventTypes`, nunca o texto literal. O tipo no outbox é o mesmo da trilha. O catálogo não se troca: a configuração automática monta a trilha sempre com ele, sem ponto de injeção, e o `ArchitectureTest` recusa outra implementação da interface interna do catálogo no código de produção. Os testes da mecânica da cadeia, que gravam payloads livres, usam um catálogo que só existe nos fontes de teste.

Os nomes seguem `<área>.<ação>`, em inglês e no particípio, confirmados pelo produto. Os de referência (credencial, conta, organização, `envelope.created`, `envelope.canceled`, `signer.reminded`, `signer.link_reissued`, `signer.contact_updated`) e os que a arquitetura já usava (`signer.key_destroyed`, `otp.sent`, `signer.viewed`, `envelope.completed`, `envelope.expired`) ficam com esse nome, porque aparecem no webhook e no contrato.

### Formas

Nenhuma forma aceita texto livre. Um campo pessoal só entra como HMAC; o resto que fica em claro tem forma fechada.

| Forma | Valor aceito |
|---|---|
| `HMAC` | HMAC-SHA256 do valor normalizado, com a subchave da trilha do signatário: 64 hexadecimais minúsculos. Calculado pelo `AuditHmac`, sobre o serviço de HMAC da `privacy` |
| `SHA256` | SHA-256 do arquivo, 64 hexadecimais minúsculos |
| `REFERENCE` | Referência opaca: uuid em texto minúsculo, com hífens |
| `INSTANT` | Instante UTC com milissegundos, `2026-12-12T10:00:00.000Z` (`AuditCatalog.instant`) |
| `VERSION` | Versão de texto, `v3` ou `v2.1` |
| `ENUM` | Um valor da lista fixa do campo |
| `ENUM_LIST` | Lista não vazia de valores distintos da lista fixa do campo, cada item conferido; sem lista aninhada, sem nulo, sem item repetido e sem texto fora da lista |
| `COUNT` | Inteiro de 0 a 2^53 - 1 |
| `FLAG` | Booleano |

O `append` recusa tipo fora do catálogo (`UNKNOWN_TYPE`), campo que o tipo não tem (`UNKNOWN_FIELD`; é o caso do campo pessoal em claro com nome próprio, como `email` ou `ip`), campo obrigatório ausente (`MISSING_FIELD`) e valor fora da forma do campo (`INVALID_FIELD`; é o caso do e-mail, do CPF ou do texto da recusa no lugar do HMAC, e do HMAC de 63 caracteres). Todas as recusas vêm antes do SQL.

### Normalização antes do HMAC

O serviço de HMAC não normaliza. Cada campo `HMAC` do catálogo declara a normalização (`PersonalField`), e o `AuditHmac.of(keyRef, campo, valor)` normaliza e calcula. Valor fora da forma do campo sai com `IllegalArgumentException` de mensagem fixa, sem o valor.

| Campo pessoal | Normalização |
|---|---|
| `IP` | IPv4 em quatro números decimais ou IPv6 literal, sem resolução de nome e sem zona; forma textual do JDK, em minúsculas (o IPv6 sem compressão de zeros) |
| `USER_AGENT` | Como chegou, sem os espaços das pontas |
| `NAME` | NFC, espaços das pontas fora, espaços seguidos reduzidos a um, minúsculas |
| `EMAIL` | NFC, espaços das pontas fora, minúsculas, com uma `@` só |
| `PHONE` | E.164: `+` e de 8 a 15 dígitos; espaço, hífen, ponto e parênteses saem; sem o `+` com o código do país, recusa |
| `CONTACT` | Destino de OTP ou contato: `EMAIL` quando tem `@`, `PHONE` nos outros casos |
| `CPF` | Os 11 dígitos, sem ponto, hífen nem espaço |
| `BIRTH_DATE` | ISO-8601, `aaaa-mm-dd` |
| `GEOLOCATION` | `latitude,longitude` em graus decimais, 6 casas, arredondamento meio para cima |
| `FREE_TEXT` | Texto livre, como o motivo da recusa: NFC, espaços das pontas fora |

### Tipos

Campos com `*` são obrigatórios. Auto: tipo automático. Webhook: tipo de webhook.

| Item da trilha | Tipo | Campos | Auto | Webhook |
|---|---|---|---|---|
| Criação e envio | `envelope.created` | (nenhum) | | sim |
| Criação e envio | `signer.added` | `signer_id`* (ref), `name_hmac` (`NAME`), `email_hmac` (`EMAIL`), `phone_hmac` (`PHONE`) | | |
| Criação e envio | `envelope.sent` | (nenhum) | | |
| Visualização | `signer.viewed` | `signer_id`* (ref), `ip_hmac` (`IP`), `ua_hmac` (`USER_AGENT`) | | sim |
| OTP | `otp.sent` | `signer_id`*, `channel`* (`email`, `sms`), `destination_hmac` (`CONTACT`), `ip_hmac` | | sim |
| OTP | `otp.attempted` | `signer_id`*, `verified`* (booleano), `ip_hmac` | | |
| OTP | `otp.blocked` | `signer_id`*, `ip_hmac` | | |
| Aceite | `signer.consented` | `signer_id`*, `consent_version`* (versão), `ip_hmac`, `ua_hmac` | | |
| Evidência de dado | `evidence.data_collected` | `signer_id`*, `cpf_hmac` (`CPF`), `birth_date_hmac` (`BIRTH_DATE`), `geo_hmac` (`GEOLOCATION`), `ip_hmac` | | |
| Evidência de imagem | `evidence.image_collected` | `signer_id`*, `kind`* (`selfie`, `document`), `file_sha256`* (SHA-256), `object_ref`* (ref do objeto expurgável) | | |
| Assinatura | `signer.signed` | `signer_id`*, `ip_hmac`, `ua_hmac`, `geo_hmac` | | sim |
| Recusa | `signer.refused` | `signer_id`*, `reason_ref` (ref do registro apagável), `reason_hmac` (`FREE_TEXT`) | | sim |
| Cancelamento | `envelope.canceled` | `signer_id` (ref do signatário de referência), `reason_ref`, `reason_hmac` | | sim |
| Reenvio | `signer.contact_updated` | `signer_id`*, `channel`*, `old_contact_hmac` (`CONTACT`), `new_contact_hmac` (`CONTACT`) | | |
| Reenvio | `signer.link_reissued` | `signer_id`* | | |
| Lembrete | `signer.reminded` | `signer_id`*, `channel` | | |
| Download pelo link | `document.downloaded` | `signer_id`, `document_id` (ref), `ip_hmac`, `ua_hmac` | | |
| Selo | `document.sealed` | `document_id`* | sim | |
| Expiração | `envelope.expired` | (nenhum) | sim | sim |
| Finalizador | `envelope.completed` | (nenhum) | sim | sim |
| Expurgo | `signer.key_destroyed` | `signer_id`*, `key_ref`*, `reason`* (`retention`, `data_subject`, `controller`), `destroyed_at`* (instante) | sim | |
| Expurgo | `retention.purged` | (nenhum) | sim | |
| Pedido do titular | `subject_request.received` | `request_ref`* (ref do registro apagável) | | |
| Pedido do titular | `subject_request.decided` | `request_ref`*, `decision`* (`accepted`, `refused`) | | |
| Checkpoint | `audit.checkpoint_created` | `checkpoint_id`* (contagem) | sim | |
| Credencial | `credential.created`, `credential.rotated`, `credential.revoked` | `credential_id`*, `scopes`* (lista dos escopos de API: `envelopes:read`, `envelopes:write`, `files:write`, `webhooks:manage`, `credentials:manage`, `accounts:manage`, `usage:read`), `expires_at` (instante) | | |
| Credencial | `credential.not_found_summary` | `credential_id`*, `not_found_count`*, `period_start`*, `period_end`* (a hora, instantes) | sim | |
| Credencial | `credential.usage_summary` | `credential_id`*, `request_count`*, `not_found_count`*, `last_used_at`* (instante), `period_start`*, `period_end`* (o dia) | sim | |
| Conta | `account.created` | `credential_id`* (a credencial inicial) | | |
| Conta | `account.updated` | `changed_fields`* (lista dos campos do PATCH da conta: `name`, `document_retention_years`, `image_retention_days`, `requires_unique_external_reference`, `requires_geolocation`, `otp_moment`, `rate_limit_per_minute`) | | |
| Conta | `account.deactivated` | (nenhum) | | |
| Organização | `organization.created`, `organization.deactivated`, `organization.reactivated` | (nenhum) | | |
| Usuário do painel | `panel_user.signed_in` | (nenhum) | | |
| Sessão de suporte | `support_session.opened` | `reason_ref`* (ref do motivo, registro apagável) | | |
| Sessão de suporte | `support_session.closed` | (nenhum) | | |

O `signer.contact_updated` sai um por canal mudado; o HMAC antigo falta quando o canal não tinha contato. A ação de credencial, de usuário do painel ou de sessão de suporte em nome de outra conta não tem campo próprio: o ator e o `on_behalf_of` ficam nas colunas do evento (seção Ator).

Marcação de webhook: só tipos `envelope.*`, `signer.*` e `document.*` e o tipo exato `otp.sent` podem ser marcados; a construção do catálogo recusa a marca em qualquer outro tipo, inclusive `otp.attempted`, `otp.blocked` e qualquer outro `otp.*`. Nenhum tipo de conta, credencial ou organização é marcado. Os marcados são os eventos mínimos de webhook mais o `envelope.created`: `envelope.created`, `signer.viewed`, `signer.signed`, `signer.refused`, `envelope.completed`, `envelope.canceled`, `envelope.expired` e `otp.sent`. Acrescentar a marca a um tipo depois não quebra o integrador; tirar quebra.

### Verificação do catálogo

- `AuditPayloadTest`, sem banco: a lista de tipos, a de tipos automáticos e a de tipos de webhook fixas no teste; o `append` real sobre um escritor que só conta chamadas, com cada canário de dado pessoal (CPF, data de nascimento, e-mail, telefone, IP, user agent, nome, geolocalização, destino de OTP e texto de recusa, gerados por código) em cada campo de cada tipo, e com cada nome de campo pessoal em claro; as formas vizinhas de cada forma; caractere nulo, surrogate isolado e inteiro fora da faixa em qualquer nível; o mapa fundo demais numa thread de 512 KiB; e a normalização de cada campo pessoal.
- `AuditCatalogIT`: pela aplicação real e o papel `app_api`, todo tipo gravado com o HMAC real do canário normalizado e todo canário recusado; depois, a varredura de `audit_event` (colunas e payload como texto), de `audit_chain`, do log e das métricas não acha nenhum canário, em claro, normalizado, em minúsculas, codificado em URL nem em Base64.

## Ator

O ator vem do `ActorContext`, no estilo do contexto de tenant, e nunca de parâmetro: nenhum método público de `audit` recebe tipo ou id de ator, nem `on_behalf_of`, e o `AuditApiShapeTest` confere isso nas assinaturas.

```java
ActorContext.run(AuditActor.credential(credentialId, credentialAccountId), () -> service.create(...));
```

O ator fica num `ScopedValue` do JDK: vale só durante o trabalho declarado, na thread que o declarou, e some ao fim, com sucesso ou com exceção. A execução seguinte da mesma thread, uma tarefa de executor, uma thread nova e uma thread virtual começam sem ator. Dentro de um trabalho, declarar o mesmo ator é aceito e declarar outro é recusado com `ACTOR_CHANGED`. `append` sem ator falha com `NO_ACTOR`, antes de qualquer SQL.

| `actor_type` | `actor_id` | Conta própria |
|---|---|---|
| `credential` | id da credencial | a conta da credencial; nenhuma na de organização |
| `panel_user` | id do usuário | nenhuma |
| `support_session` | id da sessão | nenhuma |
| `operator` | id do operador | nenhuma |
| `signer` | id do signatário | a conta do envelope |
| `platform` | nome do componente, como `expiration-job` | nenhuma |

Quem declara o ator é o ponto que autentica ou dispara o trabalho: o filtro de autenticação, a ferramenta de operação, a sessão do signatário e o tratador de job. O `JobRunner` não declara ator; o tratador declara `platform` só nos tipos automáticos. O ator `platform` só é aceito nos tipos automáticos, pela marcação do catálogo (`envelope.expired`, `document.sealed`, `envelope.completed`, `audit.checkpoint_created`, `retention.purged`, `signer.key_destroyed`, `credential.not_found_summary` e `credential.usage_summary`); em qualquer outro tipo, a recusa é `PLATFORM_NOT_AUTOMATIC`.

`on_behalf_of` é calculado pelo `append`, nunca informado: é a conta do evento quando o ator age numa conta que não é a dele (credencial de organização com conta-alvo, operador, sessão de suporte, usuário do painel) e nulo quando age na própria conta, quando o evento é da organização ou quando o ator é a plataforma. O banco confere que `on_behalf_of` é nulo ou igual ao `account_id` do evento. Como o evento fica na conta em nome da qual a ação foi feita, a leitura no escopo dessa conta o vê, e a conta irmã e a outra organização não.

## Evento de destruição de chave

A destruição de chave da `privacy` (`docs/dev/keystore.md`) chama o `KeyDestructionHook` dentro da transação do passo 2, só quando a lápide do principal foi inserida nela e o signatário é conhecido. O `KeyDestroyedEventHook` da `audit` liga o evento `signer.key_destroyed` nesse gancho, na trilha do envelope do signatário. Com o signatário conhecido, a destruição abre a transação do passo 2 pelo `TenantContext`, no contexto da conta do envelope (o `DestructionScope` traz a organização e a conta); a lápide e o evento ficam na mesma transação. A destruição recusa transação do chamador, e o expurgo a chama fora de transação.

Assim a lápide do principal e o evento nunca existem um sem o outro: uma queda depois do `COMMIT` do passo 2 deixa os dois, e uma exceção dentro da transação, inclusive a recusa do `append`, desfaz os dois e para a destruição antes do keystore. Repetir a destruição não grava outro evento, porque a lápide já existe e o gancho não é chamado.

O evento leva `signer_id`, `key_ref`, motivo (`retention`, `data_subject` ou `controller`) e `destroyed_at` (o instante da lápide, em milissegundos), sem dado pessoal. O ator vem do `ActorContext` de quem chamou a destruição, como em todo `append`: `platform` no expurgo agendado, quem aceitou o pedido do titular ou decidiu o expurgo do controlador (com `on_behalf_of` quando age numa conta que não é a dele) e o `operator` que roda a união do runbook, que refaz a lápide e o evento pelo mesmo gancho. O `DestructionActor` que a destruição repassa ao gancho não entra no evento. Sem ator declarado, o `append` recusa com `NO_ACTOR` e a destruição para antes do keystore: a lápide da WORM, gravada no passo 1, fica; a do principal e o evento são desfeitos, e a chave continua no keystore. A repetição com ator, ou a união do runbook, completa as outras fontes.

Signatário desconhecido (por exemplo, criado depois do ponto de restauração do principal): só a lápide é gravada, e o relatório da união lista o `key_ref`. O `DestructionScopeResolver` que lê o signatário vem com o módulo de envelopes; até lá, os testes usam um duplo.

A dependência vai da `audit` para a `privacy`, sem ciclo: a `privacy` não depende da `audit` (`ArchitectureTest`). O `KeyDestroyedEventIT` cobre a queda depois do passo 2, a queda dentro da transação, a repetição, o ator de cada caso, a queda logo depois da WORM seguida da união (o verificador passa) e o signatário desconhecido, com o relógio em segundo inteiro, em `.500` e em microssegundos.

## Item 3 do verificador de destruição

O verificador de destruição da `privacy` ganha o item 3 por uma `DestructionVerifier.Check` da `audit`, o `DestroyedKeyEventCheck`: toda lápide do principal tem exatamente um evento `signer.key_destroyed` com o mesmo `key_ref`, e todo evento desse tipo tem a lápide. Os achados entram em `key_destruction_incomplete`. Repetir a destruição não corrige este item (com a lápide já gravada o gancho não é chamado, e o evento sem lápide ganharia um segundo evento): a cobrança se declara não corrigível, o relatório lista esses `key_ref` em `toInvestigate`, e o log leva uma linha própria com `correctable=false`. Lápide sem evento é o estado esperado enquanto o resolvedor do signatário não existe; evento sem lápide e evento duplo vão para investigação. O relatório traz só `key_ref` e a linha de log só o alerta e a contagem.

Os eventos de todos os tenants vêm da função de bootstrap `list_destroyed_key_events(p_after uuid, p_limit integer)` (`V16__list_destroyed_key_events.sql`), pelo papel `app_worker`, sem `BYPASSRLS` no papel de runtime: só `key_ref` e a quantidade de eventos, agrupados por `key_ref`, em ordem de `key_ref`, depois de `p_after` (nulo = do início), com `p_limit` de 1 a 10.000 (fora disso, `AT005`). O item percorre essa lista, em páginas por `p_after`, e as lápides do principal na mesma ordem, e acha numa passada lápide sem evento, evento sem lápide e mais de um evento por `key_ref`.

A ordem é a do `uuid` do PostgreSQL: os 16 bytes sem sinal, da esquerda para a direita. O `UUID.compareTo` do Java compara com sinal e daria outra ordem; o item usa a comparação sem sinal.

Índice: `audit_event_destroyed_key_ref_idx`, parcial, pela expressão `(payload ->> 'key_ref')::uuid`, só no tipo `signer.key_destroyed`, com `SET STATISTICS 0` na coluna do índice. A função tem dois ramos, com e sem `p_after`, para o plano genérico do plpgsql usar o índice nos dois. Um evento desse tipo com `key_ref` fora da forma de uuid, gravado por SQL direto, falha no `INSERT` com `22P02`.

O `DestructionVerifierEventIT` cobre as três reprovações, cada uma com um controle que passa e com o verificador sem o item 3 deixando a reprovação verde, os dois ambientes e duas organizações, e a paginação com páginas de 1, 2, 3 e 7, que percorre a lista inteira na ordem do banco sem repetir nem pular, com `key_ref` dos dois lados do bit de sinal.

## Regra 4 do ArchitectureTest

Quem chama `audit.append` (e o outbox de webhooks) roda em transação. O método ou a classe precisa de `@Transactional` que abra ou entre numa transação: `NEVER`, `NOT_SUPPORTED` e `SUPPORTS` contam como sem transação. A autochamada não passa pelo proxy do Spring, e a regra a segue em qualquer profundidade: um método sem transação que chama, pela própria instância, outro método da classe que chega, por um terceiro, ao método `@Transactional` que chama o `append` também é violação. O ArchUnit só vê a chamada direta e a anotação pode ser tirada; por isso o `MANDATORY` do escritor fica, e os dois controles valem juntos.

## Limites

- Dono do banco: quem tem a credencial do `app_migrator` ou do administrador desliga os gatilhos (`ALTER TABLE ... DISABLE TRIGGER`, `session_replication_role`). Os papéis de runtime não conseguem (`42501`). Esse atacante é o da âncora externa, e a detecção do dado alterado é do verificador e da WORM. O `worker` confere uma vez por dia se os gatilhos e as funções deles ainda são os das migrações, sem ver o que entrou enquanto estiveram desligados (`docs/dev/gatilhos-do-banco.md`).
- Hash errado bem encadeado: com SQL direto, o papel de runtime grava um evento com `seq` e `prev_hash` certos e o hash errado, porque o banco não calcula a JCS. O banco aceita; quem reprova é o verificador, que recalcula o hash.
- O hash não prova que o evento veio de uma ação legítima, e o evento depois do último checkpoint fica sem âncora até o seguinte.
- Cabeça de envelope de outro tenant: quem já sabe o UUIDv7 de um envelope de outra conta e tenta criar a cabeça com esse `scope_id` recebe `23505` quando o envelope já tem cadeia e `23503` quando não tem. A diferença diz se aquele id tem cadeia; o `append` não expõe o SQLSTATE fora do escritor, e nenhuma rota devolve id de envelope de terceiro.
- Campo `HMAC` aceita quaisquer 64 hexadecimais minúsculos, inclusive uma constante (64 zeros) ou um SHA-256 sem chave, que seria reversível por dicionário. A forma não prova a origem: só o uso do `AuditHmac`, com a subchave do signatário, garante o HMAC.
- Campo `COUNT` aceita qualquer inteiro da faixa, inclusive um CPF ou um telefone escrito como número: a forma não distingue a contagem de outro inteiro. Quem grava a contagem é o código, a partir do que contou.

## Verificação

- `AuditImmutabilityIT`: colunas e índices únicos por lista fixa, tipos de escopo, chave do checkpoint e da folha por ambiente, matriz de grants de `audit_event` e dos checkpoints, `UPDATE`, `DELETE`, `TRUNCATE` e `ON CONFLICT DO UPDATE` recusados para os papéis de runtime, o dono e o administrador, e o desligamento do gatilho recusado para o runtime.
- `AuditChainHeadIT`: cada ataque à cabeça e ao encadeamento pelo `app_api` com SQL direto, o evento deixado para trás recusado no `COMMIT`, as tabelas temporárias com o nome da trilha, a matriz de `UPDATE` por coluna, o limite do hash errado e o log da recusa sem payload.
- `AuditAppendConcurrencyIT`: 50 escritores concorrentes, rollback, escopos independentes, o relógio lido depois da trava, o instante em milissegundos e os números lidos de volta do `jsonb`.
- `AuditTenantBindingIT`: o tenant e o ambiente no hash e o escopo movido de conta pelo administrador.
- `AuditActorIT`: o contexto de ator, a plataforma só nos tipos automáticos, o `on_behalf_of`, a RLS das duas tabelas e o `append` fora de transação.
- `AuditOrganizationScopeIT`: a cadeia da organização por ambiente, a visibilidade só no escopo `org` e os ataques de `account_id`, `scope_id` e ambiente trocados.
- `AuditPayloadTest` e `AuditCatalogIT`: o catálogo (seção Catálogo de eventos).
- `KeyDestroyedEventIT` e `DestructionVerifierEventIT`: o evento de destruição de chave e o item 3 do verificador.
- `EventHashTest`, `AuditApiShapeTest` e `AuditDocsTest`, sem banco.

## Prova de ponta a ponta

A suíte de prova ataca a trilha, a âncora e as chaves juntas, pelos caminhos reais, e cada caso confere o motivo exato da reprovação. O atacante é o administrador do banco: ignora a RLS, desliga os gatilhos e usa a mesma TSA, e não altera nem apaga objeto da WORM. O `ProofCoverageTest` liga cada controle e cada cenário ao teste que o exercita, e reprova se o teste for renomeado, apagado ou desligado.

| Cenário | O que se confere | Onde |
|---|---|---|
| Primeiro registro inválido | O verificador aponta o `seq` e o motivo de cada ataque a um evento | `ChainVerifierIT` |
| Trilha reescrita com carimbo novo | 3 dias e 4 minutos depois, e com o checkpoint do meio refeito: passa no modo só com o banco e reprova contra a WORM | `AuditProofIT` |
| Últimos checkpoints apagados, ou a cauda ancorada de novo | A verificação completa acusa cada chave sem linha, e o job para | `AuditProofIT`, `AnchorWormRestoreIT` |
| Segunda versão de uma chave da WORM | Reprova com a linha igual à primeira e com a linha igual à segunda | `WormVerificationIT`, `AuditProofIT` |
| Checkpoint fora de ordem ou do outro ambiente | Reprova na verificação, e o job recusa o objeto | `WormVerificationIT`, `CheckpointVerifierIT`, `AuditProofIT` |
| Campo pessoal em claro | Nenhum canário na trilha, nos checkpoints, no carimbo, na WORM, no log e nas métricas | `AuditProofIT`, `AuditCatalogIT` |
| Força bruta sem a chave | Telefone, e-mail, CPF, nascimento, IPv4 e geolocalização: a busca acha os seis antes da destruição e nenhum depois | `AuditProofIT`, `BruteForceIT` |
| Restauração depois do expurgo | O runbook `docs/runbooks/restauracao-pos-expurgo.md` executado sobre bancos restaurados com PITR | `RunbookRestoreIT` |
| Evento de destruição ausente ou forjado | O evento apagado abre uma lacuna de `seq` na cadeia; o forjado passa na cadeia. Nos dois, o item 3 do verificador de destruição reprova | `DestructionVerifierEventIT`, `ChainVerifierIT` |
| Cruzamento entre contas e ambientes | HMAC, chave embrulhada e escopo de uma conta não servem em outra | `TrailHmacTest`, `CryptoKeystoreIT`, `ChainVerifierIT` |

Os espaços da força bruta são gerados pelo teste e têm o valor verdadeiro dentro. O espaço real de CPF ou de IPv6 é maior, e o tamanho não é a defesa: sem a chave do signatário, o HMAC de um palpite não é computável.

O id da conta e o da organização aparecem na WORM só como o escopo da folha das cadeias `account` e `organization`, em que o escopo é a própria conta ou a própria organização. A folha de envelope não diz de quem o envelope é.

## Limites da prova

A suíte não prova estes casos. Eles passam, ou só o provedor real os prova.

- Evento inventado: o que é gravado depois do último checkpoint é ancorado pelo seguinte como qualquer outro. A âncora prova que a trilha não mudou depois do carimbo, e não que o evento aconteceu (`AuditProofLimitsIT.anInventedEventAfterTheLastCheckpointIsAnchoredByTheNext`).
- Operador declarado: a ferramenta de operação confere que o operador existe e está ativo, e não o autentica. Quem tem a credencial do `app_ops` pode se declarar outro operador ativo ou gravar, por SQL direto, um evento encadeado com qualquer ator; nenhum teste roda o verificador sobre um evento gravado assim. Na união das lápides, o evento leva o ator que quem a chama declarou no `ActorContext`, sem consultar a tabela `operator`. O controle é a guarda da credencial (`docs/dev/operador.md`).
- Âncora parada: quem para o `worker` ou troca o artefato dele deixa eventos sem âncora. A volta deixa uma lacuna e o alerta `anchor_gap`, e nada impede a parada (`AuditProofLimitsIT.aStoppedWorkerLeavesAGapAndAnAlertAndIsNotPrevented`).
- WORM local: é um diretório. A aplicação confere o modo compliance na subida e na leitura, com um duplo (`WormComplianceIT`); que o objeto não se apaga, só o provedor real prova.
- Provedor da WORM: a detecção depende de o provedor não deixar apagar nem encurtar a retenção, e de a conta continuar existindo. Quem administra a conta ou o provedor fica fora do alcance da verificação, e não há testemunha independente dele. O guia da âncora diz o que isso abre (`docs/dev/anchor.md`, seção "Riscos aceitos").
- Âncora parada por configuração: fora do modo local, o `worker` não sobe com intervalo, trava ou `cron` dos controles periódicos fora dos limites, e o `cron` é conferido nos 366 dias seguintes à subida (`docs/dev/anchor.md`, seção "Limites dos agendamentos de segurança"; `SecurityScheduleLimitsIT`). Continua sem limite a fila (`okei.jobs.poll-interval` e `okei.jobs.lease`). O controle que deixa de rodar por outro motivo só aparece pela idade da última conclusão (gauges `*.last.success`), e o alerta `security_control_stale` ainda não está configurado no monitoramento.
- Chave destruída nas cópias de recuperação: ela continua no `pg_wal` até o ciclo de WAL (`KeystoreWalCycleIT.withoutTheCycleARecycledSegmentKeepsTheKeyAndTheCycleRemovesIt`) e no WAL arquivado, nos backups-base e nos snapshots por até 8 dias, de onde uma restauração a traz de volta (`DestructionRestoreIT.combinedRestoreBringsTheKeyBackAndOnlyTheWormTombstoneRemovesItAgain`). A união das lápides não protege de quem lê essas cópias. A janela está em `docs/dev/keystore.md`.
- Conferência diária: a instância compara só os checkpoints acima da marca dela, que é o último id conferido sem divergência. A linha apagada com a chave ainda na WORM não aparece nela, nem depois de reiniciar o `worker`. A troca de um checkpoint abaixo da marca só aparece na primeira conferência de uma instância nova. A verificação completa pega as duas (a troca, em `AuditProofIT.middleCheckpointReplacedAndTheNextRestampedDifferFromTheWorm`). A marca está em `docs/dev/anchor.md`, seção "Conferência diária".
