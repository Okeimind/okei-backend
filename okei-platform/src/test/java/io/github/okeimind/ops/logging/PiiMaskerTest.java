package io.github.okeimind.ops.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/** Máscara de e-mail, telefone e link de assinatura no texto que vai para o log. */
class PiiMaskerTest {

  @RepeatedTest(20)
  void emailKeepsOnlyTheFirstLetterAndTheTopLevelDomain() {
    String email = LogTestData.email();

    String masked = PiiMasker.mask("Notification sent to " + email + ".");

    assertThat(masked).isEqualTo("Notification sent to s***@***.com.").doesNotContain(email);
  }

  @Test
  void emailUnderTheTestDomainIsMasked() {
    String email = "user" + System.nanoTime() + "@mail.test";

    assertThat(PiiMasker.mask(email)).isEqualTo("u***@***.test");
  }

  @RepeatedTest(20)
  void e164PhoneKeepsOnlyTheLastTwoDigits() {
    String phone = LogTestData.phone();
    String lastTwo = phone.substring(phone.length() - 2);

    String masked = PiiMasker.mask("Code sent to " + phone);

    assertThat(masked).isEqualTo("Code sent to +***********" + lastTwo);
  }

  @RepeatedTest(20)
  void formattedPhoneKeepsItsSeparators() {
    String phone = LogTestData.formattedPhone();

    String masked = PiiMasker.mask("phone=" + phone + ";");

    assertThat(masked)
        .isEqualTo("phone=(**) *****-**" + phone.substring(phone.length() - 2) + ";")
        .doesNotContain(phone);
  }

  @RepeatedTest(20)
  void phoneWithoutPlusAndUrlEncodedPhoneAreMasked() {
    String phone = LogTestData.phone();
    String digits = phone.substring(1);
    String encoded = URLEncoder.encode(phone, StandardCharsets.UTF_8);

    assertThat(PiiMasker.mask("to " + digits)).doesNotContain(digits);
    assertThat(PiiMasker.mask("GET /verify?to=" + encoded)).doesNotContain(digits);
  }

  @RepeatedTest(20)
  void signingLinkPathBecomesTheRouteTemplate() {
    String token = LogTestData.linkToken();

    assertThat(PiiMasker.mask("No mapping for GET /s/" + token))
        .isEqualTo("No mapping for GET /s/{token}");
    assertThat(PiiMasker.mask("https://sign.example.com/s/" + token + "?x=1"))
        .isEqualTo("https://sign.example.com/s/{token}?x=1");
    assertThat(PiiMasker.mask("/s/" + token + "/consent")).isEqualTo("/s/{token}/consent");
  }

  @Test
  void textWithoutPersonalDataStaysTheSame() {
    String[] texts = {
      "Started OkeiApplication in 2.315 seconds (process running for 2.9)",
      "Tomcat started on port 54321 (http) with context path '/'",
      "Request failed with status 500",
      "request 0193b6a0-7c4e-7d2a-9f10-2b3c4d5e6f70",
      "request 01934567-8901-7234-8567-012345678901",
      "at io.github.okeimind.api.error.ApiExceptionHandler.handle(ApiExceptionHandler.java:72)",
      "route /s/{token}",
      "2026-12-11T13:15:30.123Z",
      "batch_2026-12-11_0193b6a0-7c4e-7d2a-9f10-2b3c4d5e6f70",
      "scheduled for 2026-12-11\u00A013:15:30",
      "worker_1_of_4 retry_3"
    };

    for (String text : texts) {
      assertThat(PiiMasker.mask(text)).as(text).isEqualTo(text);
    }
  }

  @RepeatedTest(5)
  void phoneWithNarrowNoBreakSpacesIsMasked() {
    String phone = LogTestData.phoneSeparatedBy("\u202F");

    assertThat(PiiMasker.mask("to " + phone))
        .isEqualTo("to +**\u202F**\u202F*****\u202F**" + lastTwo(phone));
  }

  @Test
  void phoneWithAnySpaceSeparatorIsMasked() {
    List<String> separators =
        IntStream.rangeClosed(0, Character.MAX_CODE_POINT)
            .filter(c -> Character.getType(c) == Character.SPACE_SEPARATOR)
            .mapToObj(Character::toString)
            .toList();

    assertThat(separators).hasSizeGreaterThan(10).contains("\u202F", "\u3000", "\u2009");
    for (String separator : separators) {
      String phone = LogTestData.phoneSeparatedBy(separator);
      String expected = "+**" + separator + "**" + separator + "*****" + separator + "**";

      assertThat(PiiMasker.mask("to " + phone))
          .as("U+%04X", separator.codePointAt(0))
          .isEqualTo("to " + expected + lastTwo(phone));
    }
  }

  @RepeatedTest(5)
  void phoneWithTabsBetweenTheGroupsIsMasked() {
    String phone = LogTestData.phoneSeparatedBy("\t");

    assertThat(PiiMasker.mask("to " + phone)).isEqualTo("to +**\t**\t*****\t**" + lastTwo(phone));
  }

  @RepeatedTest(5)
  void slashBetweenTheAreaCodeAndTheNumberHidesTheAreaCode() {
    String withHyphen = LogTestData.phoneWithSlashAfterTheAreaCode(true);
    String withoutHyphen = LogTestData.phoneWithSlashAfterTheAreaCode(false);
    String landline = LogTestData.landlineWithSlashAfterTheAreaCode();

    assertThat(PiiMasker.mask("to " + withHyphen + "."))
        .isEqualTo("to **/*****-**" + lastTwo(withHyphen) + ".");
    assertThat(PiiMasker.mask("to " + withoutHyphen))
        .isEqualTo("to **/*******" + lastTwo(withoutHyphen));
    assertThat(PiiMasker.mask("fixo " + landline)).isEqualTo("fixo **/****-**" + lastTwo(landline));
  }

  @Test
  void datesWithSlashesAndOtherControlsStayTheSame() {
    String[] texts = {
      "12/12/2026",
      "01/02/2026",
      "venceu em 12/12/2026 às 10h",
      "entre 01/02/2026 e 31/12/2026",
      "prazo 2026-12-11 e 2026-12-11T13:15:30Z",
      "request 0193b6a0-7c4e-7d2a-9f10-2b3c4d5e6f70",
      "pedido 1234567 e 12/3456",
      "código\t1234567",
      "texto sem dígitos"
    };

    for (String text : texts) {
      assertThat(PiiMasker.mask(text)).as(text).isEqualTo(text);
    }
  }

  private static String lastTwo(String value) {
    return value.substring(value.length() - 2);
  }

  @Test
  void numberWithMoreThanFifteenDigitsIsMaskedToo() {
    assertThat(PiiMasker.mask("id 12345678901234567890")).isEqualTo("id ******************90");
  }

  @RepeatedTest(20)
  void phoneFollowedByAnotherNumberIsMasked() {
    String phone = LogTestData.phone();

    String masked = PiiMasker.mask("sms to " + phone + " 2026");

    assertThat(masked).isEqualTo("sms to +************* **26");
  }

  @RepeatedTest(20)
  void twoPhonesSeparatedBySpaceAreBothMasked() {
    String first = LogTestData.phone();
    String second = LogTestData.phone();

    String lastOfFirst = first.substring(first.length() - 2);
    String lastOfSecond = second.substring(second.length() - 2);

    assertThat(PiiMasker.mask("to " + first.substring(1) + " " + second.substring(1)))
        .isEqualTo("to ************* ***********" + lastOfSecond);
    assertThat(PiiMasker.mask("to " + first + " " + second))
        .isEqualTo("to +***********" + lastOfFirst + " +***********" + lastOfSecond);
  }

  @RepeatedTest(20)
  void phoneOrCpfStuckToLettersOrUnderscoreIsMasked() {
    String digits = LogTestData.phone().substring(1);
    String cpf = LogTestData.cpf();

    assertThat(PiiMasker.mask("phone_" + digits))
        .isEqualTo("phone_***********" + digits.substring(11));
    assertThat(PiiMasker.mask("cpfx" + cpf + "y"))
        .isEqualTo("cpfx*********" + cpf.substring(9) + "y");
    assertThat(PiiMasker.mask("id" + digits + "x" + cpf))
        .doesNotContain(digits)
        .doesNotContain(cpf);
  }

  @RepeatedTest(20)
  void cpfAloneIsMaskedWithAndWithoutPunctuation() {
    String cpf = LogTestData.cpf();
    String formatted = LogTestData.formattedCpf(cpf);
    String lastTwo = cpf.substring(9);

    assertThat(PiiMasker.mask("cpf " + cpf)).isEqualTo("cpf *********" + lastTwo);
    assertThat(PiiMasker.mask("cpf " + formatted)).isEqualTo("cpf ***.***.***-" + lastTwo);
    assertThat(PiiMasker.mask(cpf)).isEqualTo("*********" + lastTwo);
  }

  @RepeatedTest(20)
  void percentEncodedEmailAndLinkPathAreMasked() {
    String email = LogTestData.email();
    String token = LogTestData.linkToken();
    String encodedEmail = URLEncoder.encode(email, StandardCharsets.UTF_8);

    assertThat(PiiMasker.mask("next=%2Fs%2F" + token + "&to=" + encodedEmail))
        .isEqualTo("next=/s/{token}&to=s***@***.com");
    assertThat(PiiMasker.mask("next=%2fs%2f" + token)).isEqualTo("next=/s/{token}");
    assertThat(PiiMasker.mask("next=%252Fs%252F" + token)).isEqualTo("next=/s/{token}");
    assertThat(PiiMasker.mask("to=" + email.replace("@", "%2540"))).isEqualTo("to=s***@***.com");
  }

  @RepeatedTest(20)
  void linkPathWithoutTheLeadingSlashIsMasked() {
    String token = LogTestData.linkToken();

    assertThat(PiiMasker.mask("redirect to s/" + token)).isEqualTo("redirect to s/{token}");
    assertThat(PiiMasker.mask("path=s/" + token + "/consent")).isEqualTo("path=s/{token}/consent");
  }

  @RepeatedTest(20)
  void phoneWithUnderscoresBetweenTheGroupsIsMasked() {
    String phone = LogTestData.underscoredPhone();

    assertThat(PiiMasker.mask("to " + phone))
        .isEqualTo("to **_*****_**" + phone.substring(phone.length() - 2));
  }

  @RepeatedTest(20)
  void phoneWithNoBreakSpacesIsMasked() {
    String phone = LogTestData.phoneWithNoBreakSpaces();

    assertThat(PiiMasker.mask("to " + phone))
        .isEqualTo("to +**\u00A0**\u00A0*****\u00A0**" + phone.substring(phone.length() - 2));
  }

  @RepeatedTest(20)
  void emailWithAccentInTheUserIsMaskedFromTheFirstLetter() {
    String email = LogTestData.emailWithAccentInTheUser();

    assertThat(PiiMasker.mask("sent to " + email)).isEqualTo("sent to u***@***.com");
  }

  @RepeatedTest(20)
  void emailWithAccentInTheDomainIsMasked() {
    String email = LogTestData.emailWithAccentInTheDomain();

    assertThat(PiiMasker.mask("sent to " + email)).isEqualTo("sent to s***@***.test");
  }

  @RepeatedTest(20)
  void emailWithEncodedDotInTheDomainIsMasked() {
    String email = LogTestData.emailWithEncodedDot();

    assertThat(PiiMasker.mask("to=" + email)).isEqualTo("to=s***@***.com");
    assertThat(PiiMasker.mask("to=" + email.replace("%2E", "%2e"))).isEqualTo("to=s***@***.com");
    assertThat(PiiMasker.mask("to=" + email.replace("%2E", "%252E"))).isEqualTo("to=s***@***.com");
  }

  @Test
  void emailWhoseUserStartsOutsideTheBasicPlaneKeepsTheWholeFirstCharacter() {
    assertThat(PiiMasker.mask("\uD835\uDC00signer@example.com"))
        .isEqualTo("\uD835\uDC00***@***.com");
  }

  private static final int ARABIC_INDIC_ZERO = 0x0660;
  private static final int EXTENDED_ARABIC_INDIC_ZERO = 0x06F0;

  /** Hífens do Unicode ({@code \p{Pd}}, de vários alfabetos) e o sinal de menos U+2212. */
  private static List<String> unicodeHyphens() {
    return IntStream.rangeClosed(0, Character.MAX_CODE_POINT)
        .filter(c -> c != '-')
        .filter(c -> Character.getType(c) == Character.DASH_PUNCTUATION || c == 0x2212)
        .mapToObj(Character::toString)
        .toList();
  }

  /** Caracteres de formatação ({@code \p{Cf}}) e marcas combinantes sem largura. */
  private static List<String> invisibles() {
    return IntStream.rangeClosed(0, Character.MAX_CODE_POINT)
        .filter(c -> {
          int type = Character.getType(c);
          return type == Character.FORMAT
              || type == Character.NON_SPACING_MARK
              || type == Character.ENCLOSING_MARK;
        })
        .mapToObj(Character::toString)
        .toList();
  }

  /** Zero de cada sistema numérico do {@code \p{Nd}}, menos o ASCII. */
  private static List<Integer> digitZeros() {
    return IntStream.rangeClosed(0x80, Character.MAX_CODE_POINT)
        .filter(c -> Character.getType(c) == Character.DECIMAL_DIGIT_NUMBER)
        .filter(c -> Character.digit(c, 10) == 0)
        .boxed()
        .toList();
  }

  /** Confere a máscara com o valor no início, no meio e no fim da linha, e o resto intacto. */
  private static void assertMaskedAnywhere(String value, String expected) {
    assertThat(PiiMasker.mask(value)).isEqualTo(expected);
    assertThat(PiiMasker.mask(value + " enviado")).isEqualTo(expected + " enviado");
    assertThat(PiiMasker.mask("para " + value + ", ok")).isEqualTo("para " + expected + ", ok");
    assertThat(PiiMasker.mask("أرسل إلى " + value)).isEqualTo("أرسل إلى " + expected);
  }

  @Test
  void phoneWithAUnicodeHyphenIsMasked() {
    List<String> hyphens = unicodeHyphens();

    assertThat(hyphens)
        .contains("\u2010", "\u2011", "\u2012", "\u2013", "\u2014", "\u2015", "\u2212")
        .contains("\u058A", "\u05BE", "\uFE63", "\uFF0D");
    for (String hyphen : hyphens) {
      String phone = LogTestData.formattedPhone();
      String value = phone.replace("-", hyphen);
      String expected = "(**) *****" + hyphen + "**" + lastTwo(phone);

      assertThat(PiiMasker.mask("to " + value))
          .as("U+%04X", hyphen.codePointAt(0))
          .isEqualTo("to " + expected);
    }
    String phone = LogTestData.formattedPhone();
    assertMaskedAnywhere(phone.replace("-", "\u2212"), "(**) *****\u2212**" + lastTwo(phone));
  }

  @Test
  void phoneWithInvisibleCharactersBetweenDigitsAndSeparatorsIsMasked() {
    List<String> invisibles = invisibles();

    assertThat(invisibles)
        .contains("\u00AD", "\u200B", "\u200C", "\u200D", "\u2060", "\uFEFF")
        .contains("\u200E", "\u200F", "\u061C", "\uFE0F", "\u20E3");
    for (String invisible : invisibles) {
      String phone = LogTestData.phone();
      String formatted = LogTestData.formattedPhone();
      String masked = "+***********" + lastTwo(phone);
      String maskedFormatted = "(**) *****-**" + lastTwo(formatted);

      assertThat(PiiMasker.mask("to " + LogTestData.interleaved(phone, invisible)))
          .as("U+%04X", invisible.codePointAt(0))
          .isEqualTo("to " + LogTestData.interleaved(masked, invisible));
      assertThat(PiiMasker.mask("to " + LogTestData.interleaved(formatted, invisible)))
          .as("U+%04X", invisible.codePointAt(0))
          .isEqualTo("to " + LogTestData.interleaved(maskedFormatted, invisible));
    }
    for (String invisible : List.of("\u00AD", "\u200B")) {
      String digits = LogTestData.phone().substring(1);
      String split = digits.substring(0, 5) + invisible + digits.substring(5);

      assertMaskedAnywhere(split, "*****" + invisible + "******" + lastTwo(digits));
    }
  }

  @Test
  void phoneWithArabicIndicDigitsIsMasked() {
    for (int zero : List.of(ARABIC_INDIC_ZERO, EXTENDED_ARABIC_INDIC_ZERO)) {
      String phone = LogTestData.phone();
      String formatted = LogTestData.formattedPhone();

      assertMaskedAnywhere(
          LogTestData.inDigits(phone, zero),
          LogTestData.inDigits("+***********" + lastTwo(phone), zero));
      assertMaskedAnywhere(
          LogTestData.inDigits(formatted, zero),
          LogTestData.inDigits("(**) *****-**" + lastTwo(formatted), zero));
    }
  }

  @Test
  void phoneWithDigitsOfAnyOtherNumberSystemIsMasked() {
    List<Integer> zeros = digitZeros();

    assertThat(zeros)
        .hasSizeGreaterThan(40)
        .contains(ARABIC_INDIC_ZERO, EXTENDED_ARABIC_INDIC_ZERO)
        // Devanágari, bengali, tailandês, largura total e negrito matemático (fora do plano
        // básico).
        .contains(0x0966, 0x09E6, 0x0E50, 0xFF10, 0x1D7CE);
    for (int zero : zeros) {
      String phone = LogTestData.phone();
      String cpf = LogTestData.formattedCpf(LogTestData.cpf());

      assertThat(PiiMasker.mask("to " + LogTestData.inDigits(phone, zero)))
          .as("U+%04X", zero)
          .isEqualTo("to " + LogTestData.inDigits("+***********" + lastTwo(phone), zero));
      assertThat(PiiMasker.mask("cpf " + LogTestData.inDigits(cpf, zero)))
          .as("U+%04X", zero)
          .isEqualTo("cpf " + LogTestData.inDigits("***.***.***-" + lastTwo(cpf), zero));
    }
  }

  @Test
  void phoneWithUnicodeHyphenInvisiblesAndArabicDigitsTogetherIsMasked() {
    for (String hyphen : List.of("\u2010", "\u2212")) {
      for (String invisible : List.of("\u00AD", "\u200B", "\u2060")) {
        for (int zero : List.of(ARABIC_INDIC_ZERO, EXTENDED_ARABIC_INDIC_ZERO)) {
          String phone = LogTestData.formattedPhone();
          String value =
              LogTestData.interleaved(
                  LogTestData.inDigits(phone.replace("-", hyphen), zero), invisible);
          String expected =
              LogTestData.interleaved(
                  LogTestData.inDigits("(**) *****" + hyphen + "**" + lastTwo(phone), zero),
                  invisible);

          assertMaskedAnywhere(value, expected);
        }
      }
    }
  }

  @Test
  void controlsStayTheSameWithTheNewCharacters() {
    String requestId = UUID.randomUUID().toString();
    String[] texts = {
      "request " + requestId,
      "prazo 2026-12-11 e 2026-12-11T13:15:30Z, venceu em 12/12/2026",
      "pedido " + LogTestData.inDigits("1234567", ARABIC_INDIC_ZERO),
      "pedido " + LogTestData.inDigits("1234567", EXTENDED_ARABIC_INDIC_ZERO),
      "ramal 123\u20104567",
      "código 123\u200B4567",
      "código 1\u00AD2\u00AD3\u00AD4\u00AD5\u00AD6\u00AD7",
      "co\u00ADmo\u2010assim\u200B, sem dígitos \u2212 nenhum",
      "تم إرسال الرمز إلى العميل",
      "الطلب رقم ١٢٣ في عام ٢٠٢٦",
      "الطلب رقم ۱۲۳ في عام ۲۰۲۶"
    };

    for (String text : texts) {
      assertThat(PiiMasker.mask(text)).as(text).isEqualTo(text);
    }
  }

  /**
   * O canário das varreduras de log sai da máscara como entrou, também com bytes que em hexadecimal
   * dariam só dígitos. Em hexadecimal, oito dígitos seguidos bastam para ela o esconder.
   */
  @Test
  void canaryOfTheLogScansIsNeverHiddenByTheMask() {
    byte[] allDigits = {0x64, 0x14, 0x29, 0x00, 0x12, 0x35, 0x78, (byte) 0x99};
    String hidden = "canary-" + HexFormat.of().formatHex(allDigits);
    assertThat(PiiMasker.mask(hidden)).isNotEqualTo(hidden);
    assertThat(LogTestData.lettersOnly(allDigits)).isEqualTo("mkhkipgghijlnopp");

    Stream.concat(
            Stream.of(LogTestData.lettersOnly(allDigits)),
            Stream.generate(() -> LogTestData.letters(16)).limit(200))
        .forEach(letters -> {
          assertThat(letters).matches("[a-p]+");
          for (String prefix : List.of("canary-", "canario", "canary.t", "Canario ", "+55 71 ")) {
            assertThat(PiiMasker.mask(prefix + letters)).isEqualTo(prefix + letters);
          }
        });
  }

  /**
   * O identificador hexadecimal que os testes sorteiam e procuram no log também sai da máscara como
   * entrou: dígito e letra alternados, por construção.
   */
  @Test
  void hexOfTheLogScansIsNeverHiddenByTheMask() {
    Stream.generate(() -> LogTestData.hexKeptByTheMask(16))
        .limit(200)
        .forEach(hex -> {
          assertThat(hex).matches("([0-9][a-f]){16}");
          for (String prefix : List.of("", "key_id=", "ak_live_", "\\x", "+55 71 ")) {
            assertThat(PiiMasker.mask(prefix + hex)).isEqualTo(prefix + hex);
          }
        });
    assertThat(LogTestData.credentialSecret()).matches("([0-9][a-f]){32}");
  }

  /** O valor que a máscara altera é procurado também na forma que o log teria. */
  @Test
  void loggedFormsFindTheValueThatTheMaskHides() {
    String hash = "ab64142900cdc6707c";
    String line = PiiMasker.mask("refused with " + hash + ", 5 rows");

    assertThat(line).doesNotContain(hash);
    assertThat(LogTestData.loggedForms(hash))
        .containsExactly(hash, "ab******00cdc6707c")
        .anyMatch(line::contains);
    assertThat(LogTestData.loggedForms("abcdef")).containsExactly("abcdef");
  }

  /**
   * Base64 que a máscara troca pelo template do link: a forma mascarada fica mais curta que o valor
   * e casaria com qualquer rota de link do log, então só o valor cru é procurado.
   */
  @Test
  void loggedFormsLeaveOutTheTemplateOfTheSigningLink() {
    for (String base64 : List.of("s/" + "Ab+c".repeat(8), "/s/" + "Ab+c".repeat(8))) {
      assertThat(PiiMasker.mask(base64)).endsWith("s/{token}").hasSizeLessThan(16);
      assertThat(LogTestData.loggedForms(base64)).containsExactly(base64);
    }
  }

  /**
   * Domínio com dezenas de milhares de rótulos: a busca de e-mail não estoura a pilha e o e-mail
   * sai mascarado. Uma repetição de grupo no domínio faria o {@code java.util.regex} recursar uma
   * vez por rótulo.
   */
  @Test
  void emailWithAVeryLongDomainIsMaskedWithoutOverflowingTheStack() {
    String domain = "b.".repeat(50_000);

    assertThat(PiiMasker.mask("to signer@" + domain + "test")).isEqualTo("to s***@***.test");
    String withoutTopLevelDomain = "to signer@b" + ".c".repeat(50_000) + " ok";
    assertThat(PiiMasker.mask(withoutTopLevelDomain)).isEqualTo(withoutTopLevelDomain);
  }

  /** Sequências longas sem arroba e com muitos arrobas não mudam o resultado da busca de e-mail. */
  @Test
  void longRunsAroundTheAtSignKeepTheSameMatches() {
    String word = "a".repeat(20_000);

    assertThat(PiiMasker.mask(word)).isEqualTo(word);
    assertThat(PiiMasker.mask(word + " signer@example.com")).isEqualTo(word + " s***@***.com");
    assertThat(PiiMasker.mask("x@y@example.com")).isEqualTo("x@y***@***.com");
    assertThat(PiiMasker.mask("a@b.com@c.com")).isEqualTo("a***@***.com@c.com");
    assertThat(PiiMasker.mask("a@example.com.123")).isEqualTo("a***@***.com.123");
    assertThat(PiiMasker.mask("a@b..com")).isEqualTo("a***@***.com");
  }

  @Test
  void phoneAndCpfWithLineBreaksBetweenTheGroupsAreMasked() {
    for (String lineBreak :
        List.of("\n", "\r", "\r\n", "\u000B", "\u000C", "\u0085", "\u2028", "\u2029")) {
      String phone = LogTestData.phoneSeparatedBy(lineBreak);
      String cpf = LogTestData.formattedCpf(LogTestData.cpf());
      String expected =
          "+**" + lineBreak + "**" + lineBreak + "*****" + lineBreak + "**" + lastTwo(phone);

      assertThat(PiiMasker.mask("to " + phone + " ok"))
          .as("U+%04X", lineBreak.codePointAt(0))
          .isEqualTo("to " + expected + " ok");
      assertThat(PiiMasker.mask("cpf " + cpf.replace(".", "." + lineBreak)))
          .as("U+%04X", lineBreak.codePointAt(0))
          .isEqualTo("cpf ***." + lineBreak + "***." + lineBreak + "***-" + lastTwo(cpf));
    }
  }

  /** CPF e telefone escritos todo em largura total, com a pontuação de largura total. */
  @Test
  void phoneAndCpfWrittenEntirelyInFullWidthAreMasked() {
    String cpf = LogTestData.formattedCpf(LogTestData.cpf());
    String phone = LogTestData.formattedPhone();
    String e164 = LogTestData.phone();

    assertMaskedAnywhere(
        LogTestData.fullWidth(cpf), LogTestData.fullWidth("***.***.***-" + lastTwo(cpf)));
    assertMaskedAnywhere(
        LogTestData.fullWidth(phone), LogTestData.fullWidth("(**) *****-**" + lastTwo(phone)));
    assertMaskedAnywhere(
        LogTestData.fullWidth(e164), LogTestData.fullWidth("+***********" + lastTwo(e164)));
    String underscored = LogTestData.underscoredPhone();
    assertMaskedAnywhere(
        LogTestData.fullWidth(underscored),
        LogTestData.fullWidth("**_*****_**" + lastTwo(underscored)));
  }

  @Test
  void numberWithArabicSeparatorsOrMiddleDotsIsMasked() {
    for (String separator :
        List.of("\u066B", "\u066C", "\u00B7", "\u2024", "\u2027", "\u30FB", "\uFF65")) {
      String cpf = LogTestData.cpf();
      String value =
          cpf.substring(0, 3) + separator + cpf.substring(3, 6) + separator + cpf.substring(6);

      assertThat(PiiMasker.mask("cpf " + LogTestData.inDigits(value, ARABIC_INDIC_ZERO)))
          .as("U+%04X", separator.codePointAt(0))
          .isEqualTo(
              "cpf "
                  + LogTestData.inDigits(
                      "***" + separator + "***" + separator + "***" + lastTwo(cpf),
                      ARABIC_INDIC_ZERO));
    }
  }

  @Test
  void controlsStayTheSameWithLineBreaksAndFullWidthPunctuation() {
    String[] texts = {
      "at a.B.m(B.java:12)\n\tat c.D.n(D.java:34)",
      "linha 1\nlinha 2\r\nlinha 3",
      "pedido \uFF08\uFF11\uFF12\uFF13\uFF09",
      "col\u00B7lecci\u00F3 12\u00B734",
      "texto\u2028sem\u2029d\u00EDgitos"
    };

    for (String text : texts) {
      assertThat(PiiMasker.mask(text)).as(text).isEqualTo(text);
    }
  }

  @Test
  void emailWithInvisiblesUnicodeHyphensSmallAtSignOrWideDotsIsMasked() {
    String number = Long.toString(System.nanoTime());
    String[] emails = {
      "signer\u200B" + number + "@example.com",
      "signer" + number + "\u200B@example.com",
      "signer" + number + "@\u200Bexample.com",
      "signer" + number + "@example\u00AD.com",
      "signer" + number + "@exam\u2010ple.com",
      "signer\u2011" + number + "@example.com",
      "signer" + number + "\uFE6Bexample.com",
      "signer" + number + "@example\uFF0Ecom",
      "signer" + number + "@example\u3002com",
      "signer" + number + "@example\uFF61com"
    };

    for (String email : emails) {
      assertThat(PiiMasker.mask("sent to " + email + " now"))
          .as(email)
          .isEqualTo("sent to s***@***.com now");
    }
  }

  /**
   * Limites descritos no README: o arroba de largura total, os dígitos fora do {@code \p{Nd}} e a
   * barra de largura total entre o DDD e o número não são reconhecidos.
   */
  @Test
  void limitsDescribedInTheReadmeStayUnmasked() {
    String email = "signer\uFF20example.com";
    String superscript = "\u00B9\u00B2\u00B3\u2074\u2075\u2076\u2077\u2078\u2079";
    String phone = LogTestData.formattedPhone();
    String ddd = phone.substring(1, 3);
    String slashed =
        LogTestData.fullWidth(ddd) + "\uFF0F" + LogTestData.fullWidth(phone.substring(5));

    assertThat(PiiMasker.mask("to " + email)).isEqualTo("to " + email);
    assertThat(PiiMasker.mask("to " + superscript)).isEqualTo("to " + superscript);
    assertThat(PiiMasker.mask("to " + slashed))
        .startsWith("to " + LogTestData.fullWidth(ddd) + "\uFF0F*")
        .endsWith(LogTestData.fullWidth(lastTwo(phone)));
  }

  @Test
  void dateWithSpaceBeforeTheTimeStaysTheSame() {
    String text = "scheduled for 2026-12-11 13:15:30";

    assertThat(PiiMasker.mask(text)).isEqualTo(text);
  }
}
