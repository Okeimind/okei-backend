package io.github.okeimind.shared;

import org.jspecify.annotations.Nullable;

/**
 * Regra dos nomes de exibição (organização e operador): de 1 a 200 pontos de código, com algum
 * caractere visível, e sem caractere de controle, de formatação (como o espaço de largura zero e a
 * marca de direção), separador de linha ou de parágrafo, surrogate solto, uso privado ou ponto de
 * código não atribuído. O nome não é impresso pela ferramenta nem vai à trilha; a regra existe para
 * quem listar os nomes depois não receber sequência de terminal nem nome invisível.
 */
public final class DisplayNames {

  /** Maior nome aceito, em pontos de código, o mesmo limite das tabelas. */
  public static final int MAX_LENGTH = 200;

  private DisplayNames() {}

  /** Se o nome segue a regra. */
  public static boolean isValid(@Nullable String name) {
    if (name == null || name.isEmpty()) {
      return false;
    }
    int count = 0;
    boolean visible = false;
    for (int i = 0; i < name.length(); ) {
      int codePoint = name.codePointAt(i);
      i += Character.charCount(codePoint);
      count++;
      if (count > MAX_LENGTH || refused(Character.getType(codePoint))) {
        return false;
      }
      if (!Character.isWhitespace(codePoint)
          && Character.getType(codePoint) != Character.SPACE_SEPARATOR) {
        visible = true;
      }
    }
    return visible;
  }

  private static boolean refused(int type) {
    return type == Character.CONTROL
        || type == Character.FORMAT
        || type == Character.SURROGATE
        || type == Character.PRIVATE_USE
        || type == Character.UNASSIGNED
        || type == Character.LINE_SEPARATOR
        || type == Character.PARAGRAPH_SEPARATOR;
  }
}
