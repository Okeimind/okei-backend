package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.devtools.IssuedCertificate;
import java.io.IOException;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.bouncycastle.asn1.ASN1Boolean;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.ASN1GeneralizedTime;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERNull;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.DERSet;
import org.bouncycastle.asn1.DERUTF8String;
import org.bouncycastle.asn1.cmp.PKIFailureInfo;
import org.bouncycastle.asn1.cmp.PKIFreeText;
import org.bouncycastle.asn1.cmp.PKIStatus;
import org.bouncycastle.asn1.cmp.PKIStatusInfo;
import org.bouncycastle.asn1.cms.Attribute;
import org.bouncycastle.asn1.cms.AttributeTable;
import org.bouncycastle.asn1.cms.CMSAttributes;
import org.bouncycastle.asn1.cms.ContentInfo;
import org.bouncycastle.asn1.ess.ESSCertIDv2;
import org.bouncycastle.asn1.ess.SigningCertificateV2;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.tsp.MessageImprint;
import org.bouncycastle.asn1.tsp.TSTInfo;
import org.bouncycastle.asn1.tsp.TimeStampResp;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.cert.jcajce.JcaCertStore;
import org.bouncycastle.cms.CMSAttributeTableGenerator;
import org.bouncycastle.cms.CMSProcessableByteArray;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.cms.CMSSignedDataGenerator;
import org.bouncycastle.cms.DefaultSignedAttributeTableGenerator;
import org.bouncycastle.cms.SignerInformation;
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoGeneratorBuilder;
import org.bouncycastle.tsp.TimeStampRequest;
import org.jspecify.annotations.Nullable;

/**
 * Monta respostas RFC 3161 com controle total sobre cada campo, para a TSA-espiã. Monta o CMS à
 * mão, sem o {@code TimeStampTokenGenerator} do Bouncy Castle, que recusa signatário sem o uso
 * estendido {@code timeStamping} crítico: os testes precisam justamente desses carimbos.
 */
final class TokenMinter {

  static final String POLICY = "2.999.1.1";

  private static final SecureRandom RANDOM = new SecureRandom();

  private TokenMinter() {}

  /** Certificado e chave que assinam o carimbo, com a cadeia embutida no token. */
  record Signer(IssuedCertificate certificate, List<X509Certificate> chain) {}

  /** Campos do {@code TSTInfo}. {@code nonce} nulo deixa o carimbo sem nonce. */
  record Fields(
      ASN1ObjectIdentifier digestAlgorithm,
      byte[] digest,
      @Nullable BigInteger nonce,
      Instant genTime,
      String policy) {

    /** Os campos que ecoam o pedido, com o instante dado. */
    static Fields echo(TimeStampRequest request, Instant genTime) {
      return new Fields(
          request.getMessageImprintAlgOID(),
          request.getMessageImprintDigest(),
          request.getNonce(),
          genTime,
          POLICY);
    }

    Fields withNonce(@Nullable BigInteger value) {
      return new Fields(digestAlgorithm, digest, value, genTime, policy);
    }

    Fields withDigest(ASN1ObjectIdentifier algorithm, byte[] value) {
      return new Fields(algorithm, value, nonce, genTime, policy);
    }

    Fields withGenTime(Instant value) {
      return new Fields(digestAlgorithm, digest, nonce, value, policy);
    }

    Fields withPolicy(String value) {
      return new Fields(digestAlgorithm, digest, nonce, genTime, value);
    }
  }

  /** Resposta {@code granted} com um token assinado. */
  static byte[] granted(Signer signer, Fields fields) {
    return response(new PKIStatusInfo(PKIStatus.granted), token(signer, fields));
  }

  /** Resposta {@code granted} que ecoa o pedido. */
  static byte[] granted(Signer signer, TimeStampRequest request, Instant genTime) {
    return granted(signer, Fields.echo(request, genTime));
  }

  /** Resposta sem token, com o estado, os bits de falha e o texto dados. */
  static byte[] status(int status, int failInfo, @Nullable String text) {
    PKIFreeText freeText = text == null ? null : new PKIFreeText(new DERUTF8String(text));
    PKIStatusInfo info =
        failInfo == 0
            ? new PKIStatusInfo(PKIStatus.getInstance(new ASN1Integer(status)), freeText)
            : new PKIStatusInfo(
                PKIStatus.getInstance(new ASN1Integer(status)), freeText, failInfoBits(failInfo));
    return response(info, null);
  }

  /** Resposta {@code granted} sem token. */
  static byte[] grantedWithoutToken() {
    return response(new PKIStatusInfo(PKIStatus.granted), null);
  }

  /** Mesma resposta com um byte da assinatura do token trocado. */
  static byte[] withSignatureByteFlipped(byte[] responseBytes) {
    TimeStampResp response = TimeStampResp.getInstance(responseBytes);
    try {
      CMSSignedData signed = new CMSSignedData(response.getTimeStampToken());
      SignerInformation signer = signed.getSignerInfos().getSigners().iterator().next();
      byte[] signature = signer.getSignature();
      byte[] encoded = responseBytes.clone();
      int at = indexOf(encoded, signature);
      encoded[at + signature.length / 2] ^= 0x01;
      return encoded;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** Mesma resposta com os certificados embutidos trocados pelos dados. */
  static byte[] withCertificates(byte[] responseBytes, List<X509Certificate> certificates) {
    TimeStampResp response = TimeStampResp.getInstance(responseBytes);
    try {
      CMSSignedData signed = new CMSSignedData(response.getTimeStampToken());
      CMSSignedData replaced =
          CMSSignedData.replaceCertificatesAndCRLs(
              signed, new JcaCertStore(certificates), null, null);
      return response(response.getStatus(), replaced.toASN1Structure());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static AlgorithmIdentifier algorithm(ASN1ObjectIdentifier oid) {
    return new AlgorithmIdentifier(oid, DERNull.INSTANCE);
  }

  private static ContentInfo token(Signer signer, Fields fields) {
    try {
      TSTInfo info =
          new TSTInfo(
              new ASN1ObjectIdentifier(fields.policy()),
              new MessageImprint(algorithm(fields.digestAlgorithm()), fields.digest()),
              new ASN1Integer(new BigInteger(127, RANDOM).add(BigInteger.ONE)),
              new ASN1GeneralizedTime(Date.from(fields.genTime())),
              null,
              ASN1Boolean.FALSE,
              fields.nonce() == null ? null : new ASN1Integer(fields.nonce()),
              null,
              null);
      X509Certificate certificate = signer.certificate().certificate();
      ESSCertIDv2 certId =
          new ESSCertIDv2(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
      AttributeTable extra =
          new AttributeTable(
              new Attribute(
                  PKCSObjectIdentifiers.id_aa_signingCertificateV2,
                  new DERSet(new SigningCertificateV2(certId))));
      DefaultSignedAttributeTableGenerator defaults =
          new DefaultSignedAttributeTableGenerator(extra);
      // Sem signingTime: o Bouncy Castle confere que ele bate com o genTime.
      CMSAttributeTableGenerator withoutSigningTime =
          parameters -> defaults.getAttributes(parameters).remove(CMSAttributes.signingTime);
      CMSSignedDataGenerator generator = new CMSSignedDataGenerator();
      generator.addSignerInfoGenerator(
          new JcaSimpleSignerInfoGeneratorBuilder()
              .setSignedAttributeGenerator(withoutSigningTime)
              .build("SHA256withRSA", signer.certificate().privateKey(), certificate));
      generator.addCertificates(new JcaCertStore(signer.chain()));
      CMSSignedData signed =
          generator.generate(
              new CMSProcessableByteArray(
                  PKCSObjectIdentifiers.id_ct_TSTInfo, info.getEncoded(ASN1Encoding.DER)),
              true);
      return signed.toASN1Structure();
    } catch (Exception e) {
      throw new IllegalStateException("could not mint the time-stamp token", e);
    }
  }

  private static byte[] response(PKIStatusInfo status, @Nullable ContentInfo token) {
    try {
      return new TimeStampResp(status, token).getEncoded(ASN1Encoding.DER);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static PKIFailureInfo failInfoBits(int bits) {
    return new PKIFailureInfo(bits);
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i <= haystack.length - needle.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    throw new IllegalArgumentException("signature not found");
  }

  /** Sequência DER vazia, que não é um TimeStampResp. */
  static byte[] notATimestampResponse() {
    try {
      return new DERSequence(new DERBitString(new byte[] {1, 2, 3})).getEncoded(ASN1Encoding.DER);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
