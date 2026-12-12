package io.github.okeimind.api.security;

import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;

/**
 * De onde a autenticação lê a conta-alvo da credencial de organização. O veículo no contrato HTTP
 * ainda não está fixado; sem um bean deste tipo, nenhuma requisição indica conta-alvo, e a
 * credencial de organização roda no escopo {@code org}.
 */
@FunctionalInterface
public interface TargetAccountSource {

  /** Conta-alvo indicada pela requisição, em texto, ou nulo quando ela não indica nenhuma. */
  @Nullable String targetAccount(HttpServletRequest request);
}
