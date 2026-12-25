package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.math.BigInteger;
import java.util.Date;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Algoritmos de assinatura e tamanhos de chave, em certificados emitidos de verdade. */
class CertificateStrengthTest {

  private static TestCa ca;

  @BeforeAll
  static void issueCa() {
    ca = TestCa.root("AC TESTE", TestCa.Marker.NONE);
  }

  @ParameterizedTest
  @CsvSource({
    "SHA256withRSA, true",
    "SHA384withRSA, true",
    "SHA512withRSA, true",
    "SHA256withRSAandMGF1, true",
    "SHA1withRSA, false",
    "SHA1withRSAandMGF1, false",
    "MD5withRSA, false"
  })
  void onlySha2SignaturesPass(String algorithm, boolean accepted) {
    var certificate =
        ca.issue(TestCa.Leaf.seal(TestCa.Marker.NONE).signedWith(algorithm)).certificate();

    assertThat(CertificateStrength.hasStrongSignature(certificate)).isEqualTo(accepted);
  }

  /** Sem parâmetros o hash do PSS seria o SHA-1 do padrão. A assinatura aqui nem é verdadeira. */
  @Test
  void pssWithoutParametersIsRefused() throws Exception {
    X500Name name = new X500Name("CN=PSS TESTE");
    ContentSigner withoutParameters =
        new ContentSigner() {
          @Override
          public AlgorithmIdentifier getAlgorithmIdentifier() {
            return new AlgorithmIdentifier(PKCSObjectIdentifiers.id_RSASSA_PSS);
          }

          @Override
          public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
          }

          @Override
          public byte[] getSignature() {
            return new byte[256];
          }
        };
    var certificate =
        new JcaX509CertificateConverter()
            .getCertificate(
                new JcaX509v3CertificateBuilder(
                        name,
                        BigInteger.ONE,
                        Date.from(TestCa.NOT_BEFORE),
                        Date.from(TestCa.NOT_AFTER),
                        name,
                        ca.certificate().getPublicKey())
                    .build(withoutParameters));

    assertThat(certificate.getSigAlgParams()).isNull();
    assertThat(CertificateStrength.hasStrongSignature(certificate)).isFalse();
  }

  @Test
  void rsaKeysHaveAtLeast2048Bits() {
    TestCa.Leaf leaf = TestCa.Leaf.seal(TestCa.Marker.NONE);

    assertThat(CertificateStrength.hasStrongRsaKey(ca.issue(leaf).certificate())).isTrue();
    assertThat(CertificateStrength.hasStrongRsaKey(ca.issue(leaf.withKeyBits(2040)).certificate()))
        .isFalse();
  }
}
