package io.github.okeimind.devtools;

import java.io.IOException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.cmp.PKIFailureInfo;
import org.bouncycastle.asn1.cmp.PKIStatus;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.cert.jcajce.JcaCertStore;
import org.bouncycastle.cms.SignerInfoGenerator;
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoGeneratorBuilder;
import org.bouncycastle.operator.DigestCalculator;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.bouncycastle.tsp.TSPAlgorithms;
import org.bouncycastle.tsp.TSPException;
import org.bouncycastle.tsp.TimeStampRequest;
import org.bouncycastle.tsp.TimeStampResponseGenerator;
import org.bouncycastle.tsp.TimeStampTokenGenerator;

/**
 * TSA RFC 3161 de teste. Recebe um {@code TimeStampReq} em DER e devolve um {@code TimeStampResp}
 * em DER, assinado com o certificado de TSA de teste.
 *
 * <p>A hora do carimbo vem do relógio injetado. Aceita SHA-256, SHA-384 e SHA-512 no message
 * imprint. Pedido malformado ou com algoritmo fora da lista recebe uma resposta de rejeição.
 */
public final class DevTsa {

  /** Política do carimbo, sob o arco {@code 2.999} reservado para exemplos. */
  public static final String POLICY_OID = "2.999.1.1";

  private static final Set<ASN1ObjectIdentifier> ACCEPTED_DIGESTS =
      Set.of(TSPAlgorithms.SHA256, TSPAlgorithms.SHA384, TSPAlgorithms.SHA512);

  private final Clock clock;
  private final TimeStampResponseGenerator responseGenerator;
  private final SecureRandom random = new SecureRandom();

  /**
   * @param tsa certificado e chave da TSA
   * @param chain certificados que acompanham o carimbo quando o pedido traz {@code certReq}, a
   *     começar pelo da TSA
   * @param clock fonte da hora do carimbo
   */
  public DevTsa(IssuedCertificate tsa, List<X509Certificate> chain, Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
    try {
      DigestCalculator certIdDigest =
          new JcaDigestCalculatorProviderBuilder()
              .build()
              .get(new AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256));
      SignerInfoGenerator signer =
          new JcaSimpleSignerInfoGeneratorBuilder()
              .build(TestPkiGenerator.SIGNATURE_ALGORITHM, tsa.privateKey(), tsa.certificate());
      TimeStampTokenGenerator tokenGenerator =
          new TimeStampTokenGenerator(signer, certIdDigest, new ASN1ObjectIdentifier(POLICY_OID));
      tokenGenerator.addCertificates(new JcaCertStore(chain));
      this.responseGenerator = new TimeStampResponseGenerator(tokenGenerator, ACCEPTED_DIGESTS);
    } catch (OperatorCreationException | GeneralSecurityException | TSPException e) {
      throw new IllegalStateException("Could not set up the test TSA", e);
    }
  }

  /**
   * Carimba o pedido. Nunca lança exceção por pedido inválido: devolve uma rejeição.
   *
   * <p>Um pedido por vez: o gerador do Bouncy Castle guarda o assinador e não é seguro entre
   * threads, e o {@code DevPkiHttpServer} atende cada pedido numa thread. Sem a trava, respostas
   * simultâneas saíam com a assinatura corrompida.
   */
  public synchronized byte[] respond(byte[] requestDer) {
    try {
      TimeStampRequest request;
      try {
        request = new TimeStampRequest(requestDer);
      } catch (IOException | IllegalArgumentException e) {
        return responseGenerator
            .generateFailResponse(
                PKIStatus.REJECTION, PKIFailureInfo.badDataFormat, "malformed request")
            .getEncoded();
      }
      BigInteger serial = new BigInteger(127, random).add(BigInteger.ONE);
      return responseGenerator.generate(request, serial, Date.from(clock.instant())).getEncoded();
    } catch (TSPException | IOException e) {
      throw new IllegalStateException("Could not build the time-stamp response", e);
    }
  }
}
