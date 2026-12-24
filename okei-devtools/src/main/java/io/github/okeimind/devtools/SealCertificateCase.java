package io.github.okeimind.devtools;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Optional;

/**
 * Um certificado de selo com a cadeia dele e o que se espera de quem o confere.
 *
 * @param name descrição curta, para o nome do teste
 * @param seal certificado de selo com a chave
 * @param chain do certificado de selo à raiz, que é a âncora
 * @param broken requisito que o caso descumpre; vazio se o certificado é aceito
 */
public record SealCertificateCase(
    String name,
    IssuedCertificate seal,
    List<X509Certificate> chain,
    Optional<Requirement> broken) {

  /** O que um certificado de selo precisa cumprir. */
  public enum Requirement {
    /** Selo com chave RSA, e nenhuma RSA abaixo da âncora com menos de 2048 bits. */
    KEY,
    /** Nenhum certificado abaixo da âncora assinado com SHA-1. */
    SIGNATURE,
    /** {@code keyUsage} presente e com {@code digitalSignature}. */
    KEY_USAGE,
    /** O certificado de selo não é AC. Só em produção. */
    NOT_A_CA,
    /** Todos os certificados, inclusive a âncora, dentro da validade. Só em produção. */
    VALIDITY;

    private boolean onlyInProduction() {
      return this == NOT_A_CA || this == VALIDITY;
    }
  }

  public X509Certificate anchor() {
    return chain.getLast();
  }

  public boolean acceptedInProduction() {
    return broken.isEmpty();
  }

  /** No sandbox e na integração, onde só parte dos requisitos vale. */
  public boolean acceptedOutsideProduction() {
    return broken.isEmpty() || broken.get().onlyInProduction();
  }

  /** Só o nome: a chave não aparece no relatório dos testes. */
  @Override
  public String toString() {
    return name;
  }
}
