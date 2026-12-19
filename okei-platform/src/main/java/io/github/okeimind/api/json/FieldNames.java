package io.github.okeimind.api.json;

import java.util.regex.Pattern;

/**
 * Nome de campo vindo do cliente, antes de sair numa resposta de erro: até 64 caracteres de {@code
 * A-Za-z0-9_.[]-}. Qualquer outro nome sai como {@code invalid_field_name}.
 */
public final class FieldNames {

  public static final String INVALID = "invalid_field_name";

  private static final Pattern ALLOWED = Pattern.compile("[A-Za-z0-9_.\\[\\]-]{1,64}");

  private FieldNames() {}

  public static String forResponse(String name) {
    return ALLOWED.matcher(name).matches() ? name : INVALID;
  }
}
