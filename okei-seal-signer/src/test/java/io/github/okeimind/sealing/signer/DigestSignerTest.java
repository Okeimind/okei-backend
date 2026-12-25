package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.sealing.protocol.SealAlgorithm;
import java.security.Signature;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** O assinante recebe só o digest e dá a mesma assinatura que SHA256withRSA sobre os dados. */
class DigestSignerTest {

  private static TestCa.Issued seal;
  private static DigestSigner signer;

  @BeforeAll
  static void openPkcs12() throws Exception {
    seal = SignerRig.devtoolsSeal();
    char[] password = TestCa.newPassword();
    byte[] pkcs12 = seal.pkcs12(password);
    signer = new DigestSigner(SealKey.fromPkcs12(pkcs12, 0, pkcs12.length, password));
  }

  @Test
  void signatureOfTheDigestVerifiesOverTheSourceData() throws Exception {
    byte[] signature = signer.sign(SealAlgorithm.RSA_PKCS1_SHA256, SignerRig.digest());

    Signature verifier = Signature.getInstance("SHA256withRSA");
    verifier.initVerify(seal.certificate().getPublicKey());
    verifier.update(SignerRig.SOURCE);
    assertThat(verifier.verify(signature)).isTrue();
  }

  @Test
  void signatureEqualsTheOneOfThePrivateKeyOverTheSourceData() throws Exception {
    Signature direct = Signature.getInstance("SHA256withRSA");
    direct.initSign(seal.keys().getPrivate());
    direct.update(SignerRig.SOURCE);

    assertThat(signer.sign(SealAlgorithm.RSA_PKCS1_SHA256, SignerRig.digest()))
        .isEqualTo(direct.sign());
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 31, 33, 51})
  void digestOfAnotherLengthIsRefused(int length) {
    assertThatThrownBy(() -> signer.sign(SealAlgorithm.RSA_PKCS1_SHA256, new byte[length]))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
