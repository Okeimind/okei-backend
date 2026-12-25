package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A chave é aberta uma vez, na subida, e nada do que passou pela abertura sobra na memória. */
class KeyCustodyTest {

  @TempDir Path temp;

  @Test
  void theKmsIsCalledOnceAtStartupAndNeverPerSignature() throws Exception {
    try (SignerRig rig = new SignerRig(SealEnvironment.SANDBOX, temp).start()) {
      assertThat(rig.material.kms().unwraps).isEqualTo(1);
      SSLContext seal = SignerRig.clientContext(rig.sealClient());

      for (int i = 0; i < 3; i++) {
        assertSigned(SignerRig.exchange(rig.port(), seal, rig.message()));
      }

      assertThat(rig.material.kms().unwraps).isEqualTo(1);
    }
  }

  @Test
  void signaturesGoOnWhenTheKmsFailsAfterStartup() throws Exception {
    try (SignerRig rig = new SignerRig(SealEnvironment.SANDBOX, temp).start()) {
      rig.material.kms().fail(true);

      assertSigned(
          SignerRig.exchange(rig.port(), SignerRig.clientContext(rig.sealClient()), rig.message()));
    }
  }

  private static void assertSigned(byte[] response) {
    assertThat(SignResponseCodec.decode(response).result()).isEqualTo(SignResult.SIGNED);
  }

  @Test
  void theProcessDoesNotStartWhenTheKmsFails() {
    SignerRig rig = new SignerRig(SealEnvironment.SANDBOX, temp);
    rig.material.kms().fail(true);

    assertThatThrownBy(rig::open)
        .isInstanceOf(StartupRefusedException.class)
        .hasMessage("Refusing to start: the KMS did not unwrap the PFX data key")
        .hasNoCause();
  }

  @Test
  void aKmsAnswerOfAnotherLengthIsRefusedAndZeroed() {
    SignerRig rig = new SignerRig(SealEnvironment.SANDBOX, temp);
    byte[] answer = new byte[16];
    Arrays.fill(answer, (byte) 7);

    assertThatThrownBy(() -> rig.open((wrapped, context) -> answer, rig.log, SealKey::fromPkcs12))
        .isInstanceOf(StartupRefusedException.class);
    assertThat(answer).containsOnly(0);
  }

  @Test
  void theDataKeyThePkcs12AndThePasswordAreZeroedAfterTheOpening() {
    SignerRig rig = new SignerRig(SealEnvironment.SANDBOX, temp);
    byte[][] content = new byte[1][];
    char[][] password = new char[1][];

    rig.open(
            rig.material.kms(),
            rig.log,
            (bytes, offset, length, chars) -> {
              // Controle: na abertura os arrays têm os valores de verdade.
              assertThat(Arrays.copyOfRange(bytes, offset, offset + length))
                  .isEqualTo(rig.material.pkcs12());
              assertThat(chars).isEqualTo(rig.material.password());
              content[0] = bytes;
              password[0] = chars;
              return SealKey.fromPkcs12(bytes, offset, length, chars);
            })
        .close();

    assertThat(rig.material.kms().lastUnwrapped).hasSize(32).containsOnly(0);
    assertThat(content[0]).containsOnly(0);
    assertThat(password[0]).isNotEmpty().containsOnly('\0');
  }

  @Test
  void theArraysAreZeroedAlsoWhenTheOpeningFails() {
    SignerRig rig = new SignerRig(SealEnvironment.SANDBOX, temp);
    byte[][] content = new byte[1][];
    char[][] password = new char[1][];

    assertThatThrownBy(() ->
            rig.open(
                rig.material.kms(),
                rig.log,
                (bytes, offset, length, chars) -> {
                  content[0] = bytes;
                  password[0] = chars;
                  throw new IllegalStateException(new String(chars));
                }))
        .isInstanceOf(StartupRefusedException.class)
        .hasNoCause();

    assertThat(rig.material.kms().lastUnwrapped).containsOnly(0);
    assertThat(content[0]).containsOnly(0);
    assertThat(password[0]).containsOnly('\0');
  }

  /** Métodos públicos que devolvem bytes, por literal. Nenhum deles tem material de chave. */
  private static final List<String> PUBLIC_BYTE_METHODS =
      List.of(
          // A chave de dados, dentro do pacote de quem a pediu à porta.
          "DataKey.getEncoded",
          "DataKeyWrapper.wrapDataKey",
          "DigestSigner.sign",
          "DigestSigning.sign",
          "LocalPfxKeyAdapter.unwrapDataKey",
          "LocalPfxKeyAdapter.wrapDataKey",
          "PfxKeyPort.unwrapDataKey",
          "PfxPackage.build",
          "SignatureLogEntry.canonicalBytes");

  @Test
  void noPublicMethodReturnsTheKeyTheKeyStoreOrItsBytes() throws Exception {
    List<String> bytes = new ArrayList<>();
    List<String> keys = new ArrayList<>();
    for (Class<?> type : moduleClasses()) {
      for (Method method : type.getDeclaredMethods()) {
        if (!Modifier.isPublic(method.getModifiers()) || method.isSynthetic()) {
          continue;
        }
        String name = type.getSimpleName() + "." + method.getName();
        Class<?> returned = method.getReturnType();
        if (returned == byte[].class) {
          bytes.add(name);
        }
        if (Key.class.isAssignableFrom(returned)
            || KeyStore.class.isAssignableFrom(returned)
            || returned == KeyPair.class) {
          keys.add(name);
        }
      }
    }

    assertThat(keys).isEmpty();
    assertThat(Modifier.isPublic(SealKey.class.getModifiers())).isFalse();
    assertThat(bytes).containsExactlyInAnyOrderElementsOf(PUBLIC_BYTE_METHODS);
  }

  @Test
  void toStringShowsNothing() throws Exception {
    SealMaterial material = SealMaterial.of(SealEnvironment.SANDBOX, SignerRig.devtoolsSeal());
    SealKey key =
        SealKey.fromPkcs12(material.pkcs12(), 0, material.pkcs12().length, material.password());

    assertThat(key).hasToString("SealKey[redacted]");
    assertThat(new DataKey(new byte[32])).hasToString("DataKey[redacted]");
  }

  private static List<Class<?>> moduleClasses() throws Exception {
    Path root = Path.of(System.getProperty("okei.output-directory"));
    List<Class<?>> classes = new ArrayList<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
        String name = root.relativize(file).toString();
        if (!name.endsWith("package-info.class")) {
          classes.add(Class.forName(name.substring(0, name.length() - 6).replace('/', '.')));
        }
      }
    }
    assertThat(classes).contains(SealKey.class, SealSigner.class);
    return classes;
  }
}
