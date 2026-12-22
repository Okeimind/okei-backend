# Trilha encadeada

Este guia descreve a trilha do módulo `audit`: as tabelas, as cadeias por escopo e ambiente, o evento e o que o hash cobre, o `append`, o ator e os limites. O verificador da cadeia e dos checkpoints, no modo só com o banco, está em `docs/dev/audit-verify.md`. O job do checkpoint carimbado, a escrita na WORM e a parada persistente estão em `docs/dev/anchor.md`.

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
AppendedEvent event = trail.append(AuditScope.envelope(envelopeId), "envelope.created", data);
```

`AuditTrail` é a interface pública. Os dois métodos rodam na transação de negócio de quem chama, aberta pelo `TenantContext`, e o escritor interno tem `@Transactional(propagation = MANDATORY)`. Sem transação ativa, inclusive com `SUPPORTS` sem transação em curso, a chamada falha com `AuditOutsideTransactionException` antes de qualquer SQL.

Criação da cabeça: a cabeça de um escopo novo nasce em `startChain`, chamado por quem cria o escopo, na mesma transação e no contexto da conta, com `last_seq` 0. O `append` não cria cabeça: sem ela, recusa com `CHAIN_NOT_FOUND`. Assim um escopo de outra conta, de outra organização ou do outro ambiente nunca vira uma cadeia nova por engano. Regras do `startChain`:

- `envelope`: contexto `account`, que é a conta do envelope, com o envelope já gravado na mesma transação ou antes;
- `account`: contexto da própria conta ou o `org` da organização dela (a criação da conta é o evento 1 da cadeia da conta, na transação da criação, aberta no escopo `org`);
- `organization`: contexto `org` da própria organização.

O `append`:

1. confere o tipo do evento (dois a quatro nomes em minúsculas separados por ponto) e os dados (os tipos aceitos pela JCS, sem o caractere nulo em texto ou nome, que o `jsonb` recusa, e dentro dos limites de leitura do `Jcs.parse`: até `Jcs.MAX_NESTING_DEPTH`, 500 níveis de aninhamento, nomes até `Jcs.MAX_NAME_LENGTH` e textos até `Jcs.MAX_STRING_LENGTH` caracteres), o ator declarado e a regra do ator plataforma, antes de qualquer SQL. O verificador relê o payload pelo `Jcs.parse`, com as mesmas constantes, e o `append` não grava o que ele não leria; o que passa dos limites é recusado com `INVALID_EVENT`;
2. lê o ambiente do contexto de tenant (`TenantContext.currentScope()`) e faz `SELECT organization_id, account_id, last_seq, last_hash FROM audit_chain WHERE (environment, scope_type, scope_id) = (?, ?, ?) FOR UPDATE`;
3. lê o instante do `Clock` depois da trava, truncado em milissegundos;
4. adia para o `COMMIT` a conferência `audit_event_head_covers` (`SET CONSTRAINTS ... DEFERRED`), para o append passar mesmo se quem chama fez `SET CONSTRAINTS ALL IMMEDIATE`, e grava o evento com `seq = last_seq + 1`, `prev_hash = last_hash` e o tenant da cabeça, e atualiza a cabeça, nessa ordem, que é a que os gatilhos exigem;
5. devolve um `AppendedEvent` imutável com o ambiente, o escopo, o `seq`, o hash e o tipo gravados. O outbox usa o `seq` como `sequence`.

Escritores concorrentes no mesmo escopo esperam a trava da cabeça e saem com `seq` contíguo; escopos diferentes não se bloqueiam. Um `append` desfeito por `ROLLBACK` não deixa lacuna. O `AuditAppendConcurrencyIT` roda 50 escritores, cada um com a própria conexão do `app_api`, e mede a latência sem critério de aprovação.

Recusas: `AuditRejectedException` com um motivo (`NO_ACTOR`, `ACTOR_CHANGED`, `PLATFORM_NOT_AUTOMATIC`, `INVALID_EVENT`, `SCOPE_MISMATCH`, `CHAIN_NOT_FOUND`, `CHAIN_EXISTS` ou `WRITE_FAILED`) e mensagem fixa. Toda falha do banco vira `WRITE_FAILED` com o SQLSTATE (`sqlState()`) e sem a causa, porque o texto do PostgreSQL pode trazer a linha recusada com o payload. O log da recusa leva no máximo a operação, o motivo, o tipo do evento (só quando está no formato) e o escopo opaco; nunca o payload, o ator nem o texto do banco.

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

Quem declara o ator é o ponto que autentica ou dispara o trabalho: o filtro de autenticação, a ferramenta de operação, a sessão do signatário e o tratador de job. O `JobRunner` não declara ator; o tratador declara `platform` só nos tipos automáticos. O ator `platform` só é aceito nos tipos automáticos (`envelope.expired`, `document.sealed`, `envelope.finalized`, `audit.checkpoint_created` e `retention.purged`, lista fixa em `AutomaticEventTypes` até o catálogo completo de tipos); em qualquer outro tipo, a recusa é `PLATFORM_NOT_AUTOMATIC`.

`on_behalf_of` é calculado pelo `append`, nunca informado: é a conta do evento quando o ator age numa conta que não é a dele (credencial de organização com conta-alvo, operador, sessão de suporte, usuário do painel) e nulo quando age na própria conta, quando o evento é da organização ou quando o ator é a plataforma. O banco confere que `on_behalf_of` é nulo ou igual ao `account_id` do evento. Como o evento fica na conta em nome da qual a ação foi feita, a leitura no escopo dessa conta o vê, e a conta irmã e a outra organização não.

## Regra 4 do ArchitectureTest

Quem chama `audit.append` (e o outbox de webhooks) roda em transação. O método ou a classe precisa de `@Transactional` que abra ou entre numa transação: `NEVER`, `NOT_SUPPORTED` e `SUPPORTS` contam como sem transação. A autochamada não passa pelo proxy do Spring, e a regra a segue em qualquer profundidade: um método sem transação que chama, pela própria instância, outro método da classe que chega, por um terceiro, ao método `@Transactional` que chama o `append` também é violação. O ArchUnit só vê a chamada direta e a anotação pode ser tirada; por isso o `MANDATORY` do escritor fica, e os dois controles valem juntos.

## Limites

- Dono do banco: quem tem a credencial do `app_migrator` ou do administrador desliga os gatilhos (`ALTER TABLE ... DISABLE TRIGGER`, `session_replication_role`). Os papéis de runtime não conseguem (`42501`). Esse atacante é o da âncora externa, e a detecção é do verificador e da WORM.
- Hash errado bem encadeado: com SQL direto, o papel de runtime grava um evento com `seq` e `prev_hash` certos e o hash errado, porque o banco não calcula a JCS. O banco aceita; quem reprova é o verificador, que recalcula o hash.
- O hash não prova que o evento veio de uma ação legítima, e o evento depois do último checkpoint fica sem âncora até o seguinte.

## Verificação

- `AuditImmutabilityIT`: colunas e índices únicos por lista fixa, tipos de escopo, chave do checkpoint e da folha por ambiente, matriz de grants de `audit_event` e dos checkpoints, `UPDATE`, `DELETE`, `TRUNCATE` e `ON CONFLICT DO UPDATE` recusados para os papéis de runtime, o dono e o administrador, e o desligamento do gatilho recusado para o runtime.
- `AuditChainHeadIT`: cada ataque à cabeça e ao encadeamento pelo `app_api` com SQL direto, o evento deixado para trás recusado no `COMMIT`, as tabelas temporárias com o nome da trilha, a matriz de `UPDATE` por coluna, o limite do hash errado e o log da recusa sem payload.
- `AuditAppendConcurrencyIT`: 50 escritores concorrentes, rollback, escopos independentes, o relógio lido depois da trava, o instante em milissegundos e os números lidos de volta do `jsonb`.
- `AuditTenantBindingIT`: o tenant e o ambiente no hash e o escopo movido de conta pelo administrador.
- `AuditActorIT`: o contexto de ator, a plataforma só nos tipos automáticos, o `on_behalf_of`, a RLS das duas tabelas e o `append` fora de transação.
- `AuditOrganizationScopeIT`: a cadeia da organização por ambiente, a visibilidade só no escopo `org` e os ataques de `account_id`, `scope_id` e ambiente trocados.
- `EventHashTest`, `AuditApiShapeTest` e `AuditDocsTest`, sem banco.
