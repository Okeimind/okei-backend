package io.github.okeimind.notifications.adapters.sink;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.notifications.NotificationRequest;
import io.github.okeimind.notifications.NotificationTestData;
import io.github.okeimind.notifications.adapters.sink.FakeSmtpServer.Recipient;
import jakarta.mail.Header;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** O que chega ao servidor SMTP de cada sink, na conversa inteira e na mensagem lida de volta. */
class SinkMessageTest {

  /** Cabeçalhos do e-mail do sink, em lista fixa. */
  private static final List<String> EMAIL_HEADERS =
      List.of(
          "Content-Transfer-Encoding",
          "Content-Type",
          "Date",
          "From",
          "MIME-Version",
          "Message-ID",
          "Subject",
          "To",
          "X-Okei-Channel");

  interface SinkFactory {
    NotificationPort on(NotificationChannel channel, int port);
  }

  static Stream<SinkFactory> sinks() {
    return Stream.of(Sinks::local, Sinks::integration);
  }

  @ParameterizedTest
  @MethodSource("sinks")
  void theSmsArrivesWithTheCodeTheChannelAndTheMaskedPhone(SinkFactory sinks) throws Exception {
    try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.ACCEPTED)) {
      String code = NotificationTestData.code();
      NotificationRequest request = NotificationTestData.sms(NotificationTestData.phone(), code);

      String id =
          sinks.on(NotificationChannel.SMS, server.port()).send(request).providerMessageId();

      MimeMessage message = message(server);
      assertThat(message.getContent())
          .asString()
          .isEqualToIgnoringNewLines("Okeimind: seu código é " + code);
      assertThat(message.getHeader("X-Okei-Channel")).containsExactly("sms");
      assertThat(message.getHeader("X-Okei-Masked-Destination"))
          .containsExactly(request.destination().masked());
      assertThat(message.getHeader("To")).containsExactly("sms@okeimind.test");
      assertThat(message.getMessageID()).isEqualTo("<" + id + "@okeimind.test>");
      String phone = request.destination().reveal();
      assertThat(server.received()).doesNotContain(phone, phone.substring(1), phone.substring(5));
      assertThat(headers(message))
          .containsExactlyInAnyOrderElementsOf(
              Stream.concat(EMAIL_HEADERS.stream(), Stream.of("X-Okei-Masked-Destination"))
                  .toList());
      noLinkOrMarkup(message, server);
    }
  }

  @ParameterizedTest
  @MethodSource("sinks")
  void theEmailArrivesAtTheRecipientWithOnlyTheCode(SinkFactory sinks) throws Exception {
    try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.ACCEPTED)) {
      String code = NotificationTestData.code();
      NotificationRequest request =
          NotificationTestData.email(NotificationTestData.address(), code);

      sinks.on(NotificationChannel.EMAIL, server.port()).send(request);

      MimeMessage message = message(server);
      assertThat(message.getContent().toString().replace("\r\n", "\n"))
          .isEqualToIgnoringNewLines("Okeimind\n\nSeu código de uso único é " + code + "\n");
      assertThat(message.getSubject()).isEqualTo("Okeimind: código de uso único");
      assertThat(message.getHeader("To")).containsExactly(request.destination().reveal());
      assertThat(message.getHeader("X-Okei-Channel")).containsExactly("email");
      assertThat(headers(message)).containsExactlyInAnyOrderElementsOf(EMAIL_HEADERS);
      noLinkOrMarkup(message, server);
    }
  }

  /** Texto puro, sem parte HTML: não há onde pôr imagem, pixel nem rastreador. */
  private static void noLinkOrMarkup(MimeMessage message, FakeSmtpServer server) throws Exception {
    assertThat(message.getContentType()).startsWith("text/plain");
    assertThat(message.getContent()).isInstanceOf(String.class);
    assertThat(message.getContent().toString() + message.getSubject())
        .doesNotContainIgnoringCase("http", "www.", "://", "<", "src=");
    assertThat(server.received())
        .doesNotContainIgnoringCase("http", "<img", "text/html", "multipart");
  }

  private static MimeMessage message(FakeSmtpServer server) throws Exception {
    String received = server.received();
    int start = received.indexOf("\nDATA\n") + "\nDATA\n".length();
    int end = received.indexOf("\n.\n", start);
    byte[] text =
        received.substring(start, end).replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8);
    return new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(text));
  }

  private static List<String> headers(MimeMessage message) throws Exception {
    return Collections.list(message.getAllHeaders()).stream().map(Header::getName).toList();
  }
}
