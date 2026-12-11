package io.github.okeimind.devtools;

import java.net.URI;
import java.security.cert.X509Certificate;
import java.util.List;

/**
 * Material da AC de teste.
 *
 * @param root AC raiz, autoassinada
 * @param intermediate AC intermediária, emitida pela raiz; assina as folhas e a LCR delas
 * @param seal certificado de selo, emitido pela intermediária
 * @param revokedSeal certificado de selo que a LCR da intermediária lista como revogado
 * @param tsa certificado da TSA, com o uso estendido {@code timeStamping}
 * @param crlBaseUri endereço base do servidor de LCR gravado nos certificados
 */
public record TestPki(
    IssuedCertificate root,
    IssuedCertificate intermediate,
    IssuedCertificate seal,
    IssuedCertificate revokedSeal,
    IssuedCertificate tsa,
    URI crlBaseUri) {

  /** Todos os certificados, da raiz às folhas. */
  public List<X509Certificate> allCertificates() {
    return List.of(
        root.certificate(),
        intermediate.certificate(),
        seal.certificate(),
        revokedSeal.certificate(),
        tsa.certificate());
  }

  /** Cadeia de uma folha emitida pela intermediária, da folha à raiz. */
  public List<X509Certificate> chainOf(IssuedCertificate leaf) {
    return List.of(leaf.certificate(), intermediate.certificate(), root.certificate());
  }
}
