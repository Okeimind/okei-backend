package io.github.okeimind.ops.logging;

import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mascara dado pessoal num texto que vai para o log.
 *
 * <ul>
 *   <li>E-mail: fica a primeira letra do usuário e o domínio de topo ({@code a***@***.com}).
 *   <li>Telefone (de 8 a 15 dígitos, com ou sem {@code +}, espaço, ponto, hífen e parênteses): todo
 *       dígito vira {@code *}, menos os dois últimos.
 *   <li>Caminho de link de assinatura ({@code /s/<valor>}): vira o template {@code /s/{token}}.
 * </ul>
 *
 * <p>A máscara erra para o lado de esconder: um número qualquer com 8 a 15 dígitos também é
 * mascarado.
 */
public final class PiiMasker {

  static final String LINK_TEMPLATE = "/s/{token}";

  private static final Pattern LINK_PATH = Pattern.compile("/s/[^/\\s?#&\"'<>\\[\\]{}]+");

  private static final Pattern EMAIL =
      Pattern.compile("([A-Za-z0-9._%+-]+)@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.([A-Za-z]{2,})");

  /** Começo do número fora de palavra; {@code %2B} é o {@code +} codificado em URL. */
  private static final Pattern PHONE =
      Pattern.compile("(?:(?<=%2[Bb])|(?<![\\w-]))\\+?\\(?\\d[\\d ().-]{6,}\\d(?![\\w-])");

  private static final int PHONE_MIN_DIGITS = 8;
  private static final int PHONE_MAX_DIGITS = 15;
  private static final int PHONE_VISIBLE_DIGITS = 2;

  private PiiMasker() {}

  /** Devolve o texto com links de assinatura, e-mails e telefones mascarados. */
  public static String mask(String text) {
    String masked = LINK_PATH.matcher(text).replaceAll(Matcher.quoteReplacement(LINK_TEMPLATE));
    masked = EMAIL.matcher(masked).replaceAll(PiiMasker::maskEmail);
    return PHONE.matcher(masked).replaceAll(PiiMasker::maskPhone);
  }

  private static String maskEmail(MatchResult match) {
    String user = match.group(1);
    String topLevelDomain = match.group(2);
    return Matcher.quoteReplacement(user.charAt(0) + "***@***." + topLevelDomain);
  }

  private static String maskPhone(MatchResult match) {
    String candidate = match.group();
    long digits = candidate.chars().filter(Character::isDigit).count();
    if (digits < PHONE_MIN_DIGITS || digits > PHONE_MAX_DIGITS) {
      return Matcher.quoteReplacement(candidate);
    }
    StringBuilder masked = new StringBuilder(candidate.length());
    long hidden = digits - PHONE_VISIBLE_DIGITS;
    for (char c : candidate.toCharArray()) {
      if (Character.isDigit(c) && hidden > 0) {
        masked.append('*');
        hidden--;
      } else {
        masked.append(c);
      }
    }
    return Matcher.quoteReplacement(masked.toString());
  }
}
