package io.github.okeimind.iam;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Autenticação por chave de API.
 *
 * <p>Ordem das checagens: formato da chave, sem banco (401) → {@code key_id} e comparação do hash
 * do segredo, sempre uma comparação, contra um resumo fixo quando o {@code key_id} não existe (401)
 * → prefixo igual ao ambiente da credencial (401) → expiração pelo {@code Clock} (401) → ponto de
 * controle de quem chama ({@link CredentialCheckpoint}, 429) → organização desativada (403) → conta
 * desativada (403) → conta-alvo (404 ou 403). O escopo da rota é conferido depois, pela segurança
 * de método.
 *
 * <p>A implementação não escreve em log nem em {@code api_credential}.
 */
public interface ApiKeyAuthenticator {

  /**
   * Autentica a requisição.
   *
   * @param authorizationValues todos os valores do cabeçalho {@code Authorization}, na ordem
   *     recebida; vazio quando não há cabeçalho
   * @param targetAccount conta-alvo indicada pela requisição, em texto, ou nulo quando ela não
   *     indica nenhuma
   */
  AuthenticationResult authenticate(
      List<@Nullable String> authorizationValues, @Nullable String targetAccount);

  /**
   * Autentica a requisição e chama o {@code checkpoint} quando a credencial é resolvida, antes das
   * checagens de organização, de conta e de conta-alvo. Recusada pelo checkpoint, a autenticação
   * devolve {@link AuthenticationResult.Refusal#LIMITED}.
   *
   * <p>A implementação padrão, das implementações sem as checagens de estado, chama o checkpoint
   * depois da autenticação aceita.
   */
  default AuthenticationResult authenticate(
      List<@Nullable String> authorizationValues,
      @Nullable String targetAccount,
      CredentialCheckpoint checkpoint) {
    AuthenticationResult result = authenticate(authorizationValues, targetAccount);
    if (result instanceof AuthenticationResult.Authenticated authenticated) {
      RequestActor actor = authenticated.actor();
      CredentialIdentity identity =
          new CredentialIdentity(
              actor.credentialId(),
              actor.scope().environment(),
              actor.scope().organizationId(),
              actor.onBehalfOf() == null ? actor.scope().accountId() : null);
      if (!checkpoint.admit(identity)) {
        return AuthenticationResult.Refusal.LIMITED;
      }
    }
    return result;
  }
}
