# Restauração depois do expurgo

Uma restauração do banco para um ponto anterior a uma destruição de chave traz de volta o que a destruição tirou. Este runbook apaga de novo essas chaves e completa o registro da destruição antes de o serviço reabrir. Vale para três casos:

- keystore restaurado sozinho, ou junto com o banco principal: a chave destruída volta ao keystore e decifra o dado do signatário até o passo 3;
- banco principal restaurado sozinho: a chave não volta, mas a lápide e o evento `signer.key_destroyed` somem do principal;
- queda no meio de uma destruição, logo depois da gravação na WORM: a chave continua no keystore, com lápide só na WORM.

O caso da queda não tem restauração: ele começa no passo 2. O `RunbookRestoreIT` executa o runbook com os dois bancos restaurados, com só o principal restaurado e depois da queda, usa os comandos deste arquivo e grava as saídas anotadas aqui.

## Antes de começar

- O serviço fica fechado do começo ao fim: nenhum processo `api`, `worker` ou `seal` no ar. Uma instância que ficou no ar pode servir da memória, por até 60 s, uma chave que os passos seguintes apagam.
- Quem executa é o `operator`, com o id dele em mãos: ele vira o ator dos eventos refeitos.
- Os objetos de `tombstones/` da WORM não são restaurados nem alterados à mão. Eles sobrevivem à restauração dos dois bancos, e é por eles que a chave destruída sai de novo.
- Os passos 3 a 5 são operações da aplicação, sem rota HTTP e sem comando próprio. Os trechos em Java abaixo rodam num processo com o perfil `worker`, ligado aos bancos restaurados, com `okei.jobs.enabled=false`. Essa configuração só sobe em modo local: fora dele, o `worker` recusa a subida com as tarefas desligadas (`docs/dev/anchor.md`, seção "Recusa de subida do worker"), e com elas ligadas o job da âncora e a manutenção de chaves rodariam no meio da restauração.
- O evento do passo 4 depende de um `DestructionScopeResolver` que ache o signatário pelo `key_ref`. O padrão da aplicação não acha nenhum: com ele, só a lápide é gravada, e o passo 5 reprova. No `RunbookRestoreIT` o resolvedor é um duplo que lê a tabela `signer`.

## Passo 1: restaurar só o banco que precisa voltar no tempo

O banco que não precisa voltar fica como está. Restaurar os dois sem necessidade perde mais: o keystore traz de volta as chaves destruídas depois do ponto, e o principal perde os eventos e os signatários posteriores a ele.

| O que precisa voltar | O que restaurar | O que falta depois |
|---|---|---|
| Só o keystore | O keystore | A chave destruída voltou, e a lápide do `tombstone_log` sumiu |
| Só o banco principal | O banco principal | A lápide e o evento sumiram do principal. A chave não voltou |
| Os dois | Os dois, para o mesmo ponto | A chave destruída voltou, e a lápide sumiu dos dois bancos, junto com o evento |

Em banco gerenciado, a restauração para um ponto no tempo é a operação do provedor, que este runbook não descreve porque ainda não foi executada. No PostgreSQL local, com backup-base e WAL arquivado, os comandos rodam como o usuário `postgres`:

```sh
cp -a "$BASE_BACKUP" "$RESTORED"
chmod 700 "$RESTORED"
touch "$RESTORED/recovery.signal"
cat >> "$RESTORED/postgresql.auto.conf" <<CONF
restore_command = 'cp $WAL_ARCHIVE/%f %p'
recovery_target_name = '$RESTORE_POINT'
recovery_target_action = 'promote'
port = $RESTORED_PORT
CONF
pg_ctl -D "$RESTORED" -l "$RESTORED.log" -w -t 120 start
```

O servidor restaurado precisa ter saído da recuperação. A consulta se repete até responder `f`:

```sql
SELECT pg_is_in_recovery();
```

Os comandos são os mesmos para o keystore e para o banco principal, cada um com o backup-base e o WAL dele.

## Passo 2: reunir as lápides das três fontes

A união do passo 3 lê as três fontes sozinha. Esta leitura serve para saber o que esperar dela e não muda nada.

No keystore:

```sql
SELECT key_ref, destroyed_at, reason FROM tombstone_log ORDER BY key_ref;
```

No banco principal:

```sql
SELECT key_ref, destroyed_at, reason FROM public.signer_key_tombstone ORDER BY key_ref;
```

Na WORM, os objetos `tombstones/{ambiente}/{key_ref}`. Na WORM local, que é um diretório:

```sh
find "$WORM/tombstones" -type f | sort
```

Depois de uma restauração combinada, as duas tabelas saem sem as destruições posteriores ao ponto, e a WORM traz todas.

## Passo 3: aplicar a união no keystore

A `TombstoneUnion` apaga do keystore, numa transação, toda chave com lápide em qualquer fonte e grava no `tombstone_log` as que faltam. A mesma chamada faz em seguida o passo 4.

```java
TombstoneUnion.UnionReport report =
    ActorContext.call(
        AuditActor.operator(operator),
        () -> union.apply(new DestructionActor("operator", operator, null)));
```

Se a chamada falhar com `KeystoreAccessException` e SQLSTATE 55P03 na mensagem, uma chave estava numa partição presa por outra sessão, em geral a da reescrita diária. A transação foi desfeita, e nenhuma chave saiu nesta tentativa. Repita o passo: a união lê as fontes de novo e recomeça do início.

No keystore, nenhuma chave com linha no `tombstone_log` pode sobrar. A resposta é `0`:

```sql
SELECT count(*) FROM signer_key JOIN tombstone_log USING (key_ref);
```

A consulta só vê a chave que tem linha no `tombstone_log`. A chave cuja lápide está só na WORM ou só no banco principal, porque a união não rodou ou não leu essa fonte, não aparece nela. O `0` não libera a reabertura: quem decide é o verificador, no passo 5, que compara as três fontes.

## Passo 4: completar o banco principal e a WORM

Para cada `key_ref` da união, a mesma chamada repete a gravação na WORM e no principal pela operação de destruição da aplicação, que lê a lápide antes de gravar. O instante é o mais antigo entre as fontes, e o motivo é o da fonte que o tem. No principal, a lápide e o evento `signer.key_destroyed` entram na mesma transação, com o `operator` como ator. Nenhuma lápide é gravada na WORM por fora dessa operação.

O relatório diz o que falta:

| Campo | O que fazer |
|---|---|
| `complete()` falso, com `wormPending`, `mainPending` ou `unavailableSources` | Uma fonte estava fora do ar. Repetir o passo 3 quando ela voltar |
| `environmentUnknown` | Nenhuma fonte diz o ambiente da chave, e a lápide não foi à WORM. Investigar antes de seguir |
| `withoutSigner` | O signatário não existe no principal restaurado, porque foi criado depois do ponto. A lápide entra sem o evento |

O evento de cada chave destruída, no banco principal:

```sql
SELECT payload->>'key_ref' AS key_ref, payload->>'reason' AS reason, actor_type, actor_id
  FROM public.audit_event WHERE event_type = 'signer.key_destroyed' ORDER BY 1;
```

## Passo 5: verificar a destruição e reabrir

```java
DestructionVerifier.Report verified = verifier.verify();
```

O serviço só reabre com `verified.passed()` verdadeiro. O verificador cobra quatro itens:

| Item | Alerta | Se reprovar |
|---|---|---|
| Nenhuma chave com lápide no keystore | `destroyed_key_present` | Repetir o passo 3 |
| As três fontes com as mesmas lápides | `key_destruction_incomplete` | Repetir o passo 3 |
| Um evento `signer.key_destroyed` por lápide do principal | `key_destruction_incomplete`, em `toInvestigate` | Repetir não corrige. Investigar |
| Uma versão só por chave de `tombstones/` | `anchor_extra_version` | Repetir não corrige. Investigar |

O `key_ref` que o passo 4 listou em `withoutSigner` reprova no terceiro item, e repetir a união não muda isso. Este runbook não autoriza reabrir nesse estado: a decisão fica com quem investiga.

## O que o runbook não cobre

- Comando para o operador: a aplicação não tem um que rode a união das lápides ou o verificador sob demanda. Os passos 3 a 5 só foram executados em modo local, pelo `RunbookRestoreIT`. Num ambiente com provedor eles ainda não têm como rodar do jeito descrito aqui, porque o `worker` não sobe com as tarefas desligadas.
- Restauração com perda declarada: não há como registrar que o que veio depois do ponto se perdeu. Um signatário criado depois do ponto e já destruído deixa a lápide sem evento, o verificador continua reprovando depois da união, e o serviço fica fechado.
- Chave destruída nas cópias de recuperação: depois da destruição, a chave embrulhada continua no WAL arquivado, nos backups-base e nos snapshots por até 8 dias, com a reescrita diária em dia, e a união não a tira de lá. Quem tem uma dessas cópias e `Decrypt` no KMS reconstrói a chave. As janelas estão em `docs/dev/keystore.md`, seção "Janela da chave destruída".
- A restauração apagou também eventos e checkpoints da trilha posteriores ao ponto. A verificação completa contra a WORM reprova e o job da âncora para (`docs/dev/anchor.md`), e a união das lápides não repõe esses eventos.
- A restauração no provedor gerenciado e a WORM do provedor não foram executadas.

## Saída registrada

Execução local em 2026-12-23, com PostgreSQL 18 em contêiner, a WORM local e o keystore e o principal restaurados para um ponto anterior à destruição de uma chave. Os ids são de teste, gerados na execução. O `RunbookRestoreIT` grava a saída de cada execução em `okei-platform/target/runbook-transcript.txt`.

```text
# Passo 1, pg_ctl e pg_is_in_recovery()
waiting for server to start..... done
server started
f

# Passo 2: tombstone_log, signer_key_tombstone e WORM
(0 linhas)
(0 linhas)
$WORM/tombstones/production/a0052a99-1845-46de-baf2-191095a95b75

# Passos 3 e 4: relatório da união
deletedFromKeystore=[a0052a99-1845-46de-baf2-191095a95b75]
logCompleted=[a0052a99-1845-46de-baf2-191095a95b75]
wormCompleted=[]
mainCompleted=[a0052a99-1845-46de-baf2-191095a95b75]
withoutSigner=[]
complete()=true

# Passo 3, chaves com lápide no keystore
0

# Passo 4, evento no banco principal
a0052a99-1845-46de-baf2-191095a95b75 | data_subject | operator | 1ef2d41c-9ecb-4855-99f0-0e3862c18892

# Passo 5
passed()=true
```
