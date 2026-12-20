package io.github.okeimind.tenancy.environment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.PresignedPut;
import io.github.okeimind.files.StorageEnvironment;
import io.github.okeimind.files.StoragePort;
import io.github.okeimind.files.StorageRouteNotFoundException;
import io.github.okeimind.files.StoredObject;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.tenancy.environment.ObjectKeyRefusedException.Reason;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Conferência da chave de objeto contra o ambiente do escopo, com uma porta de storage espiã: nos
 * casos recusados, nenhuma chamada à porta; no caso aceito, uma chamada com o ambiente do escopo. O
 * corpus de chaves fica fixo no teste.
 */
class EnvironmentStorageAccessTest {

  private static final UUID ORGANIZATION = UUID.randomUUID();
  private static final UUID ACCOUNT = UUID.randomUUID();
  private static final TenantScope PRODUCTION =
      TenantScope.account("production", ORGANIZATION, ACCOUNT);
  private static final TenantScope SANDBOX = TenantScope.account("sandbox", ORGANIZATION, ACCOUNT);
  private static final TenantScope SANDBOX_ORG = TenantScope.org("sandbox", ORGANIZATION);

  /** Resto da chave depois do primeiro segmento, só com identificadores gerados. */
  private static final String REST = ACCOUNT + "/" + UUID.randomUUID() + "/original";

  /** Chaves recusadas no escopo de produção, com o motivo. */
  private static final Map<String, Reason> REFUSED_IN_PRODUCTION =
      Map.ofEntries(
          Map.entry("sandbox/" + REST, Reason.OTHER_ENVIRONMENT),
          Map.entry(ACCOUNT + "/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("documents/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("production", Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("prod/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("live/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("productionx/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("production-old/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("production.v2/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("xproduction/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("PRODUCTION/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("Production/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry(" production/" + REST, Reason.MALFORMED),
          Map.entry("production /" + REST, Reason.MALFORMED),
          Map.entry("/production/" + REST, Reason.MALFORMED),
          Map.entry("production//" + REST, Reason.MALFORMED),
          Map.entry("production/../sandbox/" + REST, Reason.MALFORMED),
          Map.entry("production/./" + REST, Reason.MALFORMED),
          Map.entry("production\\" + REST, Reason.MALFORMED),
          Map.entry("production/" + REST + "/", Reason.MALFORMED),
          Map.entry("production/" + REST + "/n o", Reason.MALFORMED),
          Map.entry("production/" + REST + "/ação", Reason.MALFORMED),
          Map.entry("production/" + REST + "/a@example.com", Reason.MALFORMED),
          Map.entry("", Reason.MALFORMED));

  /** Chaves recusadas no escopo de sandbox, com o motivo. */
  private static final Map<String, Reason> REFUSED_IN_SANDBOX =
      Map.ofEntries(
          Map.entry("production/" + REST, Reason.OTHER_ENVIRONMENT),
          Map.entry(ACCOUNT + "/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("sandbox", Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("sbx/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("test/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("sandboxx/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("sandbox-prod/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("SANDBOX/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry("Sandbox/" + REST, Reason.NO_ENVIRONMENT_SEGMENT),
          Map.entry(" sandbox/" + REST, Reason.MALFORMED),
          Map.entry("sandbox /" + REST, Reason.MALFORMED),
          Map.entry("sandbox/../production/" + REST, Reason.MALFORMED),
          Map.entry("sandbox/" + REST + "/a b", Reason.MALFORMED));

  static Stream<Arguments> refusedKeys() {
    List<Arguments> cases = new ArrayList<>();
    REFUSED_IN_PRODUCTION.forEach(
        (key, reason) -> cases.add(Arguments.of(PRODUCTION, key, reason)));
    REFUSED_IN_SANDBOX.forEach((key, reason) -> cases.add(Arguments.of(SANDBOX, key, reason)));
    REFUSED_IN_SANDBOX.forEach((key, reason) -> cases.add(Arguments.of(SANDBOX_ORG, key, reason)));
    return cases.stream();
  }

  /** As quatro operações do componente, cada uma com uma classe de dado. */
  static Stream<Arguments> operations() {
    return Stream.of(
        Arguments.of(
            "put",
            (Operation)
                (access, scope, key) ->
                    access.put(scope, DataClass.DOCUMENTS, key, new byte[] {1}, "text/plain")),
        Arguments.of(
            "get", (Operation) (access, scope, key) -> access.get(scope, DataClass.MANIFESTS, key)),
        Arguments.of(
            "delete",
            (Operation) (access, scope, key) -> access.delete(scope, DataClass.ANCHORS, key)),
        Arguments.of(
            "presignPut",
            (Operation)
                (access, scope, key) -> access.presignPut(scope, DataClass.EVIDENCE_IMAGES, key)));
  }

  static Stream<Arguments> refusedKeysInEveryOperation() {
    List<Arguments> cases = new ArrayList<>();
    for (Arguments operation : operations().toList()) {
      for (Arguments refused : refusedKeys().toList()) {
        Object[] o = operation.get();
        Object[] r = refused.get();
        cases.add(Arguments.of(o[0], o[1], r[0], r[1], r[2]));
      }
    }
    return cases.stream();
  }

  @ParameterizedTest(name = "{0} {3}")
  @MethodSource("refusedKeysInEveryOperation")
  void refusedKeyNeverReachesTheStoragePort(
      String name, Operation operation, TenantScope scope, String key, Reason reason) {
    SpyStorage spy = new SpyStorage();
    EnvironmentStorageAccess access = new EnvironmentStorageAccess(spy);

    assertThatThrownBy(() -> operation.run(access, scope, key))
        .isInstanceOfSatisfying(
            ObjectKeyRefusedException.class,
            refusal -> assertThat(refusal.reason()).isEqualTo(reason));
    assertThat(spy.calls).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("operations")
  void acceptedKeyCallsThePortOnceWithTheEnvironmentOfTheScope(String name, Operation operation) {
    for (TenantScope scope : List.of(PRODUCTION, SANDBOX, SANDBOX_ORG)) {
      SpyStorage spy = new SpyStorage();
      EnvironmentStorageAccess access = new EnvironmentStorageAccess(spy);
      String key = scope.environment() + "/" + REST;

      operation.run(access, scope, key);

      assertThat(spy.calls).hasSize(1);
      Call call = spy.calls.getFirst();
      assertThat(call.operation()).isEqualTo(name);
      assertThat(call.environment().value()).isEqualTo(scope.environment());
      assertThat(call.key()).isEqualTo(key);
    }
  }

  @Test
  void eachOperationKeepsItsDataClass() {
    SpyStorage spy = new SpyStorage();
    EnvironmentStorageAccess access = new EnvironmentStorageAccess(spy);
    String key = "sandbox/" + REST;

    operations().forEach(arguments -> ((Operation) arguments.get()[1]).run(access, SANDBOX, key));

    assertThat(spy.calls)
        .extracting(Call::dataClass)
        .containsExactly(
            DataClass.DOCUMENTS, DataClass.MANIFESTS, DataClass.ANCHORS, DataClass.EVIDENCE_IMAGES);
    assertThat(spy.calls).extracting(Call::environment).containsOnly(StorageEnvironment.SANDBOX);
  }

  @Test
  void builtKeyAlwaysStartsWithTheFullEnvironmentOfTheScope() {
    String document = UUID.randomUUID().toString();

    assertThat(new EnvironmentStorageAccess(new SpyStorage()).key(PRODUCTION, document, "final"))
        .isEqualTo("production/" + document + "/final");
    assertThat(new EnvironmentStorageAccess(new SpyStorage()).key(SANDBOX, document, "final"))
        .isEqualTo("sandbox/" + document + "/final");
  }

  @Test
  void builtKeyWithoutSegmentsOrWithAMalformedSegmentIsRefused() {
    EnvironmentStorageAccess access = new EnvironmentStorageAccess(new SpyStorage());

    assertThatThrownBy(() -> access.key(SANDBOX))
        .isInstanceOfSatisfying(
            ObjectKeyRefusedException.class,
            refusal -> assertThat(refusal.reason()).isEqualTo(Reason.MALFORMED));
    for (String segment : List.of("", "..", "a b", "x/../../production", "ação")) {
      assertThatThrownBy(() -> access.key(SANDBOX, segment))
          .as(segment)
          .isInstanceOfSatisfying(
              ObjectKeyRefusedException.class,
              refusal -> assertThat(refusal.reason()).isEqualTo(Reason.MALFORMED));
    }
  }

  /** O primeiro segmento vale só igual ao ambiente inteiro: o ambiente com sufixo é recusado. */
  @Test
  void environmentWithASuffixIsRefusedBecauseTheSegmentMustBeExact() {
    SpyStorage spy = new SpyStorage();
    EnvironmentStorageAccess access = new EnvironmentStorageAccess(spy);

    assertThatThrownBy(() -> access.get(PRODUCTION, DataClass.DOCUMENTS, "productionx/" + REST))
        .isInstanceOf(ObjectKeyRefusedException.class);
    assertThatThrownBy(() -> access.get(SANDBOX, DataClass.DOCUMENTS, "sandboxx/" + REST))
        .isInstanceOf(ObjectKeyRefusedException.class);
    assertThat(spy.calls).isEmpty();
  }

  /**
   * Um segmento com outro ambiente no meio da chave não muda nada: só o primeiro segmento conta, e
   * ele vem do escopo.
   */
  @Test
  void otherEnvironmentAfterTheFirstSegmentDoesNotChangeTheEnvironment() {
    SpyStorage spy = new SpyStorage();
    EnvironmentStorageAccess access = new EnvironmentStorageAccess(spy);

    String key = access.key(SANDBOX, "production", REST);
    access.get(SANDBOX, DataClass.DOCUMENTS, key);

    assertThat(key).startsWith("sandbox/production/");
    assertThat(spy.calls.getFirst().environment()).isEqualTo(StorageEnvironment.SANDBOX);
  }

  @Test
  void refusalMessageCarriesNeitherTheKeyNorTheScope() {
    String canary = "canary" + UUID.randomUUID().toString().replace("-", "");
    EnvironmentStorageAccess access = new EnvironmentStorageAccess(new SpyStorage());
    List<String> keys =
        List.of(
            "production/" + canary,
            canary + "/x",
            "sandboxx/" + canary,
            "sandbox/" + canary + "/a b",
            "sandbox/" + canary + "/..");

    for (String key : keys) {
      assertThatThrownBy(() -> access.get(SANDBOX, DataClass.DOCUMENTS, key))
          .isInstanceOfSatisfying(
              ObjectKeyRefusedException.class,
              refusal -> {
                assertThat(refusal.getMessage())
                    .doesNotContain(canary)
                    .doesNotContain(ORGANIZATION.toString())
                    .doesNotContain(ACCOUNT.toString());
                assertThat(refusal.getCause()).isNull();
                assertThat(String.valueOf(refusal)).doesNotContain(canary);
              });
    }
  }

  /** Sem rota para o par, a falha da porta sobe e nenhuma outra rota é tentada. */
  @Test
  void missingRouteFailsWithoutTryingAnotherRoute() {
    SpyStorage spy = new SpyStorage();
    spy.failure =
        call -> {
          throw new StorageRouteNotFoundException(call.environment(), call.dataClass());
        };
    EnvironmentStorageAccess access = new EnvironmentStorageAccess(spy);

    assertThatThrownBy(() ->
            access.put(SANDBOX, DataClass.MANIFESTS, "sandbox/" + REST, new byte[] {1}, "x/y"))
        .isInstanceOf(StorageRouteNotFoundException.class);
    assertThat(spy.calls)
        .singleElement()
        .satisfies(call -> {
          assertThat(call.environment()).isEqualTo(StorageEnvironment.SANDBOX);
          assertThat(call.dataClass()).isEqualTo(DataClass.MANIFESTS);
        });
  }

  @FunctionalInterface
  interface Operation {
    void run(EnvironmentStorageAccess access, TenantScope scope, String key);
  }

  record Call(String operation, StorageEnvironment environment, DataClass dataClass, String key) {}

  /** Porta espiã: registra cada chamada e devolve um resultado fixo. */
  static final class SpyStorage implements StoragePort {

    final List<Call> calls = new ArrayList<>();
    Consumer<Call> failure = call -> {};

    private void record(String operation, StorageEnvironment env, DataClass dataClass, String k) {
      Call call = new Call(operation, env, dataClass, k);
      calls.add(call);
      failure.accept(call);
    }

    @Override
    public StoredObject put(
        StorageEnvironment environment,
        DataClass dataClass,
        String key,
        byte[] content,
        String contentType) {
      record("put", environment, dataClass, key);
      return new StoredObject(UUID.randomUUID(), key);
    }

    @Override
    public byte[] get(StorageEnvironment environment, DataClass dataClass, String key) {
      record("get", environment, dataClass, key);
      return new byte[0];
    }

    @Override
    public void delete(StorageEnvironment environment, DataClass dataClass, String key) {
      record("delete", environment, dataClass, key);
    }

    @Override
    public PresignedPut presignPut(
        StorageEnvironment environment, DataClass dataClass, String key) {
      record("presignPut", environment, dataClass, key);
      return new PresignedPut(
          URI.create("https://storage.test/upload"), Instant.EPOCH, UUID.randomUUID(), key);
    }
  }
}
