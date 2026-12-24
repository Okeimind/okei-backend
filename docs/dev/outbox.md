# Outbox de webhooks

O outbox guarda os eventos que viram webhook. Cada evento entra na mesma transação do negócio e da trilha: se o negócio confirma, o evento existe; se o negócio desfaz, o evento não existe. A entrega aos endpoints, o fan-out e o `dispatched_at` ficam fora deste guia, com o despachante do módulo `webhooks`.

## Tabela

A `V19__outbox_event.sql` cria `outbox_event`, tabela de tenant com a política padrão de `docs/dev/tenant-isolation.md` e RLS forçada.

| Coluna | Conteúdo |
|---|---|
| `event_id` | chave primária, UUIDv7 do gerador do kernel; um `CHECK` exige a versão 7 e a variante da RFC 9562 |
| `organization_id`, `account_id`, `environment` | trio de tenant, todos obrigatórios; vêm do contexto de tenant da transação |
| `envelope_id` | envelope do evento, obrigatório |
| `sequence` | o `seq` do evento na trilha do envelope, de 1 a 2^53 - 1 |
| `type` | tipo do evento, igual ao da trilha, no formato `<área>.<ação>` em minúsculas |
| `payload` | `jsonb` com só ids, status, canal, destino mascarado e as referências do integrador; objeto de até 4096 bytes, medidos sobre o texto do `jsonb` como o PostgreSQL o escreve (com espaço depois de `:` e de `,`), não sobre a forma canônica que o escritor monta |
| `created_at` | instante do `Clock` da aplicação, sem `DEFAULT` do banco |
| `dispatched_at` | nasce nulo; nenhum papel de runtime grava nem altera a coluna nesta versão |

Chaves e restrições:

- `(envelope_id, sequence)` é única: o mesmo evento de trilha nunca gera duas linhas.
- `(account_id, organization_id, environment)` referencia `account (id, organization_id, environment)`.
- `(envelope_id, account_id, organization_id, environment)` referencia `envelope (id, account_id, organization_id, environment)`. O trio da linha é o do envelope: envelope de outra conta, de outra organização ou do outro ambiente é recusado com `23503`, mesmo quando a política aceita o tenant da linha. O mecanismo do trio é a chave composta.
- `envelope_id NOT NULL`: evento de conta, de credencial ou de organização não tem linha aqui.
- `outbox_event_payload_ids_check`: o `event_id`, o `type`, o `envelope_id` e o `account_id` do `payload` são iguais às colunas da mesma linha, em texto. Chave ausente, valor de outro tipo ou valor diferente é recusado com `23514`. O receptor deduplica pelo `event_id` do corpo, e o corpo sai do `payload`.
- Gatilho `outbox_event_has_trail`: toda linha tem o evento de trilha do mesmo envelope, com `seq` igual ao `sequence`, o mesmo tipo e o mesmo trio de tenant. Sem ele, a linha é recusada com o SQLSTATE `OB001`. Isso recusa o evento que a trilha não tem, o tipo trocado e a `sequence` à frente da trilha, que ocuparia a posição do próximo evento do envelope e faria o `INSERT` legítimo seguinte cair em `23505`. A função é `SECURITY INVOKER`, com `search_path` fixo e nomes qualificados, e lê a trilha pela RLS de quem insere: evento invisível conta como ausente. O gatilho é `AFTER INSERT FOR EACH ROW`. Os `CHECK`, a unicidade e as chaves estrangeiras recusam antes dele, cada um com o próprio SQLSTATE. O gatilho só lê a trilha e não pega trava própria: a escrita em outro envelope continua sem espera, como o `OutboxConcurrencyIT` confere.
- O `payload` fica com `SET STATISTICS 0`, porque leva destino mascarado (regra de estatísticas de `docs/dev/tenant-isolation.md`).

Grants: `app_api`, `app_worker` e `app_seal` têm `SELECT` na tabela e `INSERT` nas colunas, menos `dispatched_at`. Nenhum papel de runtime tem `UPDATE`, `DELETE` nem `TRUNCATE`, e o `app_validator` não tem acesso. A mudança de `dispatched_at` vem com o despachante, por função própria.

## Escritor

O único escritor é o `OutboxWriter` do módulo `webhooks`, com um método:

```java
AppendedEvent appended = trail.append(AuditScope.envelope(envelopeId), ENVELOPE_CREATED, Map.of());
outbox.outbox(
    appended,
    OutboxPayload.empty().envelopeReference(envelopeReference).status("in_progress"));
```

- Recebe o retorno do `append` da trilha na mesma transação. O `sequence` é o `seq` desse retorno e o `type` é o tipo dele; o escritor não conta, não lê `max()` e não usa o relógio para numerar.
- O tenant vem do contexto de tenant aberto pelo chamador, e o envelope vem do escopo do evento. Nenhum parâmetro traz tenant, envelope, sequência nem id.
- O `event_id` vem do `UuidV7Generator` do kernel e o `created_at` do `Clock` injetado, truncado em microssegundos. O `occurred_at` da trilha vem do mesmo `Clock`, truncado em milissegundos.
- O contexto precisa ser o de uma conta (`TenantScope.account`) do mesmo ambiente do evento. A credencial de organização age pelo escopo `account` da conta-alvo, e o evento fica na conta-alvo. Escopo `org` ou ambiente diferente: `SCOPE_MISMATCH`.

### Regra de transação

O escritor roda na transação de negócio de quem chama. Sem transação ativa, recusa com `OutboxOutsideTransactionException` antes de qualquer SQL; a gravação interna é `@Transactional(propagation = MANDATORY)`, como a do `append`. A ordem dentro da transação é fixa: trilha, depois outbox. O outbox usa o `seq` que a trilha acabou de gravar com a cabeça da cadeia travada (`FOR UPDATE`), e não tem trava própria: no mesmo envelope, a segunda transação espera a trava da cabeça da trilha; em envelope diferente, não espera.

### Quais eventos entram

Entra todo evento cujo tipo o catálogo da trilha (`AuditCatalog`) marca como de webhook, sem consulta a endpoint nem a inscrição. O despachante decide depois para qual endpoint entregar. Os tipos de webhook são oito:

| Tipo | Campos de tipo no payload |
|---|---|
| `envelope.created` | `status` (`in_progress`), `external_reference` |
| `signer.viewed` | `signer_id`, `status` (`viewed`), `signer_external_reference`, `external_reference` |
| `otp.sent` | `signer_id`, `channel` (`email` ou `sms`), `masked_destination`, `signer_external_reference`, `external_reference` |
| `signer.signed` | `signer_id`, `status` (`signed`), `signer_external_reference`, `external_reference` |
| `signer.refused` | `signer_id`, `status` (`refused`), `signer_external_reference`, `external_reference` |
| `envelope.canceled` | `status` (`canceled`), `external_reference` |
| `envelope.expired` | `status` (`expired`), `external_reference` |
| `envelope.completed` | `status` (`completed`), `external_reference` |

Todo payload leva também `event_id`, `type`, `envelope_id` e `account_id`, que o escritor acrescenta. Cada campo de tipo é obrigatório e nenhum outro entra. As duas referências são obrigatórias como campo e podem ter valor nulo.

Recusas, todas com `OutboxRejectedException` antes de gravar e sem causa anexada. Toda recusa sai de dentro da gravação `MANDATORY`, inclusive as conferidas antes do SQL, e marca a transação de quem chama para desfazer: quem captura a exceção e segue recebe `UnexpectedRollbackException` no `COMMIT`, e o evento de trilha gravado antes não fica sem a linha de outbox.

| Motivo | Quando |
|---|---|
| `NOT_WEBHOOK_TYPE` | tipo sem a marca de webhook, como `signer.added`, `envelope.sent`, `otp.attempted` e todo tipo de conta, credencial ou organização |
| `NOT_ENVELOPE_SCOPE` | evento de escopo `account` ou `organization` |
| `SCOPE_MISMATCH` | contexto de organização, ou ambiente do contexto diferente do evento |
| `UNKNOWN_FIELD` | campo fora da lista do tipo |
| `MISSING_FIELD` | falta um campo do tipo |
| `INVALID_FIELD` | `signer_id` fora do formato de uuid em minúsculas, status diferente do status do tipo, canal fora da lista, destino sem a forma de valor mascarado ou referência que não é texto bem formado (surrogate isolado) |
| `WRITE_FAILED` | o banco recusou: chave, política ou permissão; a exceção guarda só o SQLSTATE |

### O que o escritor confere e o que o banco confere

Só o escritor confere a lista dos oito tipos de webhook e a lista de campos de cada tipo. O banco confere o evento de trilha correspondente, os ids do `payload` iguais às colunas e o trio de tenant do envelope. Um `INSERT` por SQL direto, com um papel de runtime, passa com um tipo que a trilha tem e que não é de webhook, e com campo fora da lista no `payload`. Nesta versão nada lê a tabela para entregar.

## O que o payload carrega

O payload tem só ids, status, canal, destino mascarado e as referências do integrador. O montador, `OutboxPayload`, recebe só `UUID` e texto: o id do signatário, o status, o canal, o destino já mascarado, o mesmo valor que a API mostra, e as referências. Ele não recebe entidade do envelope nem do signatário, não mascara nada e não muda a referência.

As referências do integrador são o `external_reference` do envelope, em todo tipo, e o do signatário, como `signer_external_reference`, nos tipos que levam `signer_id`. O valor é o que está gravado no envelope e no signatário na mesma transação do evento, ou nulo quando não há referência. Quem chama o escritor lê o valor pela interface do módulo `envelopes` e o passa como texto; o módulo `webhooks` não lê `envelope` nem `signer`. A referência é o único texto do integrador no payload e sai dele sem mudança, com aspas, barra invertida e qualquer caractere. O tamanho máximo dela vem do contrato do envelope, e o payload inteiro continua sob o teto de 4096 bytes da tabela.

O payload fica congelado no momento do evento: a linha é gravada uma vez e nenhum papel de runtime a altera. A entrega, que ainda não existe nesta versão, monta o corpo só com o payload e as colunas da linha, sem ler o envelope. O payload que o escritor grava nunca leva nome de signatário, contato em claro, HMAC da trilha, código de OTP, `signing_url`, token, hash de token nem chave de API.

A forma aceita para `masked_destination` é a de um valor mascarado: de 3 a 320 caracteres ASCII visíveis ou espaço, sem espaço nas pontas e com pelo menos três asteriscos seguidos. A conferência recusa o contato em claro, que não tem asteriscos, e não confere a máscara em si: um texto com três asteriscos e dado pessoal ao redor passa. Quem chama copia o valor mascarado que a API já mostra.

## `sequence` e `event_id`

- `sequence` é o `seq` da trilha do envelope. Cresce por envelope e tem lacunas: o `seq` de um evento que não é de webhook, como `signer.added`, não aparece no outbox. O consumidor ordena por `sequence`, que é crescente e não contígua.
- `event_id` identifica o evento para deduplicação: a entrega é pelo menos uma vez, e o consumidor descarta o `event_id` que já processou. O `event_id` é um identificador público e não autentica nada.

## Retenção

A limpeza ainda não existe nesta versão, e até ela chegar nenhuma linha sai da tabela. A regra decidida para ela é esta: a linha fica 30 dias contados do despacho, a janela de reentrega; a linha nunca despachada não é apagada, qualquer que seja a idade; e a linha não despachada criada há mais de 30 dias gera alerta.

## Conferência entre trilha e outbox

Para cada envelope, todo evento de trilha de tipo de webhook tem exatamente uma linha de outbox com o mesmo `seq` e o mesmo tipo, toda linha de outbox tem o evento de trilha correspondente, e o escritor não grava nenhum outro tipo. A consulta que confere, rodada pelo administrador:

```sql
SELECT e.scope_id, e.seq
  FROM public.audit_event e
 WHERE e.scope_type = 'envelope'
   AND e.event_type IN ('envelope.created', 'signer.viewed', 'otp.sent', 'signer.signed',
                        'signer.refused', 'envelope.canceled', 'envelope.expired',
                        'envelope.completed')
   AND NOT EXISTS (SELECT 1 FROM public.outbox_event o
                    WHERE o.envelope_id = e.scope_id AND o.sequence = e.seq
                      AND o.type = e.event_type AND o.environment = e.environment);
```

Depois que a limpeza apagar uma linha despachada há mais de 30 dias, o evento de trilha dela aparece nessa consulta; a conferência vale dentro da janela de retenção.

## Testes

| Teste | O que prova |
|---|---|
| `OutboxWriteIT` | Cada evento de webhook tem no outbox o mesmo `seq` e o mesmo tipo do evento de trilha da mesma transação, por junção entre `audit_event` e `outbox_event`, com lacunas onde a trilha gravou evento sem a marca; `created_at` e `occurred_at` do mesmo relógio em segundo inteiro, `.500` e microssegundos; o escritor sem transação recusa antes de gravar. |
| `OutboxEligibilityIT` | O catálogo marca exatamente os oito tipos da lista fixa; cada um gera exatamente uma linha; evento de envelope sem a marca, de conta, de credencial e de organização é recusado antes de gravar; o `app_api` não insere linha sem `envelope_id`. |
| `OutboxAtomicityIT` | O `ROLLBACK` não deixa nada e o `COMMIT` deixa negócio, trilha e outbox; a recusa do escritor capturada por quem chama desfaz a transação inteira, um caso por motivo de recusa antes do SQL; a conexão encerrada pelo servidor antes da trilha, entre a trilha e o outbox e depois do outbox, e o `COMMIT` que não chega ao servidor, não deixam nada; o `COMMIT` com a confirmação perdida deixa os três. Em nenhum caso há trilha sem outbox nem outbox sem trilha, e o log não traz o payload. |
| `OutboxConcurrencyIT` | 32 threads em 8 envelopes quentes e 256 frios, com um terço das transações desfeitas, até o volume fixo de transações confirmadas por rodada, em três rodadas; as contagens esperadas saem do plano sorteado antes da corrida e a conferência acima roda no fim de cada rodada. A escrita em outro envelope não espera, a do mesmo envelope espera só a trava da cabeça da trilha, e nenhuma trava consultiva fica retida. |
| `OutboxAttackIT` | Matriz de grants fixa; `INSERT` direto de outro tenant, com envelope de outra conta ou do outro ambiente, com `event_id` repetido, com `(envelope_id, sequence)` repetido, com `event_id` fora da versão 7 e sem o evento de trilha (`sequence` que a trilha não tem, tipo diferente do evento do mesmo `seq` e `sequence` à frente da trilha), pelos três papéis de runtime; o escritor com um retorno de `append` que a trilha não tem; `UPDATE`, `DELETE` e `TRUNCATE` recusados; isolamento entre conta irmã, outra organização e o outro ambiente; canários fora do payload e da tabela. |
| `OutboxPayloadTest` | Lista fixa de campos por tipo, com as referências do integrador; referência igual à passada, com aspas, barra invertida, acento e caractere de 4 bytes, e nula quando não há valor; recusa tipada de tipo, campo e valor fora da lista; canários de dado pessoal em cada campo recusados. |
| `OutboxStressVolumeTest` | A decisão do volume do estresse: o comum, o da propriedade e a recusa no CI da `main`. |
| `OutboxDocsTest` | Os termos deste guia, de `docs/dev/tenant-isolation.md` e do README. |

O volume do estresse é de 5.000 transações confirmadas por rodada. A propriedade `okei.outbox.stress.committed` troca esse número, para mais ou para menos. Quem muda o outbox, a trilha ou as travas roda com o volume cheio antes de entregar:

```bash
./mvnw -B -pl okei-platform -am verify -DskipTests -DskipITs=false -Dit.test=OutboxConcurrencyIT -Dokei.outbox.stress.committed=200000
```

No CI, quem roda a classe é o job `outbox-stress`, em paralelo ao `build`: com 200.000 no push para a `main` e com o volume comum, 5.000, no pull request. No push para a `main`, o teste falha se receber menos de 200.000. Ele reconhece esse caso por `GITHUB_EVENT_NAME` e `GITHUB_REF`, que o GitHub Actions define em todo job.

O job `build` do CI não roda essa classe, e o relatório do JaCoCo que ele publica não traz a cobertura dela. O `verify` local roda a classe, com o volume comum.

As regras do `ArchitectureTest` sobre o outbox estão no README.
