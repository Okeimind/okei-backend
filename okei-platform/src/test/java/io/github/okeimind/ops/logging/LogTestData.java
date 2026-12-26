package io.github.okeimind.ops.logging;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Valores sensíveis de teste, gerados a cada execução. Nenhum valor fixo vai para o código. */
public final class LogTestData {

  private static final SecureRandom RANDOM = new SecureRandom();

  private LogTestData() {}

  /** Token de link: 256 bits aleatórios em base64url, sem preenchimento. */
  public static String linkToken() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** Segredo de credencial: 64 caracteres hexadecimais, que a máscara do log não toca. */
  public static String credentialSecret() {
    return hexKeptByTheMask(32);
  }

  /**
   * Hexadecimal válido de {@code bytes} bytes, com um dígito e uma letra de a a f em cada byte,
   * para o identificador ou segredo que o teste sorteia e depois procura no log. Sem dois dígitos
   * seguidos, a máscara nunca o esconde.
   */
  public static String hexKeptByTheMask(int bytes) {
    StringBuilder text = new StringBuilder(2 * bytes);
    for (int i = 0; i < bytes; i++) {
      text.append((char) ('0' + RANDOM.nextInt(10))).append((char) ('a' + RANDOM.nextInt(6)));
    }
    return text.toString();
  }

  /**
   * O valor e a forma dele depois da máscara, nessa ordem e sem repetição. Vale para o valor que o
   * teste não escolhe, como o hexadecimal de uma chave ou de um hash: com oito dígitos seguidos, um
   * vazamento sai mascarado no log e a busca só pelo valor cru não o acha.
   *
   * <p>A forma mascarada só casa se a máscara não juntar o valor a outro número da linha, colado ou
   * depois de um separador que ela aceita, como espaço, ponto, hífen, sublinhado, parêntese ou
   * quebra de linha. Em {@code chave=valor} e em campo JSON o valor fica isolado.
   *
   * <p>Base64 com {@code s/} no começo ou {@code /s/} no meio vira o template do link de
   * assinatura. Essa forma fica de fora: ela casaria com qualquer rota de link do log.
   */
  public static Set<String> loggedForms(String value) {
    Set<String> forms = new LinkedHashSet<>(List.of(value));
    String masked = PiiMasker.mask(value);
    if (!masked.contains("{token}")) {
      forms.add(masked);
    }
    return forms;
  }

  /**
   * Parte sorteada de um canário, com {@code bytes} bytes, só de letras. O canário procurado no log
   * usa esta forma: em hexadecimal, oito dígitos seguidos passam por telefone ou documento, a
   * máscara os esconde e a varredura não acha o que vazou.
   */
  public static String letters(int bytes) {
    byte[] random = new byte[bytes];
    RANDOM.nextBytes(random);
    return lettersOnly(random);
  }

  /** Hexadecimal com os dígitos 0 a 9 trocados pelas letras g a p. */
  static String lettersOnly(byte[] bytes) {
    StringBuilder text = new StringBuilder(2 * bytes.length);
    for (char c : HexFormat.of().formatHex(bytes).toCharArray()) {
      text.append(Character.isDigit(c) ? (char) ('g' + (c - '0')) : c);
    }
    return text.toString();
  }

  /** Código de uso único com 6 dígitos, sem zero à esquerda. */
  public static String otp() {
    return Integer.toString(100_000 + RANDOM.nextInt(900_000));
  }

  /** Telefone fictício em E.164: {@code +55}, DDD, 9 e oito dígitos aleatórios. */
  public static String phone() {
    return "+55" + (11 + RANDOM.nextInt(89)) + "9" + digits(8);
  }

  /** Telefone fictício com DDD entre parênteses e hífen. */
  public static String formattedPhone() {
    return "(" + (11 + RANDOM.nextInt(89)) + ") 9" + digits(4) + "-" + digits(4);
  }

  /** Telefone fictício com sublinhado entre os grupos: DDD, 9 e oito dígitos. */
  public static String underscoredPhone() {
    return (11 + RANDOM.nextInt(89)) + "_9" + digits(4) + "_" + digits(4);
  }

  /** Telefone fictício em E.164 com espaço não separável (U+00A0) entre os grupos. */
  public static String phoneWithNoBreakSpaces() {
    return "+55\u00A0" + (11 + RANDOM.nextInt(89)) + "\u00A09" + digits(4) + "\u00A0" + digits(4);
  }

  /**
   * Telefone fictício em E.164 com o separador dado entre os grupos, por exemplo o espaço fino não
   * separável (U+202F) ou a tabulação.
   */
  public static String phoneSeparatedBy(String separator) {
    return "+55"
        + separator
        + (11 + RANDOM.nextInt(89))
        + separator
        + "9"
        + digits(4)
        + separator
        + digits(4);
  }

  /**
   * Telefone fictício com barra entre o DDD e o número, com ou sem hífen: {@code DD/9XXXX-XXXX}.
   */
  public static String phoneWithSlashAfterTheAreaCode(boolean hyphen) {
    return (11 + RANDOM.nextInt(89)) + "/9" + digits(4) + (hyphen ? "-" : "") + digits(4);
  }

  /** Telefone fixo fictício com barra entre o DDD e o número de 8 dígitos: {@code DD/XXXX-XXXX}. */
  public static String landlineWithSlashAfterTheAreaCode() {
    return (11 + RANDOM.nextInt(89)) + "/" + (2 + RANDOM.nextInt(4)) + digits(3) + "-" + digits(4);
  }

  /**
   * O mesmo texto com cada dígito ASCII trocado pelo dígito de mesmo valor do sistema numérico cujo
   * zero é {@code zero}, por exemplo U+0660 para os árabes-índicos. O resto fica como está.
   */
  public static String inDigits(String text, int zero) {
    StringBuilder converted = new StringBuilder(text.length() * 2);
    text.codePoints()
        .forEach(c -> converted.appendCodePoint(c >= '0' && c <= '9' ? zero + (c - '0') : c));
    return converted.toString();
  }

  /**
   * O mesmo texto com dígitos, ponto, parênteses, sublinhado, mais e hífen ASCII trocados pelos de
   * largura total (U+FF10 a U+FF19, U+FF0E, U+FF08, U+FF09, U+FF3F, U+FF0B e U+FF0D).
   */
  public static String fullWidth(String text) {
    StringBuilder wide = new StringBuilder(text.length());
    for (char c : text.toCharArray()) {
      wide.append(".()_+-0123456789".indexOf(c) >= 0 ? (char) (c - 0x20 + 0xFF00) : c);
    }
    return wide.toString();
  }

  /** O mesmo texto com {@code between} entre cada par de caracteres vizinhos. */
  public static String interleaved(String text, String between) {
    StringBuilder result = new StringBuilder(text.length() * (1 + between.length()));
    text.codePoints()
        .forEach(c -> {
          if (!result.isEmpty()) {
            result.append(between);
          }
          result.appendCodePoint(c);
        });
    return result.toString();
  }

  /** E-mail fictício com acento no usuário, no domínio reservado {@code example.com}. */
  public static String emailWithAccentInTheUser() {
    return "usuário." + digits(6) + "@example.com";
  }

  /** E-mail fictício com acento no domínio, sob o domínio de topo reservado {@code .test}. */
  public static String emailWithAccentInTheDomain() {
    return "signer" + digits(6) + "@exämple.test";
  }

  /** E-mail fictício com o ponto do domínio codificado em URL ({@code %2E}). */
  public static String emailWithEncodedDot() {
    return "signer" + digits(6) + "@example%2Ecom";
  }

  /** CPF fictício com dígitos verificadores válidos, só com dígitos. */
  public static String cpf() {
    int[] digits = new int[11];
    for (int i = 0; i < 9; i++) {
      digits[i] = RANDOM.nextInt(10);
    }
    digits[9] = cpfCheckDigit(digits, 9);
    digits[10] = cpfCheckDigit(digits, 10);
    StringBuilder cpf = new StringBuilder(11);
    for (int digit : digits) {
      cpf.append(digit);
    }
    return cpf.toString();
  }

  /** CPF no formato {@code 000.000.000-00}. */
  public static String formattedCpf(String cpf) {
    return cpf.substring(0, 3)
        + "."
        + cpf.substring(3, 6)
        + "."
        + cpf.substring(6, 9)
        + "-"
        + cpf.substring(9);
  }

  /** E-mail fictício no domínio reservado {@code example.com}. */
  public static String email() {
    return "signer" + digits(6) + "@example.com";
  }

  private static int cpfCheckDigit(int[] digits, int length) {
    int sum = 0;
    for (int i = 0; i < length; i++) {
      sum += digits[i] * (length + 1 - i);
    }
    int rest = sum % 11;
    return rest < 2 ? 0 : 11 - rest;
  }

  private static String digits(int count) {
    StringBuilder digits = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      digits.append(RANDOM.nextInt(10));
    }
    return digits.toString();
  }
}
