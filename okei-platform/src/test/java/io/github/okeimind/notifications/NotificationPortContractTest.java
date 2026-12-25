package io.github.okeimind.notifications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.okeimind.notifications.adapters.sink.FakeSmtpServer;
import io.github.okeimind.notifications.adapters.sink.FakeSmtpServer.Recipient;
import io.github.okeimind.notifications.adapters.sink.Sinks;
import io.github.okeimind.notifications.internal.MessageContent;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Contrato da porta de notificações, contra os sinks e contra um duplo: o aceite, as duas exceções
 * tipadas e o destino e o código fora de todo texto que não seja a mensagem.
 */
class NotificationPortContractTest {

  /** Constrói o adaptador de um canal sobre um servidor em {@code 127.0.0.1}. */
  interface Factory {
    NotificationPort create(int port, @org.jspecify.annotations.Nullable Recipient recipient);
  }

  record Adapter(String name, NotificationChannel channel, Factory factory) {
    @Override
    public String toString() {
      return name;
    }
  }

  static Stream<Adapter> adapters() {
    return Arrays.stream(NotificationChannel.values())
        .flatMap(channel ->
            Stream.of(
                new Adapter(
                    "local " + channel, channel, (port, recipient) -> Sinks.local(channel, port)),
                new Adapter(
                    "integration " + channel,
                    channel,
                    (port, recipient) -> Sinks.integration(channel, port)),
                new Adapter(
                    "double " + channel,
                    channel,
                    (port, recipient) -> new RecordingPort(channel, recipient))));
  }

  // Aceite e exceções tipadas

  @ParameterizedTest
  @MethodSource("adapters")
  void acceptedMessageReturnsTheIdOfTheProvider(Adapter adapter) throws IOException {
    try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.ACCEPTED)) {
      NotificationPort port = adapter.factory().create(server.port(), Recipient.ACCEPTED);
      NotificationRequest request =
          NotificationTestData.to(adapter.channel(), NotificationTestData.code());

      Accepted first = port.send(request);
      Accepted second = port.send(request);

      assertThat(first.providerMessageId()).matches("[!-~]{1,255}");
      assertThat(second).isNotEqualTo(first);
      assertThat(first.toString()).doesNotContain(request.destination().reveal());
      assertThat(port.channel()).isEqualTo(adapter.channel());
      assertThat(port.deadline()).isPositive();
    }
  }

  @ParameterizedTest
  @MethodSource("adapters")
  void refusedDestinationIsPermanentAndCarriesNothing(Adapter adapter) throws IOException {
    try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.REFUSED)) {
      NotificationPort port = adapter.factory().create(server.port(), Recipient.REFUSED);

      failsWith(adapter, port, NotificationRejectedException.class);
    }
  }

  @ParameterizedTest
  @MethodSource("adapters")
  void temporaryRefusalIsUnavailableAndCarriesNothing(Adapter adapter) throws IOException {
    try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.BUSY)) {
      NotificationPort port = adapter.factory().create(server.port(), Recipient.BUSY);

      failsWith(adapter, port, NotificationUnavailableException.class);
    }
  }

  @ParameterizedTest
  @MethodSource("adapters")
  void providerOutOfReachIsUnavailableAndCarriesNothing(Adapter adapter) throws IOException {
    NotificationPort port = adapter.factory().create(FakeSmtpServer.closedPort(), null);

    failsWith(adapter, port, NotificationUnavailableException.class);
  }

  private static void failsWith(
      Adapter adapter, NotificationPort port, Class<? extends Throwable> expected) {
    String code = NotificationTestData.code();
    NotificationRequest request = NotificationTestData.to(adapter.channel(), code);

    Throwable failure = catchThrowable(() -> port.send(request));

    assertThat(failure).isExactlyInstanceOf(expected).hasNoCause().hasNoSuppressedExceptions();
    assertThat(failure.getMessage()).isNull();
    assertThat(stackOf(failure)).doesNotContain(request.destination().reveal());
    assertThat(stackOf(failure)).doesNotContain(request.destination().masked());
    assertThat(stackOf(failure)).doesNotContain(code);
  }

  // Recusas do conteúdo, em todo adaptador

  @ParameterizedTest
  @MethodSource("adapters")
  void textWithALinkIsRefusedBeforeLeaving(Adapter adapter) throws IOException {
    try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.ACCEPTED)) {
      NotificationPort port = adapter.factory().create(server.port(), Recipient.ACCEPTED);
      NotificationRequest request =
          NotificationTestData.to(adapter.channel(), "sign.example.com/s/abc");

      assertThatThrownBy(() -> port.send(request))
          .isExactlyInstanceOf(NotificationRejectedException.class)
          .hasNoCause();
      assertThat(server.received()).isEmpty();
    }
  }

  @ParameterizedTest
  @MethodSource("adapters")
  void parameterOutsideTheListIsRefusedBeforeLeaving(Adapter adapter) throws IOException {
    try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.ACCEPTED)) {
      NotificationPort port = adapter.factory().create(server.port(), Recipient.ACCEPTED);
      NotificationRequest valid =
          NotificationTestData.to(adapter.channel(), NotificationTestData.code());
      NotificationRequest request =
          new NotificationRequest(
              valid.channel(),
              valid.type(),
              valid.destination(),
              Map.of(
                  MessageContent.CODE,
                  OneTimeCode.of(NotificationTestData.code()),
                  "document_name",
                  OneTimeCode.of("contract")));

      assertThatThrownBy(() -> port.send(request))
          .isExactlyInstanceOf(NotificationRejectedException.class);
      assertThat(server.received()).isEmpty();
    }
  }

  /**
   * O cliente SMTP guarda só o último byte de cada letra, e o {@code š} vira {@code a}: a mensagem
   * iria para outra caixa. O {@code é} e o {@code ü} cabem num byte e também são recusados, porque
   * o servidor não sabe em que codificação eles vêm. A recusa vale para todo adaptador, e nada sai.
   */
  @ParameterizedTest
  @MethodSource("adapters")
  void addressOutsideAsciiIsRefusedBeforeLeaving(Adapter adapter) throws IOException {
    if (adapter.channel() != NotificationChannel.EMAIL) {
      return;
    }
    String address = NotificationTestData.address();
    List<String> destinations =
        Stream.of("š", "é", "ü", "\u00aa", "ÿ")
            .flatMap(letter -> Stream.of(letter + address, address.replace("@", "@" + letter)))
            .toList();
    for (String destination : destinations) {
      try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.ACCEPTED)) {
        NotificationPort port = adapter.factory().create(server.port(), Recipient.ACCEPTED);
        NotificationRequest request =
            NotificationTestData.email(destination, NotificationTestData.code());

        assertThatThrownBy(() -> port.send(request))
            .as(destination)
            .isExactlyInstanceOf(NotificationRejectedException.class)
            .hasNoCause();
        assertThat(server.received()).isEmpty();
      }
    }
  }

  @ParameterizedTest
  @MethodSource("adapters")
  void requestOfAnotherChannelIsRefused(Adapter adapter) throws IOException {
    NotificationPort port =
        adapter.factory().create(FakeSmtpServer.closedPort(), Recipient.ACCEPTED);
    NotificationChannel other =
        adapter.channel() == NotificationChannel.SMS
            ? NotificationChannel.EMAIL
            : NotificationChannel.SMS;
    NotificationRequest request = NotificationTestData.to(other, NotificationTestData.code());

    assertThatIllegalArgumentException()
        .isThrownBy(() -> port.send(request))
        .withMessageNotContaining(request.destination().reveal());
  }

  // Destino e código fora de qualquer texto

  @ParameterizedTest
  @EnumSource(NotificationChannel.class)
  void noTextOfTheRequestShowsTheDestinationOrTheCode(NotificationChannel channel) {
    String code = NotificationTestData.code();
    NotificationRequest request = NotificationTestData.to(channel, code);
    Destination destination = request.destination();
    OneTimeCode oneTimeCode = request.parameters().get(MessageContent.CODE);

    assertThat(destination).hasToString("Destination[" + destination.masked() + "]");
    assertThat(oneTimeCode).hasToString("OneTimeCode[hidden]");
    assertThat(MessageContent.render(request)).hasToString("RenderedMessage[hidden]");
    assertThat(request)
        .hasToString("NotificationRequest[channel=" + channel.value() + ", type=otp]");
    assertThat(String.valueOf(request.parameters())).doesNotContain(code);
    // Serializar por engano também não mostra os valores.
    for (Object value : List.of(destination, oneTimeCode)) {
      Throwable failure = catchThrowable(() -> JsonMapper.shared().writeValueAsString(value));
      if (failure == null) {
        assertThat(JsonMapper.shared().writeValueAsString(value)).isEqualTo("{}");
      } else {
        assertThat(stackOf(failure)).doesNotContain(destination.reveal(), code);
      }
    }
  }

  @Test
  void theMaskKeepsOnlyTheFirstLetterAndTheTopLevelDomainOrTwoDigits() {
    assertThat(Destination.email("ana.souza@mail.example.com").masked()).isEqualTo("a***@***.com");
    assertThat(Destination.email("água@exemplo.example.com").masked()).isEqualTo("***@***.com");
    assertThat(Destination.phone("+5500912345678").masked()).isEqualTo("***78");
  }

  /** O maior endereço aceito e o maior último rótulo cabem na coluna do destino mascarado. */
  @Test
  void theLongestDestinationHasAMaskThatFitsTheColumn() {
    String label = "t".repeat(63);
    String longest = "a".repeat(320 - "@b.".length() - label.length()) + "@b." + label;

    assertThat(longest).hasSize(320);
    assertThat(Destination.email(longest).masked()).isEqualTo("a***@***." + label);
    assertThatIllegalArgumentException().isThrownBy(() -> Destination.email("a" + longest));
    assertThatIllegalArgumentException().isThrownBy(() -> Destination.email("a@b." + label + "t"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "canary-one",
        "canary@localhost",
        "canary@a.test,other@b.test",
        "canary@a.test\r\nBcc: other@b.test",
        "Canary <canary@a.test>",
        "canary @a.test",
        "canary@@a.test",
        "canary​@a.test"
      })
  void invalidAddressIsRefusedWithoutTheValue(String address) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Destination.email(address))
        .withMessage("the destination is not a single e-mail address")
        .withNoCause();
  }

  @ParameterizedTest
  @ValueSource(strings = {"5500912345678", "+0500912345678", "+55 00 91234-5678", "+55009", ""})
  void invalidPhoneIsRefusedWithoutTheValue(String phone) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Destination.phone(phone))
        .withMessage("the destination is not an E.164 phone number")
        .withNoCause();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "  ", "12\n34", "12‮34"})
  void invalidCodeIsRefusedWithoutTheValue(String code) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> OneTimeCode.of(code))
        .withMessage("the code must have 1 to 64 visible characters")
        .withNoCause();
  }

  @Test
  void destinationOfAnotherChannelIsRefusedWithoutTheValue() {
    Destination phone = Destination.phone(NotificationTestData.phone());

    assertThatIllegalArgumentException()
        .isThrownBy(() ->
            new NotificationRequest(
                NotificationChannel.EMAIL, NotificationType.OTP, phone, Map.of()))
        .withMessage("the destination does not belong to the channel");
  }

  @Test
  void idOfTheProviderIsVisibleAsciiAndTheRefusalHasNoValue() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Accepted("canary with spaces"))
        .withMessageNotContaining("canary");
    assertThatIllegalArgumentException().isThrownBy(() -> new Accepted("a".repeat(256)));
    assertThat(new Accepted("a".repeat(255)).providerMessageId()).hasSize(255);
  }

  // Assinatura pública, por literal

  @Test
  void thePublicSignatureIsTheFixedList() {
    assertThat(publicMethods(NotificationPort.class))
        .containsExactlyInAnyOrder(
            "Accepted send(NotificationRequest)",
            "Duration deadline()",
            "NotificationChannel channel()",
            "NotificationProvider provider()");
    assertThat(publicMethods(Destination.class))
        .containsExactlyInAnyOrder(
            "Destination email(String)",
            "Destination phone(String)",
            "NotificationChannel channel()",
            "String masked()",
            "String reveal()",
            "String toString()");
    assertThat(publicMethods(OneTimeCode.class))
        .containsExactlyInAnyOrder(
            "OneTimeCode of(String)", "String reveal()", "String toString()");
    assertThat(components(NotificationRequest.class))
        .containsExactly("channel", "type", "destination", "parameters");
    assertThat(components(Accepted.class)).containsExactly("providerMessageId");
    assertThat(NotificationRejectedException.class.getConstructors())
        .extracting(Constructor::getParameterCount)
        .containsExactly(0);
    assertThat(NotificationUnavailableException.class.getConstructors())
        .extracting(Constructor::getParameterCount)
        .containsExactly(0);
  }

  @Test
  void channelsTypesAndProvidersAreTheFixedLists() {
    assertThat(NotificationChannel.values())
        .extracting(NotificationChannel::value)
        .containsExactly("email", "sms");
    assertThat(NotificationType.values())
        .extracting(NotificationType::value)
        .containsExactly("otp");
    assertThat(NotificationProvider.values())
        .extracting(NotificationProvider::value)
        .containsExactly("local_sink", "integration_sink");
  }

  private static List<String> publicMethods(Class<?> type) {
    return Arrays.stream(type.getDeclaredMethods())
        .filter(method -> Modifier.isPublic(method.getModifiers()) && !method.isSynthetic())
        .map(NotificationPortContractTest::signature)
        .toList();
  }

  private static String signature(Method method) {
    return method.getReturnType().getSimpleName()
        + " "
        + method.getName()
        + "("
        + String.join(
            ", ", Arrays.stream(method.getParameterTypes()).map(Class::getSimpleName).toList())
        + ")";
  }

  private static List<String> components(Class<? extends Record> type) {
    return Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).toList();
  }

  private static String stackOf(Throwable failure) {
    StringWriter text = new StringWriter();
    failure.printStackTrace(new PrintWriter(text));
    return text.toString();
  }
}
