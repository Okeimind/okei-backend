package io.github.okeimind.iam;

import java.util.Optional;

/**
 * Nova leitura da credencial de quem pede, sem o cache da autenticação, antes de uma gravação que
 * cria, muda ou tira acesso. O efeito dessas gravações sobrevive à credencial que as fez: com o
 * cache, uma chave já revogada ainda poderia emitir outra, ou revogar as boas, por até 15 segundos.
 *
 * <p>Uma revogação confirmada entre esta leitura e o fim da transação não é vista. A janela é a
 * duração da transação, e nada a trava.
 */
public interface CredentialRecheck {

  /**
   * Lê a credencial do ator no banco, na transação corrente.
   *
   * @return vazio se ela ainda vale; {@link AuthenticationResult.Refusal#UNAUTHENTICATED} se foi
   *     revogada ou expirou; {@link AuthenticationResult.Refusal#FORBIDDEN} se a organização ou a
   *     conta dela foi desativada
   * @throws IllegalStateException sem transação ativa, porque a leitura não valeria para a gravação
   */
  Optional<AuthenticationResult.Refusal> recheck(RequestActor actor);
}
