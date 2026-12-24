package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.TestCertificateMarker;
import java.security.GeneralSecurityException;
import java.security.InvalidAlgorithmParameterException;
import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXCertPathValidatorResult;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Quais certificados de selo a instância aceita. São duas barreiras: a cadeia chega a uma âncora da
 * lista do ambiente, e a marca de AC de teste em toda a cadeia é a que o ambiente pede.
 *
 * <table>
 *   <caption>Origem exigida em todos os certificados da cadeia, inclusive a âncora</caption>
 *   <tr><th>{@code okei.environment}</th><th>{@code production}</th><th>{@code sandbox}</th></tr>
 *   <tr><td>{@code local}, {@code test}</td><td>okei-devtools</td><td>okei-devtools</td></tr>
 *   <tr><td>{@code integration}</td><td>okei-integration</td><td>okei-integration</td></tr>
 *   <tr><td>outro</td><td>nenhum com a marca</td><td>okei-sandbox</td></tr>
 * </table>
 */
final class AnchorPolicy {

  static final String PRODUCTION_ANCHORS = "okei.signer.anchors.production-file";
  static final String SANDBOX_ANCHORS = "okei.signer.anchors.sandbox-file";

  private final Deployment deployment;
  private final SealEnvironment environment;
  private final List<X509Certificate> anchors;

  private AnchorPolicy(
      Deployment deployment, SealEnvironment environment, List<X509Certificate> anchors) {
    this.deployment = deployment;
    this.environment = environment;
    this.anchors = anchors;
  }

  /**
   * Lê as listas dos dois ambientes. Recusa a lista da instância ausente ou vazia, uma âncora nas
   * duas listas e, fora de {@code local}, {@code test} e {@code integration}, a falta de qualquer
   * uma das duas, sem a qual a interseção não seria conferida.
   */
  static AnchorPolicy from(
      SignerProperties properties, Deployment deployment, SealEnvironment environment) {
    String ownProperty = property(environment);
    String otherProperty =
        property(
            environment == SealEnvironment.PRODUCTION
                ? SealEnvironment.SANDBOX
                : SealEnvironment.PRODUCTION);
    List<X509Certificate> own = read(properties, ownProperty);
    List<X509Certificate> other = read(properties, otherProperty);
    if (own.isEmpty()) {
      throw new StartupRefusedException(ownProperty + " has no trust anchor");
    }
    if (deployment == Deployment.OTHER && other.isEmpty()) {
      throw new StartupRefusedException(otherProperty + " has no trust anchor");
    }
    // Pela chave pública: a mesma AC com outro certificado continua sendo a mesma âncora.
    if (own.stream()
        .anyMatch(anchor ->
            other.stream().anyMatch(that -> that.getPublicKey().equals(anchor.getPublicKey())))) {
      throw new StartupRefusedException(
          PRODUCTION_ANCHORS + " and " + SANDBOX_ANCHORS + " share a trust anchor");
    }
    return new AnchorPolicy(deployment, environment, own);
  }

  private static String property(SealEnvironment environment) {
    return switch (environment) {
      case PRODUCTION -> PRODUCTION_ANCHORS;
      case SANDBOX -> SANDBOX_ANCHORS;
    };
  }

  private static List<X509Certificate> read(SignerProperties properties, String property) {
    return properties
        .optionalPath(property)
        .map(file -> CertificateFiles.read(property, file))
        .orElse(List.of());
  }

  /**
   * Confere a cadeia do certificado de selo no instante dado, sem revogação.
   *
   * @throws StartupRefusedException se ela não chega a uma âncora da lista, se a marca não é a do
   *     ambiente ou se o certificado descumpre {@link SealCertificateRequirements}
   */
  void requireAccepted(List<X509Certificate> chain, Instant at) {
    List<X509Certificate> path = belowAnchor(chain);
    X509Certificate anchor =
        reachedAnchor(path, at)
            .orElseThrow(() ->
                new StartupRefusedException(
                    "the seal certificate chain does not reach a trust anchor in "
                        + property(environment)));
    List<X509Certificate> all = new ArrayList<>(chain);
    all.add(anchor);
    Optional<TestCertificateMarker.Origin> required = requiredOrigin();
    boolean accepted =
        required.isEmpty()
            ? all.stream().noneMatch(TestMarkerReader::isMarked)
            : all.stream()
                .allMatch(certificate -> TestMarkerReader.origin(certificate).equals(required));
    if (!accepted) {
      throw new StartupRefusedException(
          "the seal certificate chain comes from a CA that this environment does not accept");
    }
    boolean production =
        environment == SealEnvironment.PRODUCTION && deployment != Deployment.INTEGRATION;
    SealCertificateRequirements.unmet(path, Optional.of(anchor), production, at)
        .ifPresent(requirement -> {
          throw new StartupRefusedException(requirement.message());
        });
  }

  /** Vazio quando nenhum certificado da cadeia pode ter a marca. */
  private Optional<TestCertificateMarker.Origin> requiredOrigin() {
    return switch (deployment) {
      case LOCAL -> Optional.of(TestCertificateMarker.Origin.DEVTOOLS);
      case INTEGRATION -> Optional.of(TestCertificateMarker.Origin.INTEGRATION);
      case OTHER ->
          environment == SealEnvironment.PRODUCTION
              ? Optional.empty()
              : Optional.of(TestCertificateMarker.Origin.SANDBOX);
    };
  }

  /** A âncora não entra no caminho que o validador confere. */
  private List<X509Certificate> belowAnchor(List<X509Certificate> chain) {
    List<X509Certificate> path = new ArrayList<>();
    for (X509Certificate certificate : chain) {
      if (anchors.contains(certificate)) {
        break;
      }
      path.add(certificate);
    }
    return path;
  }

  private Optional<X509Certificate> reachedAnchor(List<X509Certificate> path, Instant at) {
    if (path.isEmpty()) {
      return Optional.empty();
    }
    try {
      CertPath certPath = CertificateFactory.getInstance("X.509").generateCertPath(path);
      PKIXCertPathValidatorResult result =
          (PKIXCertPathValidatorResult)
              CertPathValidator.getInstance("PKIX").validate(certPath, parameters(at));
      return Optional.of(result.getTrustAnchor().getTrustedCert());
    } catch (GeneralSecurityException e) {
      return Optional.empty();
    }
  }

  private PKIXParameters parameters(Instant at) throws InvalidAlgorithmParameterException {
    PKIXParameters parameters =
        new PKIXParameters(
            anchors.stream()
                .map(anchor -> new TrustAnchor(anchor, null))
                .collect(Collectors.toSet()));
    parameters.setRevocationEnabled(false);
    parameters.setDate(Date.from(at));
    return parameters;
  }
}
