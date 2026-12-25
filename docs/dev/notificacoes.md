# Notificações

O módulo `notifications` manda mensagens por e-mail e SMS. Nesta versão existe um tipo de mensagem, o código de uso único, e nenhum provedor real: as mensagens vão só a uma caixa de teste.

## A porta

`NotificationPort` envia por um canal só, `email` ou `sms`. Ela recebe um `NotificationRequest` (canal, tipo, destino e parâmetros do modelo) e termina de um destes modos:

| Resultado | Quer dizer | O que o job faz |
|---|---|---|
| `Accepted` | O provedor aceitou a mensagem e deu um identificador a ela. Não quer dizer que ela foi entregue | Grava a notificação em `sent` e termina |
| `NotificationRejectedException` | O provedor recusou o destino em definitivo, ou o conteúdo está fora do permitido | Grava a notificação em `failed` e termina |
| `NotificationUnavailableException` | Provedor fora do ar, lento ou com recusa provisória | Não grava nada e volta à fila com o backoff |

`deadline()` é a soma dos prazos do cliente do adaptador, e entra na conta do lease (`docs/dev/jobs.md`). Nos sinks ela não é um teto: cada prazo vale para uma leitura ou gravação, e um servidor que responde aos pedaços passa da soma. Se o lease vencer nesse meio, outro worker repete o envio.

O destino (`Destination`) e o código (`OneTimeCode`) são tipos próprios. O `toString()` do destino mostra só a forma mascarada, e o do código não mostra nada. As exceções da porta não têm mensagem nem causa, porque a exceção do SMTP costuma repetir o endereço. Só `reveal()` devolve o valor em claro, e quem o chama responde por ele.

## O que cada mensagem leva

O texto sai de `MessageContent`, e todo adaptador monta a mensagem por ele.

| Canal | O sink recebe | O sink não recebe |
|---|---|---|
| `sms` | O código, o nome da plataforma e o telefone mascarado | Link ou URL, telefone em claro, nome do signatário, do documento ou do envelope, identificador interno |
| `email` | O código, o nome da plataforma e o endereço do destinatário, que o SMTP exige | Link ou URL, nome do documento ou do envelope, outro dado do signatário |

As mensagens são texto puro. Não há HTML, imagem remota, pixel de abertura, rastreador de clique nem redirecionamento de link.

A porta recusa a mensagem com parâmetro fora da lista do modelo e o texto com `http`, `www.`, nome de domínio ou endereço IP, nos dois canais. É uma segunda barreira: o modelo já não leva link.

O endereço de e-mail com letra fora do ASCII, no nome ou no domínio, é recusado em definitivo em todo adaptador, antes de sair. O cliente SMTP guarda só o último byte de cada letra, e a mensagem iria para a caixa de outra pessoa. Os sinks recusam do mesmo modo o endereço que o cliente SMTP não consegue ler, como o que tem dois pontos seguidos.

## O envio

`OtpSendHandler` trata os jobs `notifications.send_otp`, no modo de três fases de `docs/dev/jobs.md`:

1. Confere o limite de tentativas e pede a mensagem à `NotificationContentSource`, na transação da primeira fase. O código nasce aqui.
2. Chama a porta do canal, sem transação e sem conexão do banco.
3. Grava a notificação e chama `recorded` da fonte, na mesma transação.

O código e o destino em claro existem só na memória, da primeira à terceira fase. O `payload` do job leva só ids. A repetição do job monta outra mensagem, com outro código. Provedor indisponível não leva a mensagem para o outro canal.

Quem pede o envio implementa `NotificationContentSource`, com o limite de tentativas. A montagem da fonte vem antes da `NotificationSendAutoConfiguration`.

### Mais de uma mensagem para o mesmo envio

No pior caso sai uma mensagem por tentativa do job, cada uma com um código, e só o último código vale. O limite é o menor entre `okei.jobs.max-attempts`, de 8 se nada o mudar, e o `maxAttempts()` da fonte. A tentativa que falha depois de a mensagem sair é repetida. Isso acontece quando:

- a resposta se perde depois que o texto foi enviado: o servidor aceitou, mas o cliente não soube, e o envio conta como indisponível. Se o aceite chegou e a conexão caiu depois, a mensagem conta como aceita;
- o worker cai, ou o lease vence, antes de a terceira fase gravar;
- a terceira fase falha.

Só o identificador repetido, descrito abaixo, encerra o job sem outro envio.

### A tabela `notification`

A `V24__notification.sql` cria a tabela. Cada linha é um envio com resultado do provedor, gravada na transação que conclui o job.

| Estado | Quando |
|---|---|
| `sent` | O provedor aceitou a mensagem. A linha tem `provider_message_id` |
| `failed` | O provedor recusou em definitivo |
| `delivered` | O provedor confirmou a entrega. Nada grava este estado nesta versão |

Não existe estado pendente: enquanto o envio não tem resultado, quem o representa é o job. A linha guarda o canal, o tipo, o destino mascarado, o nome do adaptador e o instante do estado. O destino em claro, o código, o texto e a mensagem de erro do provedor não têm coluna.

O par de `provider` e `provider_message_id` não se repete. Se o provedor devolver um identificador já gravado, a mensagem já saiu: o job termina em `failed`, sem outro envio e sem linha, e o log traz só a classe da falha.

`purged_at` marca a linha expurgada, com o destino mascarado e o identificador do provedor nulos. Nenhum papel faz esse expurgo nesta versão.

Os grants, a RLS e o gatilho estão em `docs/dev/tenant-isolation.md`.

### Worker sem o tratador

O tratador só existe no papel `worker`, e só com a porta e a fonte de conteúdo. Sem uma delas, a aplicação sobe, os jobs ficam na fila, e o `worker` diz isso:

- um `WARN` na subida, com o tipo de job e o que falta (`notification port` ou `content source`);
- o gauge `okei.notifications.handler.registered`, sem rótulo, em 0. Com o tratador, ele fica em 1.

Os papéis `api`, `validator` e `seal` não têm o tratador, o aviso nem o gauge.

## Log e métrica

O log do envio traz o id da notificação, o canal, o tipo, o estado, o adaptador e a classe da falha. Nenhum log, métrica ou exceção traz o destino, nem mascarado, o código, o texto da mensagem ou o identificador da mensagem no provedor.

A linha com `status sent` ou `status failed` sai antes do `COMMIT` da terceira fase. Se o `COMMIT` falhar, ela fica no log sem que a notificação exista, e o job é repetido. O que vale é a tabela: o id que está no log e não está nela é de uma tentativa desfeita.

O logger do cliente SMTP (`org.eclipse.angus.mail`) fica em `WARN` no `application.yml`. Não baixe esse nível: em `TRACE`, ele grava a conversa com o servidor, com o endereço e o código. O do driver do PostgreSQL (`org.postgresql`) também fica em `WARN`: em `TRACE`, ele grava o valor de cada parâmetro, com o destino mascarado e o identificador do provedor.

O contador `okei.notifications.sent` tem dois rótulos: `channel` (`email`, `sms`) e `result` (`accepted`, `rejected`, `unavailable`).

## Os sinks

| Sink | Onde existe | Para onde vai |
|---|---|---|
| `LocalEmailSink` e `LocalSmsSink` | Modo local, no papel `worker` | Mailpit do `compose.yaml`, em `spring.mail.host` e `spring.mail.port` |
| `IntegrationSink` | `okei.environment=integration`, com a propriedade ligada, no papel `worker` | Caixa de teste do próprio ambiente |

O SMS chega à caixa como um e-mail para `sms@okeimind.test`, com `X-Okei-Channel: sms` e o telefone mascarado em `X-Okei-Masked-Destination`.

### Ambiente de integração

O valor `integration` de `okei.environment` é reservado a esse ambiente. Ele não liga o modo local. `INTEGRATION` e `integration` com espaço não contam como outro ambiente: a lista de nomes é fechada (`docs/dev/ambiente-local.md`).

| Propriedade | Uso |
|---|---|
| `okei.notifications.integration-sink.enabled` | `true` liga o sink. Sem ela, o ambiente não tem porta de notificações |
| `okei.notifications.integration-sink.host` | Servidor SMTP da caixa de teste |
| `okei.notifications.integration-sink.port` | Porta do servidor |

### Recusas de subida

Valem em todos os papéis. A mensagem nomeia a propriedade ou o bean e não repete o valor.

| `okei.environment` | Sink local | `integration-sink.enabled=true` | Adaptador de provedor real |
|---|---|---|---|
| `local`, `test` | Sobe | Aceita, mas quem sobe é o sink local | Recusado |
| `integration` | Recusado | Sobe | Recusado |
| `staging`, `production` | Recusado | Recusado | Aceito |
| Outro nome, ou ausente | A subida é recusada | A subida é recusada | A subida é recusada |

O adaptador de provedor real leva `@ProviderAdapter`, a anotação que a guarda procura antes de criar os beans. O método `@Bean` que devolve `NotificationPort` esconde a anotação; por isso, em `local`, `test` e `integration`, a guarda confere também a classe de cada porta na criação do bean e recusa toda porta que não é um dos sinks, com ou sem a anotação.
