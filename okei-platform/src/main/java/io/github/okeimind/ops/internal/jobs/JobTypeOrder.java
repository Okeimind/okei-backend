package io.github.okeimind.ops.internal.jobs;

import java.util.Comparator;
import java.util.List;

/**
 * Ordem em que uma passada do laço percorre os tipos de job. Os tipos de {@link #FIRST} vêm antes,
 * na ordem da lista; os outros vêm depois, em ordem alfabética. A ordem não depende de como os
 * tratadores foram registrados.
 *
 * <p>O envio do código de uso único é o primeiro porque o signatário está esperando por ele. A
 * ordem vale entre os jobs pendentes de uma passada: ela não interrompe um job que já começou.
 */
final class JobTypeOrder implements Comparator<String> {

  /** O tipo é escrito aqui, e não lido do módulo que o trata: a fila não depende dos módulos. */
  static final List<String> FIRST = List.of("notifications.send_otp");

  @Override
  public int compare(String left, String right) {
    int byPosition = Integer.compare(position(left), position(right));
    return byPosition != 0 ? byPosition : left.compareTo(right);
  }

  private static int position(String type) {
    int index = FIRST.indexOf(type);
    return index < 0 ? FIRST.size() : index;
  }
}
