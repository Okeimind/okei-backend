package io.github.okeimind.notifications;

import io.github.okeimind.notifications.internal.MessageContent;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;

/** Destinos e códigos fictícios, sorteados a cada chamada. */
public final class NotificationTestData {

  private static final SecureRandom RANDOM = new SecureRandom();

  private NotificationTestData() {}

  /** Endereço com um usuário de letras sorteadas, em {@code example.com}. */
  public static String address() {
    return letters(16) + "@" + letters(12) + ".example.com";
  }

  /** Telefone E.164 com o DDD 00, que não existe. */
  public static String phone() {
    return String.format(Locale.ROOT, "+55009%08d", RANDOM.nextInt(100_000_000));
  }

  public static String code() {
    return String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
  }

  public static NotificationRequest email(String address, String code) {
    return request(Destination.email(address), code);
  }

  public static NotificationRequest sms(String phone, String code) {
    return request(Destination.phone(phone), code);
  }

  /** Pedido no canal, com destino sorteado. */
  public static NotificationRequest to(NotificationChannel channel, String code) {
    return switch (channel) {
      case EMAIL -> email(address(), code);
      case SMS -> sms(phone(), code);
    };
  }

  private static NotificationRequest request(Destination destination, String code) {
    return new NotificationRequest(
        destination.channel(),
        NotificationType.OTP,
        destination,
        Map.of(MessageContent.CODE, OneTimeCode.of(code)));
  }

  private static String letters(int count) {
    return RANDOM
        .ints(count, 'a', 'z' + 1)
        .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
        .toString();
  }
}
