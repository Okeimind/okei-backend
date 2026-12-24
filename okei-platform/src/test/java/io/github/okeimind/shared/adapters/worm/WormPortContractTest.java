package io.github.okeimind.shared.adapters.worm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.github.okeimind.shared.InvalidWormKeyException;
import io.github.okeimind.shared.LocalAdapter;
import io.github.okeimind.shared.SharedConfiguration;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.WormBucketLock;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormLockMode;
import io.github.okeimind.shared.WormObjectExistsException;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.WormRetention;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Contrato da {@link WormPort}, que roda contra o adaptador local, contra um duplo de teste que
 * acrescenta versões e contra o adaptador do provedor sobre o servidor S3 simulado. Depois do
 * contrato, o que só o adaptador local tem: a queda no meio da gravação, outra instância sobre o
 * mesmo diretório, arquivos só para leitura, a assinatura pública sem método de apagar, de mudar
 * retenção nem de configurar, e o bean só no modo local.
 */
class WormPortContractTest {

  private static final byte[] FIRST = "primeiro".getBytes(StandardCharsets.UTF_8);
  private static final byte[] SECOND = "segundo".getBytes(StandardCharsets.UTF_8);

  /** Métodos que a porta e o adaptador podem ter, além dos de {@link Object}. Lista fixa. */
  private static final Set<String> PUBLIC_METHODS =
      Set.of(
          "putIfAbsent", "read", "list", "versions", "retention", "bucketLock", "requireValidKey");

  /**
   * As duas consultas só de leitura: a retenção de uma versão e o bloqueio do bucket de um
   * ambiente. Os nomes casam com o padrão proibido e ficam fora da varredura dele; o tipo de
   * retorno de cada uma é fixo aqui.
   */
  private static final Map<String, Class<?>> QUERY_METHODS =
      Map.of("retention", Optional.class, "bucketLock", WormBucketLock.class);

  /** Nome de método que apagaria, sobrescreveria, mudaria retenção ou configuraria o bucket. */
  private static final Pattern FORBIDDEN_METHOD =
      Pattern.compile(
          "(?i).*(delete|remove|purge|erase|overwrite|replace|retention|retain|lock|hold|expire"
              + "|lifecycle|configure|config|policy|^put$|^write$|update|truncate|clear).*");

  abstract static class Contract {

    abstract WormPort worm();

    @Test
    void writesOnceAndReturnsTheVersionThatReadsBack() {
      String version = worm().putIfAbsent("tombstones/production/a1", FIRST);

      assertThat(version).isNotBlank();
      assertThat(worm().read("tombstones/production/a1", version)).hasValue(FIRST);
      assertThat(worm().versions("tombstones/production/a1")).containsExactly(version);
    }

    @Test
    void secondWriteIsRefusedAndTheFirstContentStays() {
      String version = worm().putIfAbsent("tombstones/production/a1", FIRST);

      assertThatThrownBy(() -> worm().putIfAbsent("tombstones/production/a1", SECOND))
          .isInstanceOf(WormObjectExistsException.class)
          .hasMessageNotContaining("a1")
          .hasMessageNotContaining("segundo");
      assertThat(worm().read("tombstones/production/a1", version)).hasValue(FIRST);
      assertThat(worm().versions("tombstones/production/a1")).containsExactly(version);
    }

    @Test
    void missingKeyOrVersionReadsAsEmpty() {
      String version = worm().putIfAbsent("checkpoints/test/00000000000000000001", FIRST);

      assertThat(worm().read("checkpoints/test/00000000000000000002", version)).isEmpty();
      assertThat(worm().read("checkpoints/test/00000000000000000001", "99")).isEmpty();
      assertThat(worm().versions("checkpoints/test/00000000000000000002")).isEmpty();
    }

    @Test
    void listsByPrefixInOrder() {
      worm().putIfAbsent("tombstones/sandbox/b", FIRST);
      worm().putIfAbsent("tombstones/production/b", FIRST);
      worm().putIfAbsent("tombstones/production/a", FIRST);
      worm().putIfAbsent("checkpoints/production/1", FIRST);

      assertThat(worm().list("tombstones/production/"))
          .containsExactly("tombstones/production/a", "tombstones/production/b");
      assertThat(worm().list("tombstones/"))
          .containsExactly(
              "tombstones/production/a", "tombstones/production/b", "tombstones/sandbox/b");
      assertThat(worm().list(""))
          .containsExactly(
              "checkpoints/production/1",
              "tombstones/production/a",
              "tombstones/production/b",
              "tombstones/sandbox/b");
      assertThat(worm().list("nothing/")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
          "",
          "/tombstones/a",
          "tombstones/a/",
          "tombstones//a",
          "Tombstones/a",
          "tombstones/A",
          "tombstones/../a",
          "..",
          "tombstones/..",
          "a..b",
          ".incoming/a",
          "tombstones/.hidden",
          "tombstones/a b",
          "tombstones\\a",
          "_a",
          "tombstones/á"
        })
    void invalidKeysAreRefusedByEveryOperation(String key) {
      assertThatThrownBy(() -> WormPort.requireValidKey(key))
          .isInstanceOf(InvalidWormKeyException.class);
      assertThatThrownBy(() -> worm().putIfAbsent(key, FIRST))
          .isInstanceOf(InvalidWormKeyException.class);
      assertThatThrownBy(() -> worm().read(key, "1")).isInstanceOf(InvalidWormKeyException.class);
      assertThatThrownBy(() -> worm().versions(key)).isInstanceOf(InvalidWormKeyException.class);
    }

    @Test
    void validKeysAndTheLengthLimit() {
      WormPort.requireValidKey("tombstones/production/0f1e2d3c-0000-4000-8000-000000000001");
      WormPort.requireValidKey("checkpoints/sandbox/00000000000000000042");
      WormPort.requireValidKey("a/b.c_d-e");
      WormPort.requireValidKey("a".repeat(WormPort.MAX_KEY_LENGTH));
      assertThatThrownBy(() -> WormPort.requireValidKey("a".repeat(WormPort.MAX_KEY_LENGTH + 1)))
          .isInstanceOf(InvalidWormKeyException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/tombstones", "../", "tombstones/../x"})
    void invalidPrefixesAreRefused(String prefix) {
      assertThatThrownBy(() -> worm().list(prefix)).isInstanceOf(InvalidWormKeyException.class);
    }

    @Test
    void retentionIsReportedForAnExistingVersionOnly() {
      String version = worm().putIfAbsent("checkpoints/production/00000000000000000001", FIRST);

      assertThat(worm().retention("checkpoints/production/00000000000000000001", version))
          .isPresent();
      assertThat(worm().retention("checkpoints/production/00000000000000000001", "99")).isEmpty();
      assertThat(worm().retention("checkpoints/production/00000000000000000002", version))
          .isEmpty();
      assertThatThrownBy(() -> worm().retention("Checkpoints/x", version))
          .isInstanceOf(InvalidWormKeyException.class);
    }

    @Test
    void theBucketLockIsReportedForEachEnvironment() {
      for (WormEnvironment environment : WormEnvironment.values()) {
        assertThat(worm().bucketLock(environment)).as(environment.value()).isNotNull();
      }
    }
  }

  @Nested
  class LocalDirectory extends Contract {

    @TempDir Path directory;

    @Override
    WormPort worm() {
      return new LocalWormAdapter(directory);
    }
  }

  @Nested
  class TestDoubleWithVersions extends Contract {

    private VersionAppendingWorm worm;

    @BeforeEach
    void create() {
      worm = new VersionAppendingWorm();
    }

    @Override
    WormPort worm() {
      return worm;
    }

    @Test
    void versionsAreListedFromTheOldestToTheNewestAndTheFirstStaysReadable() {
      String first = worm.putIfAbsent("checkpoints/test/1", FIRST);
      String second = worm.appendVersion("checkpoints/test/1", SECOND);
      String third = worm.appendVersion("checkpoints/test/1", "terceiro".getBytes());

      assertThat(worm.versions("checkpoints/test/1")).containsExactly(first, second, third);
      assertThat(worm.read("checkpoints/test/1", first)).hasValue(FIRST);
      assertThat(worm.read("checkpoints/test/1", second)).hasValue(SECOND);
      assertThat(worm.list("checkpoints/")).containsExactly("checkpoints/test/1");
    }
  }

  /** O adaptador do provedor, com um bucket simulado para cada ambiente das chaves do contrato. */
  @Nested
  class ProviderOverTheSimulatedServer extends Contract {

    private SimulatedWorm simulated;
    private WormPort worm;

    @BeforeEach
    void start() {
      simulated =
          SimulatedWorm.start(Clock.fixed(Instant.parse("2026-12-19T10:00:00Z"), ZoneOffset.UTC));
      simulated.server.lockedBucket("worm-test", "COMPLIANCE", SimulatedWorm.RETENTION_DAYS);
      Map<String, String> buckets = new HashMap<>(simulated.buckets());
      buckets.put("test", "worm-test");
      worm = simulated.adapter(S3WormProperties.WriteMode.CONDITIONAL, buckets);
    }

    @AfterEach
    void close() {
      simulated.close();
    }

    @Override
    WormPort worm() {
      return worm;
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/tombstones/a", "Tombstones/a", "tombstones/../a", "a b", "_a"})
    void anInvalidKeyMakesNoRequest(String key) {
      assertThatThrownBy(() -> worm.putIfAbsent(key, FIRST))
          .isInstanceOf(InvalidWormKeyException.class);
      assertThatThrownBy(() -> worm.read(key, "1")).isInstanceOf(InvalidWormKeyException.class);
      assertThatThrownBy(() -> worm.versions(key)).isInstanceOf(InvalidWormKeyException.class);
      assertThatThrownBy(() -> worm.retention(key, "1"))
          .isInstanceOf(InvalidWormKeyException.class);
      if (!key.isEmpty() && !key.equals("_a")) {
        assertThatThrownBy(() -> worm.list(key)).isInstanceOf(InvalidWormKeyException.class);
      }
      assertThat(simulated.server.requests()).isEmpty();
      assertThat(simulated.server.connections()).isZero();
    }
  }

  // Só o adaptador local

  @Nested
  class LocalAdapterOnly {

    @TempDir Path directory;

    @Test
    void crashBetweenTheTemporaryFileAndTheLinkLeavesNoObjectUnderTheKey() throws Exception {
      LocalWormAdapter crashing =
          new LocalWormAdapter(
              directory,
              () -> {
                throw new IllegalStateException("simulated crash");
              });

      assertThatThrownBy(() -> crashing.putIfAbsent("tombstones/production/a", FIRST))
          .isInstanceOf(IllegalStateException.class);

      LocalWormAdapter worm = new LocalWormAdapter(directory);
      assertThat(worm.versions("tombstones/production/a")).isEmpty();
      assertThat(worm.list("")).isEmpty();
      assertThat(worm.putIfAbsent("tombstones/production/a", SECOND)).isEqualTo("1");
      assertThat(worm.read("tombstones/production/a", "1")).hasValue(SECOND);
    }

    @Test
    void leftoverTemporaryFilesAreNeverListed() throws Exception {
      Path incoming =
          Files.createDirectories(directory.resolve(LocalWormAdapter.TEMPORARY_DIRECTORY));
      Files.write(incoming.resolve("object123.tmp"), FIRST);
      LocalWormAdapter worm = new LocalWormAdapter(directory);
      worm.putIfAbsent("tombstones/production/a", FIRST);

      assertThat(worm.list("")).containsExactly("tombstones/production/a");
    }

    @Test
    void anotherInstanceOnTheSameDirectorySeesTheObjectsAndAlsoRefusesTheOverwrite() {
      new LocalWormAdapter(directory).putIfAbsent("tombstones/sandbox/a", FIRST);
      LocalWormAdapter other = new LocalWormAdapter(directory);

      assertThat(other.list("tombstones/")).containsExactly("tombstones/sandbox/a");
      assertThatThrownBy(() -> other.putIfAbsent("tombstones/sandbox/a", SECOND))
          .isInstanceOf(WormObjectExistsException.class);
      assertThat(other.read("tombstones/sandbox/a", "1")).hasValue(FIRST);
    }

    @Test
    void writtenFilesAreReadOnly() {
      new LocalWormAdapter(directory).putIfAbsent("tombstones/sandbox/a", FIRST);

      Path file = directory.resolve("tombstones/sandbox/a");
      assertThat(Files.isWritable(file)).isFalse();
    }

    @Test
    void theLocalAdapterReportsTheSimulatedModeWithoutADate() {
      LocalWormAdapter worm = new LocalWormAdapter(directory);
      worm.putIfAbsent("tombstones/sandbox/a", FIRST);

      assertThat(worm.retention("tombstones/sandbox/a", "1"))
          .hasValue(new WormRetention(WormLockMode.SIMULATED, null));
      for (WormEnvironment environment : WormEnvironment.values()) {
        assertThat(worm.bucketLock(environment))
            .isEqualTo(new WormBucketLock(WormLockMode.SIMULATED, null));
      }
    }

    @Test
    void theLocalAdapterHasOneVersionPerKey() {
      LocalWormAdapter worm = new LocalWormAdapter(directory);
      worm.putIfAbsent("tombstones/sandbox/a", FIRST);

      assertThat(worm.versions("tombstones/sandbox/a")).containsExactly("1");
    }
  }

  // Assinatura pública

  @Test
  void portAndAdaptersHaveNoMethodToDeleteChangeRetentionOrConfigure() {
    assertThat(publicMethods(WormPort.class)).isEqualTo(PUBLIC_METHODS);
    for (Class<?> adapter : List.of(LocalWormAdapter.class, S3WormAdapter.class)) {
      assertThat(publicMethods(adapter))
          .as(adapter.getSimpleName())
          .isEqualTo(
              new TreeSet<>(
                  Set.of("putIfAbsent", "read", "list", "versions", "retention", "bucketLock")));
    }
    for (Class<?> type : adapterPackage()) {
      assertThat(publicMethods(type))
          .as(type.getSimpleName())
          .filteredOn(name -> !QUERY_METHODS.containsKey(name))
          .noneMatch(name -> FORBIDDEN_METHOD.matcher(name).matches());
    }
  }

  /** A porta e toda classe de produção do pacote dos adaptadores, inclusive as aninhadas. */
  private static List<Class<?>> adapterPackage() {
    List<Class<?>> types = new ArrayList<>(List.of(WormPort.class));
    new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPackages(S3WormAdapter.class.getPackageName())
        .forEach(type -> types.add(type.reflect()));
    assertThat(types).contains(S3WormAdapter.class, S3WormClients.class, LocalWormAdapter.class);
    return types;
  }

  /** As duas consultas devolvem só o que o provedor reporta e não recebem nada para mudar. */
  @Test
  void theTwoQueriesOnlyRead() throws Exception {
    Method retention = WormPort.class.getMethod("retention", String.class, String.class);
    Method bucketLock = WormPort.class.getMethod("bucketLock", WormEnvironment.class);
    assertThat(retention.getReturnType()).isEqualTo(QUERY_METHODS.get("retention"));
    assertThat(bucketLock.getReturnType()).isEqualTo(QUERY_METHODS.get("bucketLock"));
    assertThat(QUERY_METHODS.keySet()).allMatch(PUBLIC_METHODS::contains);
    assertThat(WormBucketLock.class.isRecord()).isTrue();
    assertThat(WormRetention.class.isRecord()).isTrue();
  }

  @Test
  void forbiddenMethodCheckFindsTheBaits() {
    assertThat(
            List.of(
                "delete",
                "deleteObject",
                "removeVersion",
                "setRetention",
                "putObjectLockConfiguration",
                "put",
                "overwrite",
                "configureBucket"))
        .allMatch(name -> FORBIDDEN_METHOD.matcher(name).matches());
    assertThat(PUBLIC_METHODS)
        .filteredOn(name -> !QUERY_METHODS.containsKey(name))
        .noneMatch(name -> FORBIDDEN_METHOD.matcher(name).matches());
    assertThat(List.of("setRetention", "putObjectRetention", "putObjectLockConfiguration"))
        .allMatch(name -> !QUERY_METHODS.containsKey(name))
        .allMatch(name -> FORBIDDEN_METHOD.matcher(name).matches());
  }

  /**
   * Assinaturas públicas da porta, com os tipos dos parâmetros. Lista fixa: um método {@code
   * default} com o nome de uma consulta e outros parâmetros (como um {@code bucketLock(ambiente,
   * prazo)}) muda a lista.
   */
  private static final Set<String> PORT_SIGNATURES =
      Set.of(
          "putIfAbsent(String,byte[])",
          "read(String,String)",
          "list(String)",
          "versions(String)",
          "retention(String,String)",
          "bucketLock(WormEnvironment)",
          "requireValidKey(String)");

  @Test
  void portAndAdapterSignaturesAreTheFixedList() {
    assertThat(publicSignatures(WormPort.class)).isEqualTo(new TreeSet<>(PORT_SIGNATURES));
    for (Class<?> adapter : List.of(LocalWormAdapter.class, S3WormAdapter.class)) {
      assertThat(publicSignatures(adapter))
          .as(adapter.getSimpleName())
          .isEqualTo(
              new TreeSet<>(
                  PORT_SIGNATURES.stream()
                      .filter(signature -> !signature.startsWith("requireValidKey"))
                      .collect(Collectors.toSet())));
    }
  }

  private static Set<String> publicSignatures(Class<?> type) {
    return Arrays.stream(type.getDeclaredMethods())
        .filter(method -> Modifier.isPublic(method.getModifiers()))
        .filter(method -> !method.isSynthetic() && !method.isBridge())
        .filter(method -> !Set.of("toString", "equals", "hashCode").contains(method.getName()))
        .map(method ->
            method.getName()
                + Arrays.stream(method.getParameterTypes())
                    .map(Class::getSimpleName)
                    .collect(Collectors.joining(",", "(", ")")))
        .collect(Collectors.toCollection(TreeSet::new));
  }

  private static Set<String> publicMethods(Class<?> type) {
    return Arrays.stream(type.getDeclaredMethods())
        .filter(method -> Modifier.isPublic(method.getModifiers()))
        .filter(method -> !method.isSynthetic() && !method.isBridge())
        .map(Method::getName)
        .filter(name -> !Set.of("toString", "equals", "hashCode").contains(name))
        .collect(Collectors.toCollection(TreeSet::new));
  }

  // Bean só no modo local

  @Test
  void theAdapterIsALocalAdapterOnlyInTheLocalModeWithARoleThatWrites(@TempDir Path directory) {
    assertThat(LocalWormAdapter.class.isAnnotationPresent(LocalAdapter.class)).isTrue();
    ApplicationContextRunner runner =
        new ApplicationContextRunner()
            .withUserConfiguration(SharedConfiguration.class)
            .withConfiguration(AutoConfigurations.of(LocalWormAutoConfiguration.class))
            .withPropertyValues("okei.worm.local.directory=" + directory);

    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("worker", "test"))
        .withPropertyValues("okei.environment=test")
        .run(context -> {
          assertThat(context).hasSingleBean(WormPort.class);
          assertThat(context.getBeanNamesForAnnotation(LocalAdapter.class))
              .containsExactly("localWormAdapter");
        });
    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("worker"))
        .withPropertyValues(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .run(context -> assertThat(context).doesNotHaveBean(WormPort.class));
    for (String profile : List.of("validator", "")) {
      runner
          .withInitializer(context ->
              context
                  .getEnvironment()
                  .setActiveProfiles(
                      profile.isEmpty() ? new String[] {"test"} : new String[] {profile, "test"}))
          .withPropertyValues("okei.environment=test")
          .run(context -> assertThat(context).as(profile).doesNotHaveBean(WormPort.class));
    }
    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("worker", "test"))
        .withPropertyValues("okei.environment=production")
        .run(context ->
            assertThat(context)
                .getFailure()
                .hasMessageContaining("Refusing to start: okei.environment is 'production'"));
  }
}
