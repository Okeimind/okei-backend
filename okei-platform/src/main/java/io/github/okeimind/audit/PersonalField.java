package io.github.okeimind.audit;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Campo pessoal que entra na trilha só como HMAC, com a normalização aplicada antes do HMAC. A
 * normalização faz o mesmo valor escrito de formas diferentes dar o mesmo HMAC; o serviço de HMAC
 * não normaliza nada.
 *
 * <p>Valor fora da forma esperada sai com {@link IllegalArgumentException} de mensagem fixa, sem o
 * valor.
 */
public enum PersonalField {
  /**
   * IPv4 em quatro números decimais ou IPv6 literal, sem resolução de nome e sem zona; sai na forma
   * textual do JDK, em minúsculas (o IPv6 sem compressão de zeros).
   */
  IP {
    @Override
    String apply(String value) {
      String trimmed = value.strip();
      if (trimmed.indexOf('%') >= 0
          || trimmed.indexOf(':') < 0 && !IPV4_FORM.matcher(trimmed).matches()) {
        throw invalid();
      }
      InetAddress address;
      try {
        address = InetAddress.ofLiteral(trimmed);
      } catch (IllegalArgumentException e) {
        throw invalid();
      }
      if (!(address instanceof Inet4Address) && !(address instanceof Inet6Address)) {
        throw invalid();
      }
      return address.getHostAddress().toLowerCase(Locale.ROOT);
    }
  },
  /** User agent como chegou, sem os espaços das pontas. */
  USER_AGENT {
    @Override
    String apply(String value) {
      return nonEmpty(value.strip());
    }
  },
  /** Nome em NFC, sem espaços nas pontas, com espaços seguidos reduzidos a um e em minúsculas. */
  NAME {
    @Override
    String apply(String value) {
      return nonEmpty(collapse(nfc(value)).toLowerCase(Locale.ROOT));
    }
  },
  /** E-mail em NFC, sem espaços nas pontas e em minúsculas, com uma {@code @} só. */
  EMAIL {
    @Override
    String apply(String value) {
      String email = nfc(value).strip().toLowerCase(Locale.ROOT);
      if (!EMAIL_FORM.matcher(email).matches()) {
        throw invalid();
      }
      return email;
    }
  },
  /**
   * Telefone em E.164: {@code +} e de 8 a 15 dígitos ASCII. Espaço, hífen, ponto e parênteses saem;
   * sem o {@code +} com o código do país, o valor é recusado.
   */
  PHONE {
    @Override
    String apply(String value) {
      String phone = PHONE_SEPARATORS.matcher(value.strip()).replaceAll("");
      if (!PHONE_FORM.matcher(phone).matches()) {
        throw invalid();
      }
      return phone;
    }
  },
  /** Destino de contato: e-mail quando tem {@code @}, telefone nos outros casos. */
  CONTACT {
    @Override
    String apply(String value) {
      return value.indexOf('@') >= 0 ? EMAIL.apply(value) : PHONE.apply(value);
    }
  },
  /** CPF com os 11 dígitos ASCII, sem ponto, hífen nem espaço. */
  CPF {
    @Override
    String apply(String value) {
      String cpf = CPF_SEPARATORS.matcher(value.strip()).replaceAll("");
      if (!CPF_FORM.matcher(cpf).matches()) {
        throw invalid();
      }
      return cpf;
    }
  },
  /** Data em ISO-8601, {@code aaaa-mm-dd}. */
  BIRTH_DATE {
    @Override
    String apply(String value) {
      try {
        return LocalDate.parse(value.strip()).toString();
      } catch (DateTimeParseException e) {
        throw invalid();
      }
    }
  },
  /**
   * Latitude e longitude em graus decimais, separadas por vírgula, cada uma com 6 casas decimais
   * (arredondamento meio para cima), como {@code -12.971400,-38.501400}.
   */
  GEOLOCATION {
    @Override
    String apply(String value) {
      String[] parts = value.strip().split(",", -1);
      if (parts.length != 2) {
        throw invalid();
      }
      return degrees(parts[0], 90) + "," + degrees(parts[1], 180);
    }
  },
  /** Texto livre, como o motivo da recusa: NFC e sem espaços nas pontas. */
  FREE_TEXT {
    @Override
    String apply(String value) {
      return nonEmpty(nfc(value).strip());
    }
  };

  private static final Pattern IPV4_FORM =
      Pattern.compile("[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}");
  private static final Pattern EMAIL_FORM = Pattern.compile("[^@\\s]+@[^@\\s]+");
  private static final Pattern PHONE_SEPARATORS = Pattern.compile("[ .()\\-]");
  private static final Pattern PHONE_FORM = Pattern.compile("\\+[0-9]{8,15}");
  private static final Pattern CPF_SEPARATORS = Pattern.compile("[ .\\-]");
  private static final Pattern CPF_FORM = Pattern.compile("[0-9]{11}");
  private static final Pattern DECIMAL = Pattern.compile("-?[0-9]{1,3}(\\.[0-9]{1,15})?");
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  /**
   * Valor normalizado, pronto para o HMAC.
   *
   * @throws IllegalArgumentException com o valor fora da forma do campo
   */
  public String normalize(String value) {
    Objects.requireNonNull(value, "value");
    return apply(value);
  }

  abstract String apply(String value);

  private static String nfc(String value) {
    return Normalizer.normalize(value, Normalizer.Form.NFC);
  }

  private static String collapse(String value) {
    return WHITESPACE.matcher(value.strip()).replaceAll(" ");
  }

  private static String nonEmpty(String value) {
    if (value.isEmpty()) {
      throw invalid();
    }
    return value;
  }

  private static String degrees(String value, int limit) {
    String text = value.strip();
    if (!DECIMAL.matcher(text).matches()) {
      throw invalid();
    }
    BigDecimal degrees = new BigDecimal(text).setScale(6, RoundingMode.HALF_UP);
    if (degrees.abs().compareTo(BigDecimal.valueOf(limit)) > 0) {
      throw invalid();
    }
    return degrees.signum() == 0
        ? BigDecimal.ZERO.setScale(6).toPlainString()
        : degrees.toPlainString();
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("value does not have the form of the personal field");
  }
}
