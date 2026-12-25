package io.github.okeimind.notifications.adapters.sink;

import io.github.okeimind.notifications.Accepted;
import io.github.okeimind.notifications.Destination;
import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.notifications.NotificationProvider;
import io.github.okeimind.notifications.NotificationRejectedException;
import io.github.okeimind.notifications.NotificationRequest;
import io.github.okeimind.notifications.NotificationUnavailableException;
import io.github.okeimind.notifications.internal.MessageContent;
import io.github.okeimind.notifications.internal.MessageContent.RenderedMessage;
import io.github.okeimind.shared.UuidV7Generator;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/**
 * Entrega a mensagem de um canal a um servidor SMTP. O e-mail vai ao endereço do destinatário. O
 * SMS vai a um endereço fixo, e o telefone aparece só mascarado, num cabeçalho.
 *
 * <p>A exceção do SMTP costuma trazer o endereço do destinatário. Ela não sai daqui, nem como
 * causa: destino recusado pelo servidor, ou que o cliente não consegue ler, vira {@link
 * NotificationRejectedException}, e qualquer outra falha, {@link NotificationUnavailableException}.
 */
abstract class SmtpSink implements NotificationPort {

  /** Canal da mensagem, no e-mail entregue pelo sink. */
  static final String CHANNEL_HEADER = "X-Okei-Channel";

  /** Telefone mascarado, no e-mail que mostra um SMS. */
  static final String DESTINATION_HEADER = "X-Okei-Masked-Destination";

  static final String SENDER = "no-reply@okeimind.test";
  static final String SMS_MAILBOX = "sms@okeimind.test";

  private static final Duration STEP = Duration.ofSeconds(3);

  /**
   * Prazos somados num envio: a conexão, a gravação e as respostas à saudação, a {@code EHLO},
   * {@code MAIL}, {@code RCPT}, {@code DATA}, fim do texto e {@code RSET}.
   */
  private static final int STEPS = 9;

  private final NotificationChannel channel;
  private final NotificationProvider provider;
  private final JavaMailSenderImpl mail;
  private final UuidV7Generator ids;
  private final Clock clock;

  SmtpSink(
      NotificationChannel channel,
      NotificationProvider provider,
      SmtpServer server,
      UuidV7Generator ids,
      Clock clock) {
    this.channel = channel;
    this.provider = provider;
    this.mail = sender(server);
    this.ids = ids;
    this.clock = clock;
  }

  /** Endereço do servidor SMTP da caixa de teste. */
  record SmtpServer(String host, int port) {}

  static JavaMailSenderImpl sender(SmtpServer server) {
    var mail = new JavaMailSenderImpl();
    mail.setHost(server.host());
    mail.setPort(server.port());
    mail.setDefaultEncoding(StandardCharsets.UTF_8.name());
    String step = Long.toString(STEP.toMillis());
    Properties properties = mail.getJavaMailProperties();
    // Sem estes valores, o cliente espera para sempre.
    properties.setProperty("mail.smtp.connectiontimeout", step);
    properties.setProperty("mail.smtp.timeout", step);
    properties.setProperty("mail.smtp.writetimeout", step);
    // Quando o cliente manda QUIT, o servidor já respondeu à mensagem. Esperar mais faria do
    // silêncio dele uma falha do envio aceito, e a repetição do job mandaria outro código.
    properties.setProperty("mail.smtp.quitwait", "false");
    return mail;
  }

  @Override
  public final NotificationChannel channel() {
    return channel;
  }

  @Override
  public final NotificationProvider provider() {
    return provider;
  }

  /**
   * Soma dos prazos do cliente, e não um teto: cada um vale para uma leitura ou gravação, e o
   * servidor que responde aos pedaços passa da soma.
   */
  @Override
  public final Duration deadline() {
    return STEP.multipliedBy(STEPS);
  }

  @Override
  public final Accepted send(NotificationRequest request) {
    if (request.channel() != channel) {
      throw new IllegalArgumentException("the request belongs to another channel");
    }
    RenderedMessage content = MessageContent.render(request);
    String id = ids.next().toString();
    boolean refused;
    try {
      mail.send(message(id, request.destination(), content));
      return new Accepted(id);
    } catch (MailException | MessagingException e) {
      if (failedOnlyToClose(e)) {
        return new Accepted(id);
      }
      refused = destinationRefused(e);
    }
    // Fora do catch: a exceção do SMTP não vira causa nem exceção suprimida.
    throw refused ? new NotificationRejectedException() : new NotificationUnavailableException();
  }

  private MimeMessage message(String id, Destination destination, RenderedMessage content)
      throws MessagingException {
    MimeMessage message = mail.createMimeMessage();
    message.setFrom(new InternetAddress(SENDER));
    message.setRecipient(
        Message.RecipientType.TO,
        new InternetAddress(
            channel == NotificationChannel.EMAIL ? destination.reveal() : SMS_MAILBOX));
    message.setHeader(CHANNEL_HEADER, channel.value());
    if (channel == NotificationChannel.SMS) {
      message.setHeader(DESTINATION_HEADER, destination.masked());
    }
    message.setSubject(content.subject(), StandardCharsets.UTF_8.name());
    message.setText(content.text(), StandardCharsets.UTF_8.name());
    message.setSentDate(Date.from(clock.instant()));
    // Sem o cabeçalho, o cliente gera um com o nome da máquina.
    message.setHeader("Message-ID", "<" + id + "@okeimind.test>");
    return message;
  }

  /**
   * O servidor aceitou a mensagem, e só a despedida falhou, como quando ele corta a conexão logo
   * depois do aceite. O {@link JavaMailSenderImpl} põe na exceção cada mensagem que não saiu,
   * também quando não consegue conectar, e a falha de autenticação é de outra classe. Sem nenhuma
   * na lista, a exceção é do fechamento.
   */
  static boolean failedOnlyToClose(Exception failure) {
    return failure instanceof MailSendException sending
        && sending.getMessageExceptions().length == 0;
  }

  /**
   * O servidor recusou o destinatário em definitivo, ou o cliente não leu o endereço. O cliente
   * SMTP põe em {@code invalidAddresses} só a resposta permanente; numa provisória, o endereço vai
   * para os não enviados.
   */
  private static boolean destinationRefused(Exception failure) {
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    Deque<Throwable> pending = new ArrayDeque<>();
    pending.add(failure);
    while (!pending.isEmpty()) {
      Throwable current = pending.remove();
      if (!seen.add(current)) {
        continue;
      }
      if (current instanceof AddressException) {
        return true;
      }
      if (current instanceof SendFailedException send
          && send.getInvalidAddresses() != null
          && send.getInvalidAddresses().length > 0) {
        return true;
      }
      if (current instanceof MailSendException failed) {
        pending.addAll(List.of(failed.getMessageExceptions()));
      }
      if (current instanceof MessagingException messaging && messaging.getNextException() != null) {
        pending.add(messaging.getNextException());
      }
      if (current.getCause() != null) {
        pending.add(current.getCause());
      }
    }
    return false;
  }
}
