package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.shared.InvalidTimestampException;
import io.github.okeimind.shared.InvalidTimestampException.Reason;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampRejectedException;
import io.github.okeimind.shared.TimestampUnavailableException;
import java.io.IOException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertPathBuilder;
import java.security.cert.CertStore;
import java.security.cert.CollectionCertStoreParameters;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CertSelector;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import org.bouncycastle.asn1.ASN1BitString;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.cmp.PKIFailureInfo;
import org.bouncycastle.asn1.cmp.PKIStatus;
import org.bouncycastle.asn1.cms.Attribute;
import org.bouncycastle.asn1.cms.AttributeTable;
import org.bouncycastle.asn1.ess.ESSCertID;
import org.bouncycastle.asn1.ess.ESSCertIDv2;
import org.bouncycastle.asn1.ess.SigningCertificate;
import org.bouncycastle.asn1.ess.SigningCertificateV2;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.oiw.OIWObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.tsp.TimeStampResp;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.IssuerSerial;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder;
import org.bouncycastle.tsp.TimeStampToken;
import org.bouncycastle.tsp.TimeStampTokenInfo;
import org.jspecify.annotations.Nullable;

/**
 * Confere a resposta da TSA contra o pedido e a configuração do ambiente. Sem estado; seguro para
 * uso concorrente.
 *
 * <p>Ordem: estado da resposta e presença de exatamente um token; assinatura do token com o
 * certificado do signatário e ligação desse certificado ao atributo assinado {@code
 * SigningCertificate}; uso estendido {@code timeStamping} crítico e validade do certificado no
 * {@code genTime}; cadeia até uma âncora do ambiente no {@code genTime}, sem revogação; algoritmo e
 * resumo; nonce; política aceita; desvio do {@code genTime}. O desvio é calculado assim que a
 * assinatura e a cadeia conferem, para a métrica valer também quando o carimbo é recusado depois.
 *
 * <p>A conferência usa o Bouncy Castle e o validador PKIX do JDK, com o instante de validação
 * fixado no {@code genTime}. Nada aqui lê a hora do sistema: o desvio usa o {@link Clock} injetado.
 */
class TimestampResponseVerifier {

  private final Clock clock;
  private final Duration maxSkew;

  TimestampResponseVerifier(Clock clock, Duration maxSkew) {
    this.clock = clock;
    this.maxSkew = maxSkew;
  }

  /** Pedido feito à TSA, para a conferência. */
  record Expected(
      TsaEndpoint endpoint,
      ASN1ObjectIdentifier digestAlgorithm,
      byte[] digest,
      BigInteger nonce) {}

  /** Carimbo conferido, com o desvio medido. */
  record Verified(TimeStampToken token, byte[] encoded, Instant genTime, Duration skew) {}

  /**
   * Desvio medido antes de a conferência terminar, para a métrica do carimbo recusado. Fica nulo
   * quando a assinatura ou a cadeia não conferem: o {@code genTime} de um carimbo que não é da TSA
   * do ambiente não entra na métrica.
   */
  static final class SkewHolder {
    @Nullable Duration skew;
  }

  /**
   * Confere a resposta.
   *
   * @throws TimestampUnavailableException resposta ilegível ou TSA indisponível
   * @throws TimestampRejectedException recusa da TSA
   * @throws InvalidTimestampException carimbo que não passou na conferência
   */
  Verified verify(byte[] responseBytes, Expected expected, SkewHolder skew) {
    TimestampEnvironment environment = expected.endpoint().environment();
    TimeStampResp response = parseResponse(environment, responseBytes);
    checkStatus(environment, response);
    if (response.getTimeStampToken() == null) {
      throw new InvalidTimestampException(environment, Reason.NO_TOKEN);
    }
    TimeStampToken token;
    try {
      token = new TimeStampToken(response.getTimeStampToken());
    } catch (Exception e) {
      throw new InvalidTimestampException(environment, Reason.NO_TOKEN);
    }
    TimeStampTokenInfo info = token.getTimeStampInfo();
    Instant genTime = info.getGenTime().toInstant();

    verifySigner(environment, token, expected.endpoint().trustAnchors(), genTime);

    Duration measured = Duration.between(clock.instant(), genTime);
    skew.skew = measured;

    checkMessageImprint(environment, info, expected);
    checkNonce(environment, info, expected.nonce());
    checkPolicy(environment, info, expected.endpoint().acceptedPolicy());
    if (measured.abs().compareTo(maxSkew) > 0) {
      throw new InvalidTimestampException(environment, Reason.SKEW_EXCEEDED);
    }
    byte[] encoded;
    try {
      encoded = token.getEncoded();
    } catch (IOException e) {
      throw new InvalidTimestampException(environment, Reason.NO_TOKEN);
    }
    return new Verified(token, encoded, genTime, measured);
  }

  /**
   * Confere quem assinou o token: assinatura com o certificado do signatário, ligação ao atributo
   * assinado, uso estendido {@code timeStamping} crítico e validade no {@code genTime}, e cadeia
   * até uma das âncoras dadas no {@code genTime}, sem revogação. Sem rede. É a parte da conferência
   * que vale também para um token já guardado ({@link StoredTimestampVerifier}).
   *
   * @throws InvalidTimestampException com {@code invalid_signature}, {@code
   *     invalid_tsa_certificate} ou {@code untrusted_tsa}
   */
  static void verifySigner(
      TimestampEnvironment environment,
      TimeStampToken token,
      Set<TrustAnchor> trustAnchors,
      Instant genTime) {
    X509CertificateHolder signer = signerCertificate(environment, token, trustAnchors);
    checkSignature(environment, signer, token);
    X509Certificate signerCertificate = toX509(environment, signer);
    checkTsaCertificate(environment, token, signer, signerCertificate, genTime);
    checkChain(environment, token, signerCertificate, trustAnchors, genTime);
  }

  private static TimeStampResp parseResponse(TimestampEnvironment environment, byte[] bytes) {
    if (bytes.length == 0) {
      throw new TimestampUnavailableException(
          environment, TimestampUnavailableException.Reason.MALFORMED_RESPONSE);
    }
    try {
      // O Bouncy Castle recusa dados depois do objeto.
      return TimeStampResp.getInstance(ASN1Primitive.fromByteArray(bytes));
    } catch (IOException | RuntimeException e) {
      throw new TimestampUnavailableException(
          environment, TimestampUnavailableException.Reason.MALFORMED_RESPONSE);
    }
  }

  private static void checkStatus(TimestampEnvironment environment, TimeStampResp response) {
    int status;
    try {
      status = response.getStatus().getStatus().intValueExact();
    } catch (RuntimeException e) {
      throw new TimestampUnavailableException(
          environment, TimestampUnavailableException.Reason.MALFORMED_RESPONSE);
    }
    if (status == PKIStatus.GRANTED || status == PKIStatus.GRANTED_WITH_MODS) {
      return;
    }
    if (status == PKIStatus.WAITING) {
      throw new TimestampUnavailableException(
          environment, TimestampUnavailableException.Reason.TSA_UNAVAILABLE);
    }
    ASN1BitString failure = response.getStatus().getFailInfo();
    int bits = failure == null ? 0 : new PKIFailureInfo(failure).intValue();
    int transientFailures =
        PKIFailureInfo.systemFailure
            | PKIFailureInfo.timeNotAvailable
            | PKIFailureInfo.systemUnavail;
    if (status == PKIStatus.REJECTION && (bits & transientFailures) != 0) {
      throw new TimestampUnavailableException(
          environment, TimestampUnavailableException.Reason.TSA_UNAVAILABLE);
    }
    throw new TimestampRejectedException(
        environment, TimestampRejectedException.Reason.REJECTED_BY_TSA);
  }

  /**
   * Certificado do signatário: o que corresponde ao {@code SignerId} do token, entre os
   * certificados embutidos e as âncoras do ambiente. Sem ele não há como encadear.
   */
  private static X509CertificateHolder signerCertificate(
      TimestampEnvironment environment, TimeStampToken stamp, Set<TrustAnchor> trustAnchors) {
    List<X509CertificateHolder> candidates =
        new ArrayList<>(stamp.getCertificates().getMatches(null));
    trustAnchors.forEach(anchor -> {
      try {
        candidates.add(new X509CertificateHolder(anchor.getTrustedCert().getEncoded()));
      } catch (GeneralSecurityException | IOException e) {
        // âncora ilegível não é candidata
      }
    });
    return candidates.stream()
        .filter(holder -> stamp.getSID().match(holder))
        .findFirst()
        .orElseThrow(() -> new InvalidTimestampException(environment, Reason.UNTRUSTED_TSA));
  }

  private static void checkSignature(
      TimestampEnvironment environment, X509CertificateHolder signer, TimeStampToken stamp) {
    boolean valid;
    try {
      // Só com a chave pública: com o certificado, o Bouncy Castle também conferiria a validade, e
      // a validade tem conferência e motivo próprios.
      valid =
          stamp.isSignatureValid(
              new JcaSimpleSignerInfoVerifierBuilder()
                  .build(new JcaX509CertificateConverter().getCertificate(signer).getPublicKey()));
    } catch (Exception e) {
      valid = false;
    }
    if (!valid) {
      throw new InvalidTimestampException(environment, Reason.INVALID_SIGNATURE);
    }
  }

  private static X509Certificate toX509(
      TimestampEnvironment environment, X509CertificateHolder holder) {
    try {
      return new JcaX509CertificateConverter().getCertificate(holder);
    } catch (GeneralSecurityException e) {
      throw new InvalidTimestampException(environment, Reason.INVALID_TSA_CERTIFICATE);
    }
  }

  /**
   * O certificado do signatário precisa ser o referido no atributo assinado {@code
   * SigningCertificate} (v1 ou v2), ter só o uso estendido {@code timeStamping}, marcado crítico, e
   * estar dentro da validade no {@code genTime}.
   */
  private static void checkTsaCertificate(
      TimestampEnvironment environment,
      TimeStampToken stamp,
      X509CertificateHolder signer,
      X509Certificate certificate,
      Instant genTime) {
    if (!certificateMatchesSignedAttribute(stamp.getSignedAttributes(), signer)) {
      throw new InvalidTimestampException(environment, Reason.INVALID_TSA_CERTIFICATE);
    }
    Extension extendedKeyUsage = signer.getExtension(Extension.extendedKeyUsage);
    if (extendedKeyUsage == null || !extendedKeyUsage.isCritical()) {
      throw new InvalidTimestampException(environment, Reason.INVALID_TSA_CERTIFICATE);
    }
    KeyPurposeId[] purposes;
    try {
      purposes = ExtendedKeyUsage.getInstance(extendedKeyUsage.getParsedValue()).getUsages();
    } catch (RuntimeException e) {
      throw new InvalidTimestampException(environment, Reason.INVALID_TSA_CERTIFICATE);
    }
    if (purposes.length != 1 || !KeyPurposeId.id_kp_timeStamping.equals(purposes[0])) {
      throw new InvalidTimestampException(environment, Reason.INVALID_TSA_CERTIFICATE);
    }
    Date at = Date.from(genTime);
    if (at.before(certificate.getNotBefore()) || at.after(certificate.getNotAfter())) {
      throw new InvalidTimestampException(environment, Reason.INVALID_TSA_CERTIFICATE);
    }
  }

  private static boolean certificateMatchesSignedAttribute(
      @Nullable AttributeTable attributes, X509CertificateHolder signer) {
    if (attributes == null) {
      return false;
    }
    try {
      byte[] encoded = signer.getEncoded();
      Attribute v2 = attributes.get(PKCSObjectIdentifiers.id_aa_signingCertificateV2);
      if (v2 != null) {
        ESSCertIDv2 id =
            SigningCertificateV2.getInstance(v2.getAttrValues().getObjectAt(0)).getCerts()[0];
        String algorithm = digestName(id.getHashAlgorithm().getAlgorithm());
        return algorithm != null
            && MessageDigest.isEqual(
                MessageDigest.getInstance(algorithm).digest(encoded), id.getCertHash())
            && issuerSerialMatches(id.getIssuerSerial(), signer);
      }
      Attribute v1 = attributes.get(PKCSObjectIdentifiers.id_aa_signingCertificate);
      if (v1 != null) {
        ESSCertID id =
            SigningCertificate.getInstance(v1.getAttrValues().getObjectAt(0)).getCerts()[0];
        return MessageDigest.isEqual(
                MessageDigest.getInstance("SHA-1").digest(encoded), id.getCertHash())
            && issuerSerialMatches(id.getIssuerSerial(), signer);
      }
      return false;
    } catch (IOException | GeneralSecurityException | RuntimeException e) {
      return false;
    }
  }

  private static boolean issuerSerialMatches(
      @Nullable IssuerSerial issuerSerial, X509CertificateHolder signer) {
    if (issuerSerial == null) {
      return true;
    }
    if (!issuerSerial.getSerial().getValue().equals(signer.getSerialNumber())) {
      return false;
    }
    for (GeneralName name : issuerSerial.getIssuer().getNames()) {
      if (name.getTagNo() == GeneralName.directoryName
          && X500Name.getInstance(name.getName()).equals(signer.getIssuer())) {
        return true;
      }
    }
    return false;
  }

  private static @Nullable String digestName(ASN1ObjectIdentifier oid) {
    if (NISTObjectIdentifiers.id_sha256.equals(oid)) {
      return "SHA-256";
    }
    if (NISTObjectIdentifiers.id_sha384.equals(oid)) {
      return "SHA-384";
    }
    if (NISTObjectIdentifiers.id_sha512.equals(oid)) {
      return "SHA-512";
    }
    if (OIWObjectIdentifiers.idSHA1.equals(oid)) {
      return "SHA-1";
    }
    return null;
  }

  /**
   * Cadeia do certificado da TSA até uma âncora do ambiente, com os certificados embutidos no token
   * como intermediários e o instante de validação no {@code genTime}. Sem revogação.
   */
  private static void checkChain(
      TimestampEnvironment environment,
      TimeStampToken stamp,
      X509Certificate signer,
      Set<TrustAnchor> trustAnchors,
      Instant genTime) {
    try {
      List<X509Certificate> embedded = new ArrayList<>();
      JcaX509CertificateConverter converter = new JcaX509CertificateConverter();
      for (X509CertificateHolder holder : stamp.getCertificates().getMatches(null)) {
        embedded.add(converter.getCertificate(holder));
      }
      embedded.add(signer);
      X509CertSelector target = new X509CertSelector();
      target.setCertificate(signer);
      PKIXBuilderParameters parameters = new PKIXBuilderParameters(trustAnchors, target);
      parameters.setRevocationEnabled(false);
      parameters.setDate(Date.from(genTime));
      parameters.addCertStore(
          CertStore.getInstance("Collection", new CollectionCertStoreParameters(embedded)));
      CertPathBuilder.getInstance("PKIX").build(parameters);
    } catch (GeneralSecurityException | RuntimeException e) {
      throw new InvalidTimestampException(environment, Reason.UNTRUSTED_TSA);
    }
  }

  private static void checkMessageImprint(
      TimestampEnvironment environment, TimeStampTokenInfo info, Expected expected) {
    if (!expected.digestAlgorithm().equals(info.getMessageImprintAlgOID())
        || !MessageDigest.isEqual(expected.digest(), info.getMessageImprintDigest())) {
      throw new InvalidTimestampException(environment, Reason.MESSAGE_IMPRINT_MISMATCH);
    }
  }

  private static void checkNonce(
      TimestampEnvironment environment, TimeStampTokenInfo info, BigInteger nonce) {
    if (!nonce.equals(info.getNonce())) {
      throw new InvalidTimestampException(environment, Reason.NONCE_MISMATCH);
    }
  }

  private static void checkPolicy(
      TimestampEnvironment environment,
      TimeStampTokenInfo info,
      @Nullable ASN1ObjectIdentifier accepted) {
    if (accepted != null && !accepted.equals(info.getPolicy())) {
      throw new InvalidTimestampException(environment, Reason.POLICY_MISMATCH);
    }
  }
}
