# Tratadores de job e o modo de três fases

A fila, o lease, o backoff e as propriedades `okei.jobs.*` estão em "Fila de jobs", no `README.md`. Este guia diz como escrever o tratador de um tipo de job e, quando ele chama um serviço externo, como usar o modo de três fases.

## Qual modo usar

O modo vem da interface que o bean implementa. As duas são de `ops` e estendem `TypedJobHandler`.

| Interface | Quando usar | Como roda |
|---|---|---|
| `JobHandler` | O trabalho fica no banco | `handle` roda dentro da transação do job, e o job é concluído na mesma transação |
| `PhasedJobHandler<V, R>` | O tratador chama serviço externo: TSA, assinador do selo, provedor de mensagem, storage, WORM, KMS ou keystore | `prepare`, `call` e `apply`, cada um na sua fase |

Um bean com as duas interfaces e dois beans para o mesmo tipo impedem a subida.

O `PhasedJobHandler` só é aceito no perfil `worker`. Em qualquer outro perfil com a fila ligada, a aplicação que registra um não sobe.

## As três fases

| Fase | Método | Transação | Pode | Não pode |
|---|---|---|---|---|
| 1 | `prepare(job)` | Transação curta no escopo `account` do job, com o prazo de `prepareDeadline()` e `COMMIT` no fim | Gravar o que reconhece a repetição, limitar as tentativas, gerar o valor da chamada | Chamar serviço externo |
| 2 | `call(job, value)` | Nenhuma, e nenhuma conexão do pool emprestada | Chamar o serviço e devolver o resultado | Usar o banco, abrir transação, devolver `null`. A exceção está em "`NOT_SUPPORTED` em tratador" |
| 3 | `apply(job, value, result)` | Transação nova no mesmo escopo, com o prazo de `applyDeadline()` | Gravar o resultado | Chamar serviço externo |

O `JobRunner` encadeia as fases:

1. A fase 1 confere o lease antes de chamar `prepare` e de novo depois. Se outro worker pegou o job nesse meio tempo, a transação é desfeita e a chamada não acontece.
2. A fase 2 começa depois do `COMMIT` da fase 1, se o lease ainda vale pelo relógio monotônico do processo, contado de antes da reivindicação. Se já passou, a chamada não acontece e o job fica para quem o reivindicar. A conexão já voltou ao pool, e uma chamada lenta não segura nenhuma.
3. A fase 3 começa por `complete_job`, com o token de lease. Se o token não confere, `apply` não é chamado e nada é gravado: a tentativa atrasada não sobrescreve a que concluiu nem a que está rodando. Se confere, `apply` grava na mesma transação da conclusão, e a falha dele desfaz as duas coisas.

Uma falha na fase 1 não chega à fase 2. O modo recusa rodar dentro de uma transação já aberta, porque a fase 1 ficaria sem `COMMIT` próprio.

`job.attempt()` traz o número da tentativa, a partir de 1, nas três fases. O `prepare` que limita as repetições lança `PermanentJobFailureException` acima do limite, e o job vai a `failed` sem chamada. O limite de cada tipo é do tratador; `okei.jobs.max-attempts` continua valendo por cima.

## O lease e a soma dos prazos

`callDeadline()` devolve a soma dos prazos do cliente que `call` usa, lida das propriedades dele. Ela só é um teto se o cliente tiver prazo total: com prazo por leitura, uma resposta lenta passa da soma e do lease. `prepareDeadline()`, de 5 segundos se o tratador não disser outro, e `applyDeadline()` são os prazos das transações das fases 1 e 3: o banco cancela o comando que passa do prazo e o job é repetido. Os dois contam em segundos, e a fração sobe.

`okei.jobs.lease` precisa ser maior que a soma dos três, e a aplicação não sobe se não for. O prazo de `call` quem faz valer é o cliente: o `JobRunner` não interrompe a chamada. A espera por uma conexão do pool também gasta lease e não entra na conta; por isso o lease leva folga.

Os jobs de três fases são reivindicados um por vez, cada um depois do fim do anterior, até `okei.jobs.batch-size` por volta. Assim o lease de um job não corre durante a chamada do job anterior. O laço tem uma thread só na instância, para todos os tipos: enquanto uma chamada demora, os jobs dos outros tipos também esperam.

## A ordem dos tipos

Cada passada do laço percorre os tipos numa ordem fixa, escrita em `JobTypeOrder`: primeiro `notifications.send_otp`, o envio do código de uso único, porque o signatário espera por ele, e depois os outros tipos, em ordem alfabética. A ordem em que os tratadores foram registrados não conta.

A ordem vale entre passadas. O envio que chega com um job longo já em execução espera esse job e o resto do lote dele, porque a instância roda um job por vez. Não há concorrência por tipo.

## A parada do worker

No pedido de parada, o laço não reivindica mais nada, nos dois modos. O que ele já reivindicou tem o prazo da fase do ciclo de vida, `spring.lifecycle.timeout-per-shutdown-phase`, que no `worker` é de 60 s (`application-worker.yml`). Nos últimos 5 s, a reserva de `okei.jobs.release-reserve`, nenhum job do lote começa mais, e a parada devolve à fila os que sobraram. O job em curso tem o prazo inteiro da fase, nos dois modos.

| Modo | O que termina | O que não começa |
|---|---|---|
| Uma transação | O job em curso e os outros do lote, até a reserva começar | Os jobs do lote que sobram. A parada os devolve à fila sem gastar a tentativa, e outra instância os pega logo |
| Três fases | O job em curso | Nenhum outro foi reivindicado: os seguintes continuam `pending`, sem lease, e outra instância os pega logo |

O job que ainda roda no fim da fase é interrompido. A transação dele é desfeita, e ele volta à fila com o backoff ou, se a falha não puder ser gravada, quando o lease vencer. Num job de três fases, a interrupção pode vir depois de a mensagem sair; vale o que está em "O que acontece depois de uma queda".

### A devolução do job que não começou

A devolução vale para o modo de uma transação, que reivindica o lote inteiro de uma vez. O de três fases reivindica um job por vez, e não sobra job reivindicado sem começar.

A devolução acontece na reserva, no fim do prazo da fase, com o pool de conexões aberto: ele fecha depois das fases, e a parada só avisa o Spring de que acabou quando termina de devolver. Nela, a parada chama a função de transição `release_job` com o token do lease de cada job que não começou, no escopo da conta dele, numa transação por job. Sem job a devolver, o banco não é chamado. A espera pela conexão é de no máximo 1 segundo e a transação, de até 2 segundos, sem mudar os prazos do pool nem os do job em curso. O job volta a `pending`, sem lease, com a contagem de tentativas de antes da reivindicação e na mesma vez da fila.

O job já começado nunca é devolvido. Cada job do lote sai de reivindicado uma vez só, para começado ou para devolvido, numa troca atômica na memória do processo: o laço só chama o tratador do job que ele mesmo passou a começado, e a parada só devolve o que ela mesma passou a devolvido. Por trás disso há o token: a devolução o apaga, e um job devolvido por engano com o tratador em curso não conclui, porque a `complete_job` recusa o token antigo e a transação é desfeita.

A devolução que falha, com o banco fora do ar ou a linha travada, não impede as outras. A que não cabe na reserva, com o banco lento ou o pool sem conexão, não é tentada e conta como falha. Nos dois casos o job fica como numa queda bruta, em que o processo morre sem parada: o lease vence, a tentativa fica gasta e o job volta à fila ou, na última tentativa, vai a `failed` com `lease expired`. O contador abaixo, com o resultado `failed`, mostra as devoluções que não deram certo. Há uma exceção: se o `COMMIT` da devolução entrou e a resposta não chegou, o contador também marca `failed`, mas o job já está em `pending`, sem a tentativa gasta. Isso é seguro, porque o tratador dele não foi chamado.

Cada devolução gera uma linha de log com o id, o tipo e o resultado, e soma no contador `okei.jobs.releases`, com as etiquetas `type` e `result`. O resultado é `released`, `refused`, quando o lease já é de outra reivindicação, ou `failed`, com a classe do erro só no log.

A devolução serve à parada do processo. Quando o job não pode rodar agora por falta de vaga, use a `reschedule_job`, com atraso: devolvido, o mesmo job seria reivindicado de novo na hora, sem pausa e sem gastar tentativa.

## O valor que só existe em memória

`prepare` devolve um `EphemeralValue<V>`, que o `JobRunner` guarda numa variável local, entrega a `call` e a `apply` e descarta quando a execução termina, com sucesso ou com falha. Serve ao segredo gerado para a chamada, como um código de uso único: `prepare` gera o código, grava só o HMAC dele e devolve o código no `EphemeralValue`; `call` o envia.

O valor não vai para:

- o `payload` do job nem coluna de tabela;
- log, métrica nem mensagem de exceção;
- campo do tratador, estático ou não. O bean é um só para todas as execuções, e o valor de uma apareceria na outra.

O `toString()` do `EphemeralValue` não mostra o valor, ele não é serializável, e `get()` falha depois do descarte. A mensagem da exceção que sai de uma fase, inclusive a de um `Error`, não vai para o log, para o `last_error` nem para a exceção que atravessa a transação. Isso não cobre o que o tratador escreve por conta própria: quem chama `get()` responde pelo destino do texto, inclusive pelo log do cliente que faz a chamada.

O descarte solta a referência. O texto continua na memória do processo até o coletor de lixo passar.

## O que acontece depois de uma queda

O job de um worker que morreu fica com o lease. Quando o lease vence, outra execução o reivindica e começa de novo na fase 1.

| Onde a execução parou | O que ficou | O que a repetição faz |
|---|---|---|
| Antes do `COMMIT` da fase 1 | Nada | Roda as três fases |
| Entre a fase 1 e a fase 2 | O registro da fase 1. O valor antigo se perdeu com o processo | Gera um valor novo e grava o registro dele por cima |
| Depois da entrega e antes da fase 3 | O registro da fase 1, e o serviço já recebeu a chamada | Gera um valor novo, grava por cima e chama de novo |

No último caso o serviço recebe duas chamadas. Com um código de uso único, o destinatário recebe dois valores e só o último vale, porque o HMAC guardado é o do último. O modo não evita a segunda entrega: este é um limite declarado, e o tratador o contém com o limite de tentativas.

Se a falha se repete, cada tentativa pode entregar mais um valor. No pior caso são tantas entregas quantas tentativas, até o menor entre `okei.jobs.max-attempts`, de 8 se nada o mudar, e o limite do tratador. Só o último valor vale.

A segunda entrega também acontece sem queda. Uma forma é a resposta do serviço se perder depois de ele aceitar a chamada: para o `JobRunner` isso é falha técnica, e o job é repetido. Outra é o lease vencer com a tentativa ainda na chamada e outro worker pegar o job. O último valor é o da última tentativa que gravou o HMAC, e a ordem de chegada pode ser outra: o código que vale pode chegar antes do que não vale.

`prepare` só sobrescreve o registro enquanto ele estiver pendente (`UPDATE ... WHERE status = 'pending'`). Se nenhuma linha mudou, alguém já o fechou, e o tratador encerra com `PermanentJobFailureException`.

## Resultado e falha da chamada

`call` devolve um resultado de domínio, e a fase 3 o grava. A recusa definitiva do serviço, como um destino que não existe, também é resultado: `apply` grava a recusa e o job termina em `done`.

| O que `call` faz | O que acontece com o job |
|---|---|
| Devolve o resultado, aceito ou recusado | `apply` grava e o job termina em `done` |
| Lança exceção | Falha técnica: volta à fila com o backoff, sem fase 3 |
| Devolve `null` | O mesmo que lançar exceção |
| Lança `PermanentJobFailureException` | `failed` na hora, com a classe da causa em `last_error`, sem fase 3 |

A exceção de `prepare` e a de `apply` seguem as mesmas regras, e `prepare` que devolve `null` também é falha técnica.

O `COMMIT` que fica sem resposta tem resultado desconhecido, em qualquer fase e também no job de uma transação só. O laço registra `has an unknown commit result` e não mexe mais no job: ele está concluído ou volta à fila quando o lease vence. O tratador idempotente cobre os dois casos (`docs/dev/prazos-do-banco.md`).

Um `Error`, em qualquer fase, sai do laço sem a mensagem original, com a classe e a pilha dele. O job não é reagendado: fica com o lease e volta à fila quando ele vence, como numa queda.

## `NOT_SUPPORTED` em tratador

`@Transactional(propagation = NOT_SUPPORTED)` suspende a transação do job, mas a conexão dela continua emprestada durante toda a chamada. O `ArchitectureTest` recusa isso em tratador de job, nos dois modos, e o `JobHandlerRuleTest` prova a regra com iscas.

A recusa alcança a anotação no tratador, na base e nas interfaces dele, em outra classe que ele chama, em qualquer número de saltos, na implementação de uma interface injetada e na subclasse de uma classe injetada. A anotação composta também conta, com o valor fixo, dado por `@AliasFor` no uso ou no padrão do atributo.

A propagação escolhida por código também é recusada: `setPropagationBehavior`, `setPropagationBehaviorName`, o construtor de `DefaultTransactionDefinition` que recebe o número e a implementação própria de `getPropagationBehavior`. O compilador copia o valor da constante, e a regra não distingue `NOT_SUPPORTED` de outra propagação; por isso recusa todas.

A regra olha a classe inteira: se o tratador depende de uma classe em que qualquer método suspende a transação, ele é recusado mesmo sem chamar esse método.

Estas formas a regra não vê, e quem revisa o tratador precisa procurar:

- a implementação de uma interface do JDK ou de biblioteca injetada, como `Runnable`;
- a chamada feita em outra thread, com o tratador esperando por ela dentro da transação do job;
- a conexão solta à mão, com `TransactionSynchronizationManager.unbindResource`;
- a suspensão dentro de uma biblioteca e a chamada por reflexão.

Em execução, o `JobRunner` também não recusa a transação que o tratador abre dentro de `call`: a conexão dela fica emprestada até ela terminar. A destruição de chave é o caso que precisa disso. A `KeyDestruction` (`docs/dev/keystore.md`), chamada na fase 2, grava a lápide do banco principal numa transação própria, entre a gravação na WORM e a do keystore. A transação é curta e não envolve nenhuma das duas, e uma recusa pararia a destruição com a lápide só na WORM.

Fora desse caso, `call` não abre transação. A proibição vale também para o tratador do OTP e para o do selo: a `KeyDestruction`, na destruição de chave, é a única exceção. Quem revisa confere que nenhuma transação aberta em `call` envolve a chamada externa.

## Sincronização de transação em tratador

O tratador de três fases e tudo o que ele alcança não registram `TransactionSynchronization`. O Spring registra no log a exceção de `beforeCompletion` e de `afterCompletion` com a mensagem e a causa, fora do `JobRunner`, e ela pode trazer o valor da primeira fase. O tratador também não põe esse valor em exceção.

O `ArchitectureTest` recusa a chamada a `registerSynchronization`, a classe que implementa `TransactionSynchronization` e a criação de uma, no tratador ou em outra classe que ele alcança, com a mesma busca da seção anterior. O `JobHandlerSynchronizationRuleTest` prova a regra com iscas.

O `ArchitectureTest` também recusa `@TransactionalEventListener` em qualquer classe de produção, direto ou por anotação composta, e a mesma coisa escrita por código: a classe que implementa `TransactionalApplicationListener`, a que usa ou estende o adaptador dele e a chamada a `forPayload`. O Spring chama esse método numa fase da transação de quem publicou o evento, e a exceção dele vai para o log com a mensagem e a causa.

A lista fixa do teste tem uma exceção, o `TenantContext`: ele marca a transação com o escopo aberto, e a sincronização dele só solta e devolve essa marca, sem dado do tratador. Entrada nova na lista leva o motivo, que diz por que o callback não lança exceção com dado do tratador, e passa por revisão. A entrada que deixou de registrar é recusada.

Um `afterCommit` que venha a ser necessário passa pelo `JobRunner`, que registra só a classe da exceção: a mensagem e as causas não vão para o log, para o `last_error` nem para a exceção que chega ao agendador.

| Onde o `afterCommit` lança | O que acontece com o job |
|---|---|
| Fase 1 | Falha técnica: volta à fila com o backoff, sem chamada. O que `prepare` gravou fica |
| Fase 3 | O job já terminou em `done` no mesmo `COMMIT` e continua assim |

O `Error` sai do laço só com a classe e a pilha, como o de uma fase. Na fase 1, o job fica com o lease. O log tem duas linhas: `ended with`, com a classe, sai antes de qualquer acesso ao banco, e a segunda diz como o job ficou. Com o banco sem responder, a segunda demora ou não sai.

O job da fase 3 tem no log a linha `ERROR` `is done, and something failed after its commit`, com o id, o tipo e a classe da exceção. Essa linha não pede para repetir o job: o que `apply` gravou vale, e só o que vinha depois do `COMMIT` se perdeu.

Estas formas a regra não vê, e quem revisa o tratador precisa procurar:

- o registro por reflexão ou dentro de uma biblioteca;
- o método com `@EventListener` que registra a sincronização: o tratador publica o evento e não depende de quem ouve;
- o tratador de uma transação só, chamado pela interface `JobHandler`: ele pode registrar, e a busca não entra nele;
- a implementação de uma interface do JDK ou de biblioteca injetada, como `Runnable`.

## Exemplo

```java
@Component
@Profile("worker")
class CodeDeliveryHandler implements PhasedJobHandler<String, Delivery> {

  @Override
  public EphemeralValue<String> prepare(Job job) {
    if (job.attempt() > ATTEMPT_LIMIT) {
      throw new PermanentJobFailureException(new AttemptLimitException());
    }
    String code = codes.generate();
    challenges.replacePendingHmac(job.payload().uuid("challengeId"), hmac.of(code));
    return EphemeralValue.of(code);
  }

  @Override
  public Delivery call(Job job, EphemeralValue<String> code) {
    return provider.send(job.id(), code.get());
  }

  @Override
  public void apply(Job job, EphemeralValue<String> code, Delivery delivery) {
    challenges.record(job.payload().uuid("challengeId"), delivery);
  }

  // type(), callDeadline() e applyDeadline() ficam de fora do exemplo.
}
```

## Testes

| Teste | O que confere |
|---|---|
| `JobPhasesContractTest` | A ordem das fases, o que cada falha interrompe, o descarte do valor, a conta do lease na subida, a reivindicação de um job por vez e a recusa fora do perfil `worker` |
| `JobPhasesIT` | Com o PostgreSQL do Testcontainers e um pool de uma conexão: outra thread usa a conexão durante a chamada, `pg_stat_activity` não mostra transação do worker, a tentativa atrasada não grava em nenhuma das duas transações, o resultado, as falhas e o prazo da fase 3 |
| `JobPhasesLeaseClockTest` e `JobPhasesDefaultsTest` | O tempo da reivindicação conta no lease, e o prazo padrão de `prepareDeadline()` é o deste guia |
| `JobPhasesSynchronizationIT` | A exceção de um `afterCommit`, na fase 1 e na 3, fora do banco e do log em `TRACE`, com causas e com `Error` |
| `JobPhasesMemoryValueIT` | O valor fora de todas as linhas do banco e do log em `DEBUG`, as quedas antes e depois da entrega (thread e processo mortos), o limite de tentativas e oito execuções ao mesmo tempo sem trocar valor |

Todo tratador novo de três fases tem, para o tipo dele, o teste do pool e o do lease contra as propriedades do cliente.
