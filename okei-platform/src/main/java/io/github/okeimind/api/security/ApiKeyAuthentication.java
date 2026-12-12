package io.github.okeimind.api.security;

import io.github.okeimind.iam.RequestActor;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * Autenticação de uma requisição da API: o principal é o {@link RequestActor}, e cada escopo de API
 * da credencial vira a autoridade {@code SCOPE_<escopo>}. Não guarda a chave, o segredo nem o hash.
 */
public final class ApiKeyAuthentication extends AbstractAuthenticationToken {

  private static final long serialVersionUID = 1L;

  /** Prefixo das autoridades de escopo de API. */
  public static final String SCOPE_PREFIX = "SCOPE_";

  private final transient RequestActor actor;

  ApiKeyAuthentication(RequestActor actor) {
    super(authorities(actor));
    this.actor = Objects.requireNonNull(actor, "actor");
    setAuthenticated(true);
  }

  @Override
  public @Nullable Object getCredentials() {
    return null;
  }

  @Override
  public RequestActor getPrincipal() {
    return actor;
  }

  private static List<GrantedAuthority> authorities(RequestActor actor) {
    return actor.apiScopes().stream()
        .sorted()
        .<GrantedAuthority>map(scope -> new SimpleGrantedAuthority(SCOPE_PREFIX + scope))
        .toList();
  }
}
