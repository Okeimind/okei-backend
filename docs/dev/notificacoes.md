# Notificações

O módulo `notifications` manda mensagens por e-mail e SMS. Nesta versão existe um tipo de mensagem, o código de uso único, e nenhum provedor real: as mensagens vão só a uma caixa de teste.

## A porta

`NotificationPort` envia por um canal só, `email` ou `sms`. Ela recebe um `NotificationRequest` (canal, tipo, destino e parâmetros do modelo) e termina de um destes modos:

| Resultado | Quer dizer | O que o job faz |
|---|---|---|
| `Accepted` | O provedor aceitou a mensagem e deu um identificador a ela. Não quer dizer que ela foi entregue | Grava a notificação em `sent` e termina |
| `NotificationRejectedException` | O provedor recusou o destino em definitivo, ou o conteúdo está fora do permitido | Grava a notificação em `failed` e termina |
| `NotificationUnavailableException` | Provedor fora do ar, lento ou com recusa provisória | Não grava nada e volta à fila com o backoff |

`deadline()` é o teto do tempo de um envio, somados os prazos do cliente do adaptador. Ele entra na conta do lease (`docs/dev/jobs.md`).

O destino (`Destination`) e o código (`OneTimeCode`) são tipos próprios. O `toString()` do destino mostra só a forma mascarada, e o do código não mostra nada. As exceções da porta não têm mensagem nem causa, porque a exceção do SMTP costuma repetir o endereço. Só `reveal()` devolve o valor em claro, e quem o chama responde por ele.

## O que cada mensagem leva

O texto sai de `MessageContent`, e todo adaptador monta a mensagem por ele.

| Canal | O sink recebe | O sink não recebe |
|---|---|---|
| `sms` | O código, o nome da plataforma e o telefone mascarado | Link ou URL, telefone em claro, nome do signatário, do documento ou do envelope, identificador interno |
| `email` | O código, o nome da plataforma e o endereço do destinatário, que o SMTP exige | Link ou URL, nome do documento ou do envelope, outro dado do signatário |

As mensagens são texto puro. Não há HTML, imagem remota, pixel de abertura, rastreador de clique nem redirecionamento de link.

A porta recusa a mensagem com parâmetro fora da lista do modelo e o texto com `http`, `www.`, nome de domínio ou endereço IP, nos dois canais. É uma segunda barreira: o modelo já não leva link.

## Log

O logger do cliente SMTP (`org.eclipse.angus.mail`) fica em `WARN` no `application.yml`. Não baixe esse nível: em `TRACE`, ele grava a conversa com o servidor, com o endereço e o código.

## Os sinks

| Sink | Onde existe | Para onde vai |
|---|---|---|
| `LocalEmailSink` e `LocalSmsSink` | Modo local, no papel `worker` | Mailpit do `compose.yaml`, em `spring.mail.host` e `spring.mail.port` |
| `IntegrationSink` | `okei.environment=integration`, com a propriedade ligada, no papel `worker` | Caixa de teste do próprio ambiente |

O SMS chega à caixa como um e-mail para `sms@okeimind.test`, com `X-Okei-Channel: sms` e o telefone mascarado em `X-Okei-Masked-Destination`.

### Ambiente de integração

O valor `integration` de `okei.environment` é reservado a esse ambiente. Ele não liga o modo local.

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
| Qualquer outro, ou ausente | Recusado | Recusado | Aceito |

O adaptador de provedor real leva `@ProviderAdapter`, a anotação que a guarda procura.
