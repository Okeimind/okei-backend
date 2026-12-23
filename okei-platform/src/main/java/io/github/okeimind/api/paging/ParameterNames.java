package io.github.okeimind.api.paging;

import java.util.regex.Pattern;

/**
 * Nome de parâmetro de consulta vindo do cliente, antes de sair numa resposta de erro: até 64
 * caracteres de {@code A-Za-z0-9_.[]-}. Qualquer outro nome (vazio, com marcação, quebra de linha,
 * caractere de controle, unicode ou mais de 64 caracteres) sai como {@link #INVALID}, sem eco.
 */
final class ParameterNames {

  static final String INVALID = "invalid_parameter_name";

  private static final Pattern ALLOWED = Pattern.compile("[A-Za-z0-9_.\\[\\]-]{1,64}");

  private ParameterNames() {}

  static String forResponse(String name) {
    return ALLOWED.matcher(name).matches() ? name : INVALID;
  }
}
