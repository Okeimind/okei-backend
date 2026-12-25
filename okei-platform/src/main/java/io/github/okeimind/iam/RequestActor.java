package io.github.okeimind.iam;

import io.github.okeimind.tenancy.TenantScope;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Quem faz a requisição: a credencial de API resolvida pela autenticação, o escopo de tenant em que
 * a requisição roda e, quando a credencial de organização age numa conta, a conta em nome da qual
 * age. Só a autenticação cria o ator, a partir da linha da credencial; nenhum cabeçalho, parâmetro
 * ou corpo escolhe ambiente, organização ou ator.
 *
 * <p>O escopo é o que o serviço passa ao {@code TenantContext}: {@code account} da própria conta
 * para a credencial de conta; {@code org} para a de organização sem conta-alvo; {@code account} da
 * conta-alvo para a de organização com conta-alvo.
 *
 * <p>O {@link #toString()} não mostra identificadores nem escopos.
 *
 * @param credentialId a credencial, que é o ator
 * @param scope escopo de tenant da requisição
 * @param onBehalfOf conta-alvo da credencial de organização; nulo nos outros casos
 * @param apiScopes escopos de API da credencial, como {@code envelopes:read}
 * @param expiresAt prazo gravado da credencial, que limita o das que ela cria; nulo sem prazo
 * @param keyId parte pública da chave, para ler a credencial de novo antes de uma gravação que muda
 *     acesso
 */
public record RequestActor(
    UUID credentialId,
    TenantScope scope,
    @Nullable UUID onBehalfOf,
    Set<String> apiScopes,
    @Nullable Instant expiresAt,
    String keyId) {

  public RequestActor {
    Objects.requireNonNull(credentialId, "credentialId");
    Objects.requireNonNull(scope, "scope");
    apiScopes = Set.copyOf(apiScopes);
    Objects.requireNonNull(keyId, "keyId");
  }

  @Override
  public String toString() {
    return "RequestActor[redacted]";
  }
}
