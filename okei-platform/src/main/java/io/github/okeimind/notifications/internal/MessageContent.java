package io.github.okeimind.notifications.internal;

import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationRejectedException;
import io.github.okeimind.notifications.NotificationRequest;
import io.github.okeimind.notifications.NotificationType;
import java.text.Normalizer;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Texto de cada mensagem. Todo adaptador monta a mensagem por {@link #render}, que recusa destino
 * fora do ASCII, parâmetro fora da lista do modelo e texto com link.
 *
 * <p>As mensagens levam só o código e o nome da plataforma. O texto é puro, sem HTML: não há
 * imagem, pixel de abertura nem rastreador de clique.
 */
public final class MessageContent {

  /** Nome do parâmetro com o código de uso único. */
  public static final String CODE = "code";

  private static final String PLACEHOLDER = "{" + CODE + "}";

  private static final Set<String> OTP_PARAMETERS = Set.of(CODE);

  private static final Map<NotificationChannel, RenderedMessage> OTP =
      Map.of(
          NotificationChannel.EMAIL,
          new RenderedMessage(
              "Okeimind: código de uso único",
              "Okeimind\n\nSeu código de uso único é " + PLACEHOLDER + "\n"),
          NotificationChannel.SMS,
          new RenderedMessage(
              "Okeimind: código de uso único", "Okeimind: seu código é " + PLACEHOLDER));

  /**
   * Endereço de site: {@code http}, {@code www.}, {@code ://}, um nome de domínio (rótulo, ponto e
   * letras coladas) ou um IPv4. Procurado no texto normalizado, em que o ponto de largura total já
   * virou o ASCII.
   */
  private static final Pattern LINK =
      Pattern.compile(
          "http|www\\.|://|[\\p{L}\\p{N}-][.\\u3002]\\p{L}{2,}|\\d{1,3}(?:\\.\\d{1,3}){3}",
          Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

  private MessageContent() {}

  /**
   * Monta a mensagem do pedido.
   *
   * @throws NotificationRejectedException se o destino tem letra fora do ASCII, se os parâmetros
   *     não são exatamente os do modelo ou se o texto tem link
   */
  public static RenderedMessage render(NotificationRequest request) {
    // O cliente SMTP guarda só o último byte de cada letra: a mensagem iria para outro endereço.
    if (!isAscii(request.destination().reveal())) {
      throw new NotificationRejectedException();
    }
    RenderedMessage template = template(request.type(), request.channel());
    if (!request.parameters().keySet().equals(OTP_PARAMETERS)) {
      throw new NotificationRejectedException();
    }
    String code = request.parameters().get(CODE).reveal();
    RenderedMessage message =
        new RenderedMessage(template.subject(), template.text().replace(PLACEHOLDER, code));
    if (hasLink(message.subject()) || hasLink(message.text())) {
      throw new NotificationRejectedException();
    }
    return message;
  }

  private static RenderedMessage template(NotificationType type, NotificationChannel channel) {
    return switch (type) {
      case OTP -> OTP.get(channel);
    };
  }

  private static boolean isAscii(String text) {
    return text.chars().allMatch(c -> c < 0x80);
  }

  static boolean hasLink(String text) {
    return LINK.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).find();
  }

  /**
   * Assunto e texto prontos para o envio. No SMS só o texto é a mensagem; o sink usa o assunto no
   * e-mail em que ele a mostra.
   */
  public record RenderedMessage(String subject, String text) {

    @Override
    public String toString() {
      return "RenderedMessage[hidden]";
    }
  }
}
