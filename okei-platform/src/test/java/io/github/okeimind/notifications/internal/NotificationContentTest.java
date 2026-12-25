package io.github.okeimind.notifications.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationRejectedException;
import io.github.okeimind.notifications.NotificationRequest;
import io.github.okeimind.notifications.NotificationTestData;
import io.github.okeimind.notifications.NotificationType;
import io.github.okeimind.notifications.OneTimeCode;
import io.github.okeimind.notifications.internal.MessageContent.RenderedMessage;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** O texto exato de cada mensagem, por literal, e o que ela não pode levar. */
class NotificationContentTest {

  @Test
  void theSmsHasOnlyTheCodeAndThePlatform() {
    String code = NotificationTestData.code();

    RenderedMessage message =
        MessageContent.render(NotificationTestData.sms(NotificationTestData.phone(), code));

    assertThat(message.text()).isEqualTo("Okeimind: seu código é " + code);
  }

  @Test
  void theEmailHasOnlyTheCodeAndThePlatform() {
    String code = NotificationTestData.code();

    RenderedMessage message =
        MessageContent.render(NotificationTestData.email(NotificationTestData.address(), code));

    assertThat(message.subject()).isEqualTo("Okeimind: código de uso único");
    assertThat(message.text()).isEqualTo("Okeimind\n\nSeu código de uso único é " + code + "\n");
  }

  @ParameterizedTest
  @EnumSource(NotificationChannel.class)
  void noMessageHasTheDestinationALinkOrMarkup(NotificationChannel channel) {
    NotificationRequest request = NotificationTestData.to(channel, NotificationTestData.code());

    RenderedMessage message = MessageContent.render(request);

    assertThat(message.subject() + message.text())
        .doesNotContain(request.destination().reveal(), request.destination().masked())
        .doesNotContainIgnoringCase("http", "www.", "://", "<", "src=", "url(");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://a",
        "HTTPS",
        "www.a",
        "ftp://a",
        "example.com",
        "EXAMPLE.TEST/s/1",
        "código.example",
        "example．com",
        "example。com",
        "ｈｔｔｐ",
        "203.0.113.7/s"
      })
  void smsWithALinkIsRefused(String value) {
    NotificationRequest request = NotificationTestData.sms(NotificationTestData.phone(), value);

    assertThatThrownBy(() -> MessageContent.render(request))
        .isExactlyInstanceOf(NotificationRejectedException.class)
        .hasNoCause();
  }

  @ParameterizedTest
  @ValueSource(strings = {"123456", "12-34-56", "A1B2C3", "1.234"})
  void codeWithoutALinkIsAccepted(String value) {
    assertThat(
            MessageContent.render(NotificationTestData.sms(NotificationTestData.phone(), value))
                .text())
        .endsWith(value);
  }

  @ParameterizedTest
  @EnumSource(NotificationChannel.class)
  void onlyTheParametersOfTheTemplateAreAccepted(NotificationChannel channel) {
    NotificationRequest valid = NotificationTestData.to(channel, NotificationTestData.code());
    OneTimeCode code = OneTimeCode.of(NotificationTestData.code());

    for (Map<String, OneTimeCode> parameters :
        java.util.List.of(
            Map.<String, OneTimeCode>of(),
            Map.of("signer_name", code),
            Map.of("code", code, "signer_name", code),
            Map.of("code", code, "document_name", code),
            Map.of("code", code, "envelope_id", code),
            Map.of("code", code, "link", code))) {
      NotificationRequest request =
          new NotificationRequest(channel, NotificationType.OTP, valid.destination(), parameters);

      assertThatThrownBy(() -> MessageContent.render(request))
          .as("parâmetros %s", parameters.keySet())
          .isExactlyInstanceOf(NotificationRejectedException.class);
    }
  }
}
