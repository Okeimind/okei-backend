package io.github.okeimind.shared;

import org.jspecify.annotations.Nullable;

/**
 * Regra dos nomes de exibição (organização e operador): de 1 a 200 pontos de código, com algum
 * caractere visível (marca combinante, preenchimento hangul e braile vazio não contam), e sem
 * caractere de controle, de formatação (como o espaço de largura zero e a marca de direção),
 * separador de linha ou de parágrafo, surrogate solto, uso privado ou ponto de código não
 * atribuído. O nome não é impresso pela ferramenta nem vai à trilha; a regra existe para quem
 * listar os nomes depois não receber sequência de terminal nem nome invisível.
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
      if (visible(codePoint)) {
        visible = true;
      }
    }
    return visible;
  }

  /**
   * Pontos de código que são letra ou símbolo para o Unicode e não deixam marca na tela: os
   * preenchimentos hangul e o braile vazio.
   */
  private static final java.util.Set<Integer> BLANK_CHARACTERS =
      java.util.Set.of(0x115F, 0x1160, 0x3164, 0xFFA0, 0x2800);

  /**
   * Se o ponto de código deixa marca visível sozinho: não é espaço, não é marca combinante (acento
   * combinante, seletor de variação, conector invisível de grafema) e não é um dos caracteres em
   * branco da lista.
   */
  private static boolean visible(int codePoint) {
    int type = Character.getType(codePoint);
    return !Character.isWhitespace(codePoint)
        && type != Character.SPACE_SEPARATOR
        && type != Character.NON_SPACING_MARK
        && type != Character.COMBINING_SPACING_MARK
        && type != Character.ENCLOSING_MARK
        && !BLANK_CHARACTERS.contains(codePoint);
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
