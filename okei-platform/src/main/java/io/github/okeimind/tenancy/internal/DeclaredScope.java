package io.github.okeimind.tenancy.internal;

import io.github.okeimind.tenancy.TenantScope;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Escopo declarado da execução corrente, guardado num {@link ScopedValue}.
 *
 * <p>O valor existe só enquanto o trabalho que o declarou roda, na thread que o declarou. Ele some
 * quando o trabalho termina, com sucesso ou com exceção, sem passo de limpeza que possa ser
 * esquecido. Tarefas de executor, threads novas e threads virtuais começam sem escopo.
 */
public final class DeclaredScope {

  private static final ScopedValue<TenantScope> SCOPE = ScopedValue.newInstance();

  private DeclaredScope() {}

  /** Escopo declarado na execução corrente, se houver. */
  public static Optional<TenantScope> current() {
    return SCOPE.isBound() ? Optional.of(SCOPE.get()) : Optional.empty();
  }

  static <T> T call(TenantScope scope, Supplier<T> work) {
    return ScopedValue.where(SCOPE, scope).call(work::get);
  }
}
