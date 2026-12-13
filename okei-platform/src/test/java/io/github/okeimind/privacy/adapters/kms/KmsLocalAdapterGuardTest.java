package io.github.okeimind.privacy.adapters.kms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.privacy.GeneratedDataKey;
import io.github.okeimind.privacy.KmsException;
import io.github.okeimind.privacy.KmsPort;
import io.github.okeimind.privacy.TestMasterKeys;
import io.github.okeimind.privacy.TestMasterKeys.MasterKey;
import io.github.okeimind.shared.LocalAdapter;
import io.github.okeimind.shared.SharedConfiguration;
import io.github.okeimind.shared.TestEnvironments;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.Key;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Chave mestra do KMS local: o adaptador recusa subir com o arquivo fora de {@code
 * .okei-local/kms/master.key}, ausente, com tamanho diferente de 32 bytes ou com permissão além do
 * dono, cada caso com o controle que sobe. A chave nasce em código a cada execução, num diretório
 * temporário.
 */
class KmsLocalAdapterGuardTest {

  private static final byte[] CONTEXT = "okei-kek-v1".getBytes(StandardCharsets.US_ASCII);

  @TempDir Path directory;

  @Test
  void ownerOnlyFileOf32BytesStartsAndWrapsTheDataKey() {
    MasterKey master = TestMasterKeys.write(directory);
    LocalKmsAdapter kms = master.kms();

    GeneratedDataKey dataKey = kms.generateDataKey(CONTEXT);

    assertThat(dataKey.plaintext()).hasSize(32);
    assertThat(dataKey.wrapped()).hasSize(60);
    assertThat(kms.unwrapDataKey(dataKey.wrapped(), CONTEXT)).isEqualTo(dataKey.plaintext());
  }

  @Test
  void readOnlyFileForTheOwnerAlsoStarts() throws Exception {
    MasterKey master = TestMasterKeys.write(directory);
    Files.setPosixFilePermissions(master.file(), PosixFilePermissions.fromString("r--------"));

    assertThat(master.kms()).isNotNull();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"rw-r-----", "rw----r--", "rw-r--r--", "rw-rw----", "rw-rw-rw-", "rwx--x---"})
  void fileWithPermissionBeyondTheOwnerRefusesToStart(String permissions) throws Exception {
    MasterKey master = TestMasterKeys.write(directory);
    Files.setPosixFilePermissions(master.file(), PosixFilePermissions.fromString(permissions));

    assertRefused(master, "the master key file allows access beyond the owner");
  }

  @ParameterizedTest
  @ValueSource(strings = {"rwxr-x---", "rwx--x--x", "rwxr-xr-x"})
  void directoryWithPermissionBeyondTheOwnerRefusesToStart(String permissions) throws Exception {
    MasterKey master = TestMasterKeys.write(directory);
    Files.setPosixFilePermissions(
        master.file().getParent(), PosixFilePermissions.fromString(permissions));

    assertRefused(master, "the .okei-local/kms directory allows access beyond the owner");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 16, 31, 33, 64})
  void fileWithAnotherSizeRefusesToStart(int size) {
    MasterKey master = TestMasterKeys.write(directory, TestMasterKeys.randomBytes(size));

    assertRefused(master, "the master key file must have exactly 32 bytes");
  }

  @Test
  void missingFileRefusesToStart() {
    Path missing = directory.resolve(".okei-local/kms/master.key");

    assertThatThrownBy(() -> LocalKmsAdapter.fromFile(missing))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            "okei.kms.local.master-key-file: the master key file is missing or is not a regular file");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "kms/master.key",
        ".okei-local/master.key",
        ".okei-local/kms/other.key",
        "master.key",
        "okei-local/kms/master.key"
      })
  void fileOutsideTheLocalKmsDirectoryRefusesToStart(String relative) throws Exception {
    MasterKey valid = TestMasterKeys.write(directory);
    Path outside = directory.resolve(relative);
    Files.createDirectories(outside.getParent());
    if (!Files.exists(outside)) {
      Files.write(outside, valid.bytes());
      Files.setPosixFilePermissions(outside, PosixFilePermissions.fromString("rw-------"));
    }

    assertThatThrownBy(() -> LocalKmsAdapter.fromFile(outside))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            "okei.kms.local.master-key-file: the master key must be at .okei-local/kms/master.key");
  }

  @Test
  void symbolicLinkToAValidKeyRefusesToStart() throws Exception {
    MasterKey elsewhere = TestMasterKeys.write(directory.resolve("elsewhere"));
    Path kms = Files.createDirectories(directory.resolve("app/.okei-local/kms"));
    Files.setPosixFilePermissions(kms, PosixFilePermissions.fromString("rwx------"));
    Path link = Files.createSymbolicLink(kms.resolve("master.key"), elsewhere.file());

    assertThatThrownBy(() -> LocalKmsAdapter.fromFile(link))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("missing or is not a regular file");
  }

  @Test
  void anotherMasterKeyDoesNotOpenTheDataKeyAndTheContextIsBound() {
    LocalKmsAdapter kms = TestMasterKeys.write(directory.resolve("a")).kms();
    LocalKmsAdapter other = TestMasterKeys.write(directory.resolve("b")).kms();
    GeneratedDataKey dataKey = kms.generateDataKey(CONTEXT);

    assertThatThrownBy(() -> other.unwrapDataKey(dataKey.wrapped(), CONTEXT))
        .isInstanceOf(KmsException.class)
        .hasMessage("data key unwrap failed");
    assertThatThrownBy(() ->
            kms.unwrapDataKey(dataKey.wrapped(), "okei-kek-v2".getBytes(StandardCharsets.US_ASCII)))
        .isInstanceOf(KmsException.class);
  }

  @Test
  void noMethodReturnsTheMasterKeyAndNothingShowsItsBytes() {
    MasterKey master = TestMasterKeys.write(directory);
    LocalKmsAdapter kms = master.kms();
    GeneratedDataKey dataKey = kms.generateDataKey(CONTEXT);

    for (Method method : LocalKmsAdapter.class.getDeclaredMethods()) {
      if (Modifier.isPublic(method.getModifiers())) {
        assertThat(Key.class.isAssignableFrom(method.getReturnType()))
            .as(method.getName())
            .isFalse();
      }
    }
    assertThat(List.of(kms.toString(), dataKey.toString()))
        .allSatisfy(text ->
            assertThat(text)
                .doesNotContain(encodings(master.bytes()))
                .doesNotContain(encodings(dataKey.plaintext())));
    assertThatThrownBy(() -> kms.unwrapDataKey(TestMasterKeys.randomBytes(60), CONTEXT))
        .satisfies(
            error -> assertThat(String.valueOf(error)).doesNotContain(encodings(master.bytes())));
    dataKey.destroy();
    assertThat(dataKey.plaintext()).containsOnly(0);
  }

  // Bean só no modo local e só nos perfis que usam o keystore

  @Test
  void theAdapterIsALocalAdapterOnlyInTheLocalModeWithARoleThatUsesTheKeystore() {
    MasterKey master = TestMasterKeys.write(directory);
    assertThat(LocalKmsAdapter.class.isAnnotationPresent(LocalAdapter.class)).isTrue();
    ApplicationContextRunner runner =
        new ApplicationContextRunner()
            .withUserConfiguration(SharedConfiguration.class)
            .withConfiguration(AutoConfigurations.of(LocalKmsAutoConfiguration.class))
            .withPropertyValues(
                LocalKmsAdapter.PROPERTY
                    + "="
                    + directory.resolve("absent/.okei-local/kms/master.key")
                    + ","
                    + master.file());

    for (String role : List.of("api", "worker", "seal")) {
      runner
          .withInitializer(context -> context.getEnvironment().setActiveProfiles(role, "test"))
          .withPropertyValues("okei.environment=test")
          .run(context -> {
            assertThat(context).hasSingleBean(KmsPort.class);
            assertThat(context.getBeanNamesForAnnotation(LocalAdapter.class))
                .containsExactly("localKmsAdapter");
          });
    }
    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("validator", "test"))
        .withPropertyValues("okei.environment=test")
        .run(context -> assertThat(context).doesNotHaveBean(KmsPort.class));
    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("api"))
        .withPropertyValues(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .run(context -> assertThat(context).doesNotHaveBean(KmsPort.class));
  }

  @Test
  void inTheLocalModeAMissingMasterKeyRefusesToStart() {
    new ApplicationContextRunner()
        .withUserConfiguration(SharedConfiguration.class)
        .withConfiguration(AutoConfigurations.of(LocalKmsAutoConfiguration.class))
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("worker", "local"))
        .withPropertyValues(
            "okei.environment=local",
            LocalKmsAdapter.PROPERTY + "=" + directory.resolve(".okei-local/kms/master.key"))
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("the master key file is missing"));
  }

  // Apoio

  private static void assertRefused(MasterKey master, String reason) {
    assertThatThrownBy(master::kms)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("okei.kms.local.master-key-file: " + reason)
        .satisfies(
            error -> assertThat(String.valueOf(error)).doesNotContain(encodings(master.bytes())));
  }

  /**
   * Formas em que os bytes poderiam aparecer num texto: hexadecimal, Base64 e a lista do Arrays.
   */
  static String[] encodings(byte[] bytes) {
    if (bytes.length == 0) {
      return new String[] {"\u0000never"};
    }
    return new String[] {
      HexFormat.of().formatHex(bytes),
      HexFormat.of().withUpperCase().formatHex(bytes),
      Base64.getEncoder().encodeToString(bytes),
      Arrays.toString(bytes)
    };
  }
}
