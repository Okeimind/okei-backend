package io.github.okeimind.audit;

import io.github.okeimind.audit.AuditCatalog.EventType;
import io.github.okeimind.audit.AuditCatalog.Field;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

/**
 * Canários de dado pessoal gerados por código a cada execução, um por tipo de campo pessoal do
 * catálogo, e payloads válidos para cada tipo. Domínios {@code example.com} e {@code .test},
 * endereços IP das faixas de documentação, CPF e telefone fictícios.
 */
final class AuditCanaries {

  private static final SecureRandom RANDOM = new SecureRandom();

  /** Canários em texto, pelo nome do dado pessoal. */
  final Map<String, String> text = new LinkedHashMap<>();

  /** Canários numéricos: CPF e telefone escritos como número. */
  final Map<String, Long> numbers = new LinkedHashMap<>();

  AuditCanaries() {
    String tag = Integer.toString(10_000 + RANDOM.nextInt(90_000));
    String cpf = digits(11);
    String phone = "+5571" + "9" + digits(8);
    text.put("cpf", cpf);
    text.put(
        "formatted cpf",
        cpf.substring(0, 3)
            + "."
            + cpf.substring(3, 6)
            + "."
            + cpf.substring(6, 9)
            + "-"
            + cpf.substring(9));
    text.put("email", "canario" + tag + "@example.com");
    text.put("phone", phone);
    text.put("ipv4", "203.0.113." + (1 + RANDOM.nextInt(250)));
    text.put("ipv6", "2001:db8::" + Integer.toHexString(1 + RANDOM.nextInt(60_000)));
    text.put("user agent", "Mozilla/5.0 (CanarioBrowser " + tag + ")");
    text.put("name", "Canario Teste" + tag);
    text.put(
        "birth date",
        "19"
            + (50 + RANDOM.nextInt(40))
            + "-0"
            + (1 + RANDOM.nextInt(9))
            + "-1"
            + RANDOM.nextInt(9));
    text.put("geolocation", "-12.97" + digits(4) + ",-38.50" + digits(4));
    text.put("otp destination", "destino" + tag + "@canario.test");
    text.put("refusal text", "Recuso assinar, canario " + tag);
    numbers.put("numeric cpf", Long.parseLong(cpf));
    numbers.put("numeric phone", Long.parseLong(phone.substring(1)));
  }

  /** O canário de cada campo pessoal do catálogo, pela normalização do campo. */
  String forField(PersonalField personal) {
    return switch (personal) {
      case IP -> text.get("ipv4");
      case USER_AGENT -> text.get("user agent");
      case NAME -> text.get("name");
      case EMAIL -> text.get("email");
      case PHONE -> text.get("phone");
      case CONTACT -> text.get("otp destination");
      case CPF -> text.get("cpf");
      case BIRTH_DATE -> text.get("birth date");
      case GEOLOCATION -> text.get("geolocation");
      case FREE_TEXT -> text.get("refusal text");
    };
  }

  /** Todos os valores em texto, inclusive os de forma alternativa. */
  List<String> allText() {
    return List.copyOf(text.values());
  }

  /** Cada forma de cada canário que uma varredura procura: como veio, normalizada e codificada. */
  Set<String> forms() {
    Set<String> forms = new LinkedHashSet<>();
    for (String value : text.values()) {
      byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
      forms.add(value);
      forms.add(value.toLowerCase(Locale.ROOT));
      forms.add(URLEncoder.encode(value, StandardCharsets.UTF_8));
      forms.add(Base64.getEncoder().encodeToString(bytes));
      forms.add(HexFormat.of().formatHex(bytes));
    }
    for (PersonalField field : PersonalField.values()) {
      forms.add(field.normalize(forField(field)));
    }
    forms.add(PersonalField.CPF.normalize(text.get("formatted cpf")));
    forms.add(PersonalField.IP.normalize(text.get("ipv6")));
    numbers.values().forEach(number -> forms.add(Long.toString(number)));
    forms.add(text.get("phone").substring(3));
    return forms;
  }

  /** As formas de canário que aparecem no texto. */
  List<String> foundIn(String output) {
    return forms().stream().filter(output::contains).toList();
  }

  /**
   * Payload válido do tipo, com todos os campos, opcionais inclusive. O HMAC de cada campo pessoal
   * vem da função dada, que recebe o campo.
   */
  static Map<String, Object> validPayload(EventType type, Function<Field, String> hmac) {
    Map<String, Object> data = new LinkedHashMap<>();
    for (Field field : type.fields().values()) {
      data.put(field.name(), validValue(field, hmac));
    }
    return data;
  }

  static Object validValue(Field field, Function<Field, String> hmac) {
    return switch (field.shape()) {
      case HMAC -> hmac.apply(field);
      case SHA256 -> sha256(UUID.randomUUID().toString());
      case REFERENCE -> UUID.randomUUID().toString();
      case INSTANT -> AuditCatalog.instant(Instant.parse("2026-12-12T10:00:00.250Z"));
      case VERSION -> "v3";
      case ENUM -> new TreeSet<>(field.values()).first();
      case ENUM_LIST -> List.of(new TreeSet<>(field.values()).first());
      case COUNT -> 7L;
      case FLAG -> true;
    };
  }

  /** HMAC qualquer no formato, para os testes sem a chave do signatário. */
  static String anyHmac() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }

  static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes()));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String digits(int count) {
    StringBuilder digits = new StringBuilder();
    for (int i = 0; i < count; i++) {
      digits.append(RANDOM.nextInt(10));
    }
    return digits.toString();
  }
}
