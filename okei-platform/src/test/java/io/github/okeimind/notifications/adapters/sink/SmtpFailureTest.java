package io.github.okeimind.notifications.adapters.sink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.notifications.NotificationTestData;
import io.github.okeimind.notifications.NotificationUnavailableException;
import io.github.okeimind.notifications.adapters.sink.FakeSmtpServer.Fault;
import io.github.okeimind.notifications.adapters.sink.SmtpSink.SmtpServer;
import jakarta.mail.Address;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.MimeMessage;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/** Falhas da conversa SMTP: as que vêm depois do aceite, as que vêm antes e o servidor parado. */
class SmtpFailureTest {

  /** Três vezes o prazo de cada passo, que é de três segundos. */
  private static final Duration LIMIT = Duration.ofSeconds(9);

  private static void send(NotificationPort port) {
    port.send(NotificationTestData.to(port.channel(), NotificationTestData.code()));
  }

  // Antes e depois do aceite

  /**
   * O corte chega ora antes, ora depois da despedida do cliente; por isso são vários envios. Cada
   * um tratado como falha faria o job mandar outro código.
   */
  @ParameterizedTest
  @EnumSource(NotificationChannel.class)
  void theMessageStaysAcceptedWhenTheServerResetsAfterAcceptingIt(NotificationChannel channel)
      throws Exception {
    try (FakeSmtpServer server = FakeSmtpServer.start(Fault.RESETS_AFTER_ACCEPTING)) {
      for (NotificationPort port :
          List.of(Sinks.local(channel, server.port()), Sinks.integration(channel, server.port()))) {
        for (int i = 0; i < 25; i++) {
          assertThat(catchThrowable(() -> send(port))).as("send %d", i).isNull();
        }
      }
    }
  }

  /** Sem a resposta ao texto, o aceite não é certo, e o envio não conta como feito. */
  @ParameterizedTest
  @EnumSource(
      value = Fault.class,
      names = {"CLOSES_BEFORE_ACCEPTING", "RESETS_BEFORE_ACCEPTING"})
  void theMessageIsUnavailableWhenTheConnectionEndsBeforeTheAnswer(Fault fault) throws Exception {
    try (FakeSmtpServer server = FakeSmtpServer.start(fault)) {
      for (NotificationChannel channel : NotificationChannel.values()) {
        for (NotificationPort port :
            List.of(
                Sinks.local(channel, server.port()), Sinks.integration(channel, server.port()))) {
          for (int i = 0; i < 25; i++) {
            assertThat(catchThrowable(() -> send(port)))
                .as("%s, send %d", channel, i)
                .isExactlyInstanceOf(NotificationUnavailableException.class)
                .hasNoCause();
          }
        }
      }
    }
  }

  private enum Step {
    CONNECT,
    LOGIN,
    SEND,
    CLOSE
  }

  /** Transporte que falha nos passos dados, sem rede. */
  private static final class BrokenTransport extends Transport {

    private final Set<Step> broken;

    BrokenTransport(Session session, Set<Step> broken) {
      super(session, null);
      this.broken = broken;
    }

    @Override
    public void connect(String host, int port, String user, String password)
        throws MessagingException {
      if (broken.contains(Step.LOGIN)) {
        throw new AuthenticationFailedException("login");
      }
      failAt(Step.CONNECT);
    }

    @Override
    public void sendMessage(Message message, Address[] addresses) throws MessagingException {
      failAt(Step.SEND);
    }

    @Override
    public void close() throws MessagingException {
      failAt(Step.CLOSE);
    }

    private void failAt(Step step) throws MessagingException {
      if (broken.contains(step)) {
        throw new MessagingException(step.name());
      }
    }
  }

  private static Throwable failure(Step... broken) {
    var mail =
        new JavaMailSenderImpl() {
          @Override
          protected Transport getTransport(Session session) {
            return new BrokenTransport(session, Set.of(broken));
          }
        };
    return catchThrowable(() -> mail.send(mail.createMimeMessage()));
  }

  /**
   * A distinção depende do que o cliente do Spring põe na exceção. Se uma versão nova mudar isso,
   * este caso falha antes de uma mensagem que não saiu contar como aceita.
   */
  @Test
  void onlyTheFailureToCloseHasNoMessageInTheException() {
    Throwable close = failure(Step.CLOSE);
    assertThat(close).isExactlyInstanceOf(MailSendException.class);
    assertThat(SmtpSink.failedOnlyToClose((MailException) close)).isTrue();

    for (Throwable before :
        List.of(
            failure(Step.CONNECT),
            failure(Step.CONNECT, Step.CLOSE),
            failure(Step.SEND),
            failure(Step.SEND, Step.CLOSE))) {
      assertThat(before).isExactlyInstanceOf(MailSendException.class);
      assertThat(((MailSendException) before).getMessageExceptions()).isNotEmpty();
      assertThat(SmtpSink.failedOnlyToClose((MailException) before)).isFalse();
    }
    for (Throwable login : List.of(failure(Step.LOGIN), failure(Step.LOGIN, Step.CLOSE))) {
      assertThat(login).isExactlyInstanceOf(MailAuthenticationException.class);
      assertThat(SmtpSink.failedOnlyToClose((MailException) login)).isFalse();
    }
    assertThat(SmtpSink.failedOnlyToClose(new MessagingException())).isFalse();
  }

  // Servidor parado: cada prazo do cliente

  @Test
  void theServerThatDoesNotAnswerIsUnavailable() throws Exception {
    try (FakeSmtpServer server = FakeSmtpServer.start(Fault.SILENT_ON_CONNECT)) {
      NotificationPort port = Sinks.local(NotificationChannel.EMAIL, server.port());

      assertTimeoutPreemptively(
          LIMIT,
          () ->
              assertThatThrownBy(() -> send(port))
                  .isExactlyInstanceOf(NotificationUnavailableException.class));
    }
  }

  /** A fila de conexões do servidor está cheia: o sistema não responde ao pedido de conexão. */
  @Test
  void theServerThatDoesNotConnectStopsTheClient() throws Exception {
    List<Socket> waiting = new ArrayList<>();
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      fill(server, waiting);
      JavaMailSenderImpl mail = SmtpSink.sender(new SmtpServer("127.0.0.1", server.getLocalPort()));

      assertTimeoutPreemptively(
          LIMIT,
          () ->
              // A mensagem separa o prazo da conexão do prazo da leitura, que viria depois dela.
              assertThatThrownBy(() -> mail.send(mail.createMimeMessage()))
                  .hasStackTraceContaining("Connect timed out"));
    } finally {
      for (Socket socket : waiting) {
        socket.close();
      }
    }
  }

  private static void fill(ServerSocket server, List<Socket> waiting) throws Exception {
    for (int i = 0; i < 500; i++) {
      Socket socket = new Socket();
      waiting.add(socket);
      try {
        socket.connect(server.getLocalSocketAddress(), 300);
      } catch (SocketTimeoutException full) {
        return;
      }
    }
    throw new AssertionError("the queue of the server never filled up");
  }

  /** O texto do código cabe no buffer do sistema; só um texto grande faz a gravação esperar. */
  @Test
  void theServerThatDoesNotReadStopsTheClient() throws Exception {
    try (FakeSmtpServer server = FakeSmtpServer.start(Fault.STOPS_READING_THE_TEXT)) {
      JavaMailSenderImpl mail = SmtpSink.sender(new SmtpServer("127.0.0.1", server.port()));
      MimeMessage message = mail.createMimeMessage();
      message.setFrom("no-reply@okeimind.test");
      message.setRecipients(Message.RecipientType.TO, NotificationTestData.address());
      message.setText(("x".repeat(70) + "\r\n").repeat(500_000));

      assertTimeoutPreemptively(
          LIMIT,
          () -> assertThatThrownBy(() -> mail.send(message)).isInstanceOf(MailException.class));
      assertThat(server.replies()).contains("354 go ahead");
    }
  }

  @Test
  void theThreeTimeoutsAreOfThreeSeconds() {
    assertThat(SmtpSink.sender(new SmtpServer("127.0.0.1", 1)).getJavaMailProperties())
        .containsOnly(
            Map.entry("mail.smtp.connectiontimeout", "3000"),
            Map.entry("mail.smtp.timeout", "3000"),
            Map.entry("mail.smtp.writetimeout", "3000"),
            Map.entry("mail.smtp.quitwait", "false"));
  }

  /** O prazo entra na conta do lease: nove passos de três segundos. */
  @ParameterizedTest
  @EnumSource(NotificationChannel.class)
  void theDeadlineIsTheSumOfTheNineSteps(NotificationChannel channel) {
    assertThat(Sinks.local(channel, 1).deadline()).isEqualTo(Duration.ofSeconds(27));
    assertThat(Sinks.integration(channel, 1).deadline()).isEqualTo(Duration.ofSeconds(27));
  }
}
