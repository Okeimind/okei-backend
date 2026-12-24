package io.github.okeimind.ops;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Valor que existe só na memória de uma execução de job: nasce em {@link PhasedJobHandler#prepare},
 * é usado em {@link PhasedJobHandler#call} e é descartado quando a execução termina, com sucesso ou
 * com falha. Serve ao segredo gerado para a chamada, que não pode ficar guardado em lugar nenhum.
 *
 * <p>Não é serializável, e o {@link #toString()} não mostra o valor. O valor também não entra na
 * mensagem da exceção de quem o lê depois do descarte.
 */
public final class EphemeralValue<V> {

  private volatile @Nullable V value;

  private EphemeralValue(V value) {
    this.value = value;
  }

  public static <V> EphemeralValue<V> of(V value) {
    return new EphemeralValue<>(Objects.requireNonNull(value, "value"));
  }

  /** O valor. Falha com {@link IllegalStateException} depois do descarte. */
  public V get() {
    V current = value;
    if (current == null) {
      throw new IllegalStateException("the ephemeral value was already discarded");
    }
    return current;
  }

  /** Solta a referência ao valor. Quem executa o job chama no fim de cada execução. */
  public void discard() {
    value = null;
  }

  @Override
  public String toString() {
    return "EphemeralValue[hidden]";
  }
}
