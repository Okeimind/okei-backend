package io.github.okeimind.tenancy;

import io.github.okeimind.tenancy.TenantContextException.Reason;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Escopo de tenant de uma execução: a organização inteira num ambiente ({@link Level#ORG}) ou uma
 * conta ({@link Level#ACCOUNT}). Não há escopo padrão nem conversão a partir de texto: o nível é
 * sempre uma das duas constantes.
 *
 * <p>A combinação é validada na criação, antes de qualquer acesso ao banco. Nível, ambiente e
 * organização são obrigatórios; o ambiente é {@code production} ou {@code sandbox}; o escopo de
 * conta exige a conta, e o de organização a recusa. Combinação inválida gera {@link
 * TenantContextException} com o motivo {@link Reason#INVALID_SCOPE}.
 *
 * <p>O {@link #toString()} não mostra os valores, para o escopo não aparecer em log.
 */
public record TenantScope(
    Level level, String environment, UUID organizationId, @Nullable UUID accountId) {

  private static final Set<String> ENVIRONMENTS = Set.of("production", "sandbox");

  /** Nível do escopo. */
  public enum Level {
    /** Todas as contas da organização no ambiente. */
    ORG,
    /** Uma conta. */
    ACCOUNT
  }

  public TenantScope {
    if (level == null
        || environment == null
        || !ENVIRONMENTS.contains(environment)
        || organizationId == null
        || (level == Level.ACCOUNT) != (accountId != null)) {
      throw new TenantContextException(Reason.INVALID_SCOPE);
    }
  }

  /** Escopo da organização inteira no ambiente. */
  public static TenantScope org(String environment, UUID organizationId) {
    return new TenantScope(Level.ORG, environment, organizationId, null);
  }

  /** Escopo de uma conta da organização no ambiente. */
  public static TenantScope account(String environment, UUID organizationId, UUID accountId) {
    return new TenantScope(Level.ACCOUNT, environment, organizationId, accountId);
  }

  @Override
  public String toString() {
    return "TenantScope[redacted]";
  }
}
