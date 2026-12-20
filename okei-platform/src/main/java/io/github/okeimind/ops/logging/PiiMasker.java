package io.github.okeimind.ops.logging;

import java.util.Locale;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mascara dado pessoal num texto que vai para o log.
 *
 * <ul>
 *   <li>E-mail: fica a primeira letra do usuário e o domínio de topo ({@code a***@***.com}).
 *       Usuário e domínio podem ter letras acentuadas e de qualquer alfabeto, caracteres invisíveis
 *       ({@code \p{Cf}}) e hífens do Unicode ({@code \p{Pd}}). Vale também o arroba pequeno U+FE6B
 *       e o ponto de largura total ou ideográfico antes do domínio de topo.
 *   <li>Número com 8 dígitos ou mais (telefone, CPF ou qualquer outro), com dígitos de qualquer
 *       sistema numérico ({@code \p{Nd}}, como os árabes-índicos U+0660 a U+0669 e U+06F0 a
 *       U+06F9), com ou sem {@code +}, espaço, qualquer separador de espaço do Unicode ({@code
 *       \p{Zs}}, como U+00A0 e U+202F), tabulação, ponto, hífen de qualquer alfabeto ({@code
 *       \p{Pd}} e o sinal de menos U+2212), sublinhado, parênteses, quebra de linha, pontuação de
 *       largura total, separadores árabes, pontos médios e caracteres invisíveis ({@code \p{Cf}},
 *       {@code \p{Mn}} e {@code \p{Me}}) entre os dígitos: todo dígito vira {@code *}, menos os
 *       dois últimos, e os separadores ficam no lugar. A barra conta como separador só entre DDD de
 *       2 dígitos e número de 8 ou 9 dígitos ({@code 71/99999-1234}). O número é mascarado também
 *       quando vem colado a letra, sublinhado ou outro número.
 *   <li>Caminho de link de assinatura ({@code /s/<valor>} ou {@code s/<valor>} no começo de uma
 *       palavra): vira o template {@code /s/{token}}.
 * </ul>
 *
 * <p>Antes da máscara, {@code %40}, {@code %2F}, {@code %2B}, {@code %2E} e {@code %25} são
 * decodificados, para que e-mail, caminho e telefone codificados em URL também sejam reconhecidos.
 *
 * <p>Ficam intactos UUIDs ({@code 8-4-4-4-12} em hexadecimal), datas {@code yyyy-MM-dd} e datas
 * {@code dd/MM/yyyy} em dígitos ASCII, que seriam confundidos com número longo. O arroba de largura
 * total (U+FF20) não é reconhecido. A máscara erra para o lado de esconder: um id numérico, um
 * epoch, um IPv4, uma data em dígitos não ASCII ou um valor com 8 dígitos ou mais também são
 * mascarados.
 */
public final class PiiMasker {

  private static final String LINK_TEMPLATE = "s/{token}";

  /** Percent-encoding dos caracteres que separam e-mail, caminho e telefone. */
  private static final Pattern ENCODED = Pattern.compile("%(?:40|2[FfBb5Ee])");

  private static final int MAX_DECODING_PASSES = 3;

  private static final Pattern LINK_PATH =
      Pattern.compile("(/|(?<![\\w/.~%-]))s/[^/\\s?#&\"'<>\\[\\]{}]+");

  /** Letra, marca de acento ou dígito de qualquer alfabeto. */
  private static final String WORD = "\\p{L}\\p{M}\\p{N}";

  /** Caracteres de formatação invisíveis e hífens do Unicode, aceitos dentro do e-mail. */
  private static final String EMAIL_EXTRA = "\\p{Cf}\\p{Pd}";

  /** Caracteres do usuário do e-mail. */
  private static final String EMAIL_USER = "[" + WORD + EMAIL_EXTRA + "._%+-]";

  /** Arroba: o ASCII e o arroba pequeno U+FE6B. */
  private static final String AT = "[@\\uFE6B]";

  /** Ponto antes do domínio de topo: o ASCII, o de largura total e os ideográficos. */
  private static final String EMAIL_DOTS = ".\\uFF0E\\uFF61\\u3002";

  /**
   * O usuário só começa fora de uma sequência desses caracteres e é consumido sem volta, e o
   * domínio é uma classe de caracteres até o último ponto seguido de letras. Assim uma palavra
   * longa sem arroba custa uma passada, um domínio com muitos rótulos não faz o {@code
   * java.util.regex} recursar uma vez por rótulo, e a busca fica linear no tamanho do texto. Um
   * domínio com rótulo vazio ({@code a@b..com}) também é mascarado.
   */
  private static final Pattern EMAIL =
      Pattern.compile(
          "(?<!"
              + EMAIL_USER
              + ")("
              + EMAIL_USER
              + "++)"
              + AT
              + "["
              + WORD
              + EMAIL_EXTRA
              + "-]["
              + WORD
              + EMAIL_EXTRA
              + EMAIL_DOTS
              + "-]*["
              + EMAIL_DOTS
              + "](\\p{L}{2,})");

  private static final String HEX = "[0-9A-Fa-f]";

  /** Dígito de qualquer sistema numérico: ASCII, árabe-índico, devanágari, largura total etc. */
  private static final String DIGIT = "\\p{Nd}";

  /** Hífens do Unicode ({@code \p{Pd}}, que inclui o ASCII) e o sinal de menos U+2212. */
  private static final String HYPHENS = "\\p{Pd}\\u2212";

  /**
   * Caracteres invisíveis: de formatação ({@code \p{Cf}}, como U+00AD, U+200B a U+200F, U+2060 e
   * U+FEFF) e marcas combinantes sem largura própria ({@code \p{Mn}} e {@code \p{Me}}).
   */
  private static final String INVISIBLES = "\\p{Cf}\\p{Mn}\\p{Me}";

  /** Quebras de linha: LF, CR, U+000B, U+000C, U+0085, U+2028 e U+2029. */
  private static final String LINE_BREAKS = "\\n\\r\\u000B\\u000C\\u0085\\u2028\\u2029";

  /**
   * Pontuação de largura total (ponto, parênteses e sublinhado), os separadores árabes U+066B e
   * U+066C e os pontos médios U+00B7, U+2024, U+2027, U+30FB e U+FF65.
   */
  private static final String WIDE_PUNCTUATION =
      "\\uFF0E\\uFF08\\uFF09\\uFF3F\\u066B\\u066C\\u00B7\\u2024\\u2027\\u30FB\\uFF65";

  /** Separadores aceitos entre os dígitos de um número. O hífen ASCII fica no fim da classe. */
  private static final String SEPARATORS =
      " ()._\\u00A0\\p{Zs}\\t" + LINE_BREAKS + WIDE_PUNCTUATION + HYPHENS + INVISIBLES + "-";

  /**
   * Barra entre o DDD e o número: DDD de 2 dígitos, barra e número de 8 ou 9 dígitos com hífen
   * opcional. Fora desse formato a barra separa os números, e datas como {@code 12/12/2026} ficam
   * intactas.
   */
  private static final String SLASH_PHONE =
      "(?<!" + DIGIT + ")" + DIGIT + "{2}/" + DIGIT + "{4,5}[" + HYPHENS + "-]?" + DIGIT + "{4}(?!"
          + DIGIT + ")";

  /**
   * UUID e data ficam no grupo {@code keep} e saem como estão; o resto é sequência de dígitos com
   * separadores, no grupo {@code number}.
   */
  private static final Pattern NUMBER =
      Pattern.compile(
          "(?<keep>(?<![0-9A-Fa-f])"
              + HEX
              + "{8}-"
              + HEX
              + "{4}-"
              + HEX
              + "{4}-"
              + HEX
              + "{4}-"
              + HEX
              + "{12}(?![0-9A-Fa-f])"
              + "|(?<!\\d)(?:19|20)\\d{2}-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\\d|3[01])(?!\\d))"
              + "|(?<number>"
              + SLASH_PHONE
              + "|\\+?\\(?"
              + DIGIT
              + "["
              + DIGIT
              + SEPARATORS
              + "]*"
              + DIGIT
              + ")");

  private static final int MIN_MASKED_DIGITS = 8;
  private static final int VISIBLE_DIGITS = 2;

  private PiiMasker() {}

  /** Devolve o texto com links de assinatura, e-mails e números longos mascarados. */
  public static String mask(String text) {
    String masked = decodeSeparators(text);
    masked = LINK_PATH.matcher(masked).replaceAll(PiiMasker::maskLink);
    masked = EMAIL.matcher(masked).replaceAll(PiiMasker::maskEmail);
    return NUMBER.matcher(masked).replaceAll(PiiMasker::maskNumber);
  }

  private static String decodeSeparators(String text) {
    String decoded = text;
    for (int pass = 0; pass < MAX_DECODING_PASSES; pass++) {
      String next = ENCODED.matcher(decoded).replaceAll(PiiMasker::decode);
      if (next.equals(decoded)) {
        break;
      }
      decoded = next;
    }
    return decoded;
  }

  private static String decode(MatchResult match) {
    String decoded =
        switch (match.group().toUpperCase(Locale.ROOT)) {
          case "%40" -> "@";
          case "%2F" -> "/";
          case "%2B" -> "+";
          case "%2E" -> ".";
          default -> "%";
        };
    return Matcher.quoteReplacement(decoded);
  }

  private static String maskLink(MatchResult match) {
    return Matcher.quoteReplacement(match.group(1) + LINK_TEMPLATE);
  }

  private static String maskEmail(MatchResult match) {
    String user = match.group(1);
    String topLevelDomain = match.group(2);
    String firstCharacter = user.substring(0, user.offsetByCodePoints(0, 1));
    return Matcher.quoteReplacement(firstCharacter + "***@***." + topLevelDomain);
  }

  private static String maskNumber(MatchResult match) {
    String candidate = match.group();
    long digits = candidate.codePoints().filter(Character::isDigit).count();
    if (match.start("number") < 0 || digits < MIN_MASKED_DIGITS) {
      return Matcher.quoteReplacement(candidate);
    }
    StringBuilder masked = new StringBuilder(candidate.length());
    long hidden = digits - VISIBLE_DIGITS;
    for (int c : candidate.codePoints().toArray()) {
      if (Character.isDigit(c) && hidden > 0) {
        masked.append('*');
        hidden--;
      } else {
        masked.appendCodePoint(c);
      }
    }
    return Matcher.quoteReplacement(masked.toString());
  }
}
