package io.github.okeimind.shared.adapters.worm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.okeimind.shared.InvalidWormKeyException;
import io.github.okeimind.shared.WormBucketLock;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormException;
import io.github.okeimind.shared.WormLockMode;
import io.github.okeimind.shared.WormObjectExistsException;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.WormRetention;
import io.github.okeimind.shared.adapters.worm.S3WormProperties.WriteMode;
import io.github.okeimind.shared.adapters.worm.SimulatedWorm.Provider;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.ObjectLockMode;

/**
 * O {@link S3WormAdapter} contra o servidor S3 simulado: os dois modos de escrita, a listagem pelas
 * versões, o bucket por ambiente, as duas consultas, as falhas e as operações que ele pode usar.
 * Depois de cada caso, toda requisição recebida é comparada com a lista fixa de operações.
 */
class S3WormAdapterTest {

  private static final byte[] FIRST = "primeiro".getBytes(StandardCharsets.UTF_8);
  private static final byte[] SECOND = "segundo".getBytes(StandardCharsets.UTF_8);
  private static final String KEY = "checkpoints/production/00000000000000000001";
  private static final Instant START = Instant.parse("2026-12-19T10:00:00.500Z");

  /** Relógio do servidor simulado, que carimba cada versão. */
  private static final class ServerClock extends Clock {
    Instant now = START;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private final ServerClock clock = new ServerClock();
  private SimulatedWorm worm;
  private SimulatedS3 server;
  private ListAppender<ILoggingEvent> logs;

  @BeforeEach
  void start() {
    worm = SimulatedWorm.start(clock);
    server = worm.server;
    logs = new ListAppender<>();
    logs.start();
    logger().addAppender(logs);
  }

  @AfterEach
  void onlyTheFiveOperationsWereUsed() {
    logger().detachAppender(logs);
    worm.close();
  }

  private static Logger logger() {
    return (Logger) LoggerFactory.getLogger(S3WormAdapter.class);
  }

  private WormPort adapter(WriteMode mode) {
    return mode == WriteMode.CONDITIONAL ? worm.conditional() : worm.unconditional();
  }

  private List<String> warnings(String text) {
    return logs.list.stream()
        .filter(event -> event.getLevel() == Level.WARN)
        .map(ILoggingEvent::getFormattedMessage)
        .filter(message -> message.contains(text))
        .toList();
  }

  // Gravação

  @ParameterizedTest
  @EnumSource(WriteMode.class)
  void theFirstWritePassesAndTheConditionGoesOnlyInTheConditionalMode(WriteMode mode) {
    WormPort port = adapter(mode);

    String version = port.putIfAbsent(KEY, FIRST);

    assertThat(server.stored(worm.production, KEY)).containsExactly(version);
    assertThat(port.read(KEY, version)).hasValue(FIRST);
    // Lista antes, para não gravar na chave que existe, e depois, para confirmar uma versão só
    assertThat(server.requests())
        .extracting(SimulatedS3.Request::operation)
        .containsExactly(
            "ListObjectVersions", "PutObject", "ListObjectVersions", "GetObjectVersion");
    SimulatedS3.Request put = server.requests().get(1);
    assertThat(put.objectLockHeaders()).isEmpty();
    assertThat(put.headers().get("if-none-match"))
        .isEqualTo(mode == WriteMode.CONDITIONAL ? "*" : null);
  }

  /** Nenhuma requisição de gravação sai, com o mesmo conteúdo ou com outro. */
  @ParameterizedTest
  @EnumSource(Provider.class)
  void theSecondWriteIsRefusedByTheListingBeforeItWhateverTheProvider(Provider provider) {
    WormPort port = worm.port(provider);
    String version = port.putIfAbsent(KEY, FIRST);
    server.forgetRequests();

    for (byte[] content : List.of(FIRST, SECOND)) {
      assertThatThrownBy(() -> port.putIfAbsent(KEY, content))
          .isInstanceOf(WormObjectExistsException.class);
    }

    assertThat(server.count("PutObject")).isZero();
    assertThat(server.stored(worm.production, KEY)).containsExactly(version);
    assertThat(port.read(KEY, version)).hasValue(FIRST);
  }

  /** As duas listam a chave vazia, e a outra grava primeiro: só a condição evita a segunda. */
  @ParameterizedTest
  @EnumSource(Provider.class)
  void twoWritesThatFoundTheKeyEmptyLeaveOneVersionOnlyWithTheCondition(Provider provider) {
    WormPort port = worm.port(provider);
    server.beforeNextWrite(() -> server.write(worm.production, KEY, SECOND));

    assertThatThrownBy(() -> port.putIfAbsent(KEY, FIRST))
        .isInstanceOf(WormObjectExistsException.class);

    assertThat(server.stored(worm.production, KEY))
        .hasSize(provider == Provider.CONDITIONAL ? 1 : 2);
  }

  @ParameterizedTest
  @EnumSource(WriteMode.class)
  void aConcurrentVersionBetweenTheWriteAndTheListingRefusesTheWrite(WriteMode mode) {
    server.beforeNextWrite(
        () -> server.beforeNextListing(() -> server.write(worm.production, KEY, SECOND)));

    assertThatThrownBy(() -> adapter(mode).putIfAbsent(KEY, FIRST))
        .isInstanceOf(WormObjectExistsException.class);
  }

  @ParameterizedTest
  @EnumSource(WriteMode.class)
  void versionsOfAnotherKeyWithTheSamePrefixDoNotRefuseTheWrite(WriteMode mode) {
    WormPort port = adapter(mode);
    port.putIfAbsent("checkpoints/production/10", FIRST);
    server.write(worm.production, "checkpoints/production/10", SECOND);

    String version = port.putIfAbsent("checkpoints/production/1", FIRST);

    assertThat(port.versions("checkpoints/production/1")).containsExactly(version);
  }

  @ParameterizedTest
  @CsvSource({
    "CONDITIONAL, 500, InternalError",
    "CONDITIONAL, 503, SlowDown",
    "CONDITIONAL, 403, AccessDenied",
    "CONDITIONAL, 409, ConditionalRequestConflict",
    "CONDITIONAL, 412, InvalidRequest",
    "UNCONDITIONAL, 500, InternalError",
    "UNCONDITIONAL, 503, SlowDown",
    "UNCONDITIONAL, 403, AccessDenied",
    "UNCONDITIONAL, 412, PreconditionFailed"
  })
  void anyOtherRefusalOfTheWriteIsAFailureAndNeverAnExistingKey(
      WriteMode mode, int status, String code) {
    server.failing("PutObject", status, code, Integer.MAX_VALUE);

    assertThatThrownBy(() -> adapter(mode).putIfAbsent(KEY, FIRST))
        .isExactlyInstanceOf(WormException.class)
        .hasNoCause()
        .hasMessage("WORM put failed: status=" + status + " code=" + code);
    assertThat(server.count("PutObject")).as("sent once").isEqualTo(1);
  }

  /** Sem o identificador da versão na resposta, a listagem não tem como confirmar a gravação. */
  @ParameterizedTest
  @EnumSource(WriteMode.class)
  void aWriteThatTheListingDoesNotConfirmIsAFailure(WriteMode mode) {
    server.answering("PutObject", "");

    assertThatThrownBy(() -> adapter(mode).putIfAbsent(KEY, FIRST))
        .isExactlyInstanceOf(WormException.class)
        .hasMessage("WORM put failed: status=200 code=unconfirmed_write");
  }

  @ParameterizedTest
  @EnumSource(WriteMode.class)
  void aWriteWhoseListingFailsIsAFailure(WriteMode mode) {
    server.beforeNextWrite(
        () -> server.failing("ListObjectVersions", 403, "AccessDenied", Integer.MAX_VALUE));

    assertThatThrownBy(() -> adapter(mode).putIfAbsent(KEY, FIRST))
        .isExactlyInstanceOf(WormException.class);
    assertThat(server.count("PutObject")).isEqualTo(1);
  }

  /** Sem saber se a chave existe, nada é gravado. */
  @ParameterizedTest
  @CsvSource({
    "CONDITIONAL, 403, AccessDenied",
    "CONDITIONAL, 503, SlowDown",
    "UNCONDITIONAL, 403, AccessDenied",
    "UNCONDITIONAL, 503, SlowDown"
  })
  void aFailedListingBeforeTheWriteWritesNothing(WriteMode mode, int status, String code) {
    server.failing("ListObjectVersions", status, code, Integer.MAX_VALUE);

    assertThatThrownBy(() -> adapter(mode).putIfAbsent(KEY, FIRST))
        .isExactlyInstanceOf(WormException.class);

    assertThat(server.count("PutObject")).isZero();
    assertThat(server.stored(worm.production, KEY)).isEmpty();
  }

  // Versões

  @Test
  void versionsOfTheSameInstantComeInTheOrderTheyWereWritten() {
    List<String> written = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      written.add(server.write(worm.production, KEY, new byte[] {(byte) i}));
    }

    assertThat(worm.conditional().versions(KEY)).isEqualTo(written);
    assertThat(worm.conditional().read(KEY, written.getFirst())).hasValue(new byte[] {0});
  }

  @Test
  void versionsOfDifferentInstantsComeByInstantWhateverTheOrderOfTheProvider() {
    server.listingOldestFirst();
    List<String> written = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      written.add(server.write(worm.production, KEY, new byte[] {(byte) i}));
      clock.now = clock.now.plusSeconds(1);
    }

    assertThat(worm.conditional().versions(KEY)).isEqualTo(written);
  }

  @Test
  void versionsOfOneKeyLeaveOutTheKeysThatStartWithIt() {
    String one = server.write(worm.production, "checkpoints/production/1", FIRST);
    String two = server.write(worm.production, "checkpoints/production/1", SECOND);
    server.write(worm.production, "checkpoints/production/10", FIRST);
    server.write(worm.production, "checkpoints/production/10", SECOND);

    assertThat(worm.conditional().versions("checkpoints/production/1")).containsExactly(one, two);
  }

  @Test
  void aPageBreakInTheMiddleOfTheVersionsOfAKeyLosesNone() {
    server.pageSize(2);
    List<String> written = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      written.add(server.write(worm.production, KEY, new byte[] {(byte) i}));
    }

    assertThat(worm.conditional().versions(KEY)).isEqualTo(written);
    assertThat(server.count("ListObjectVersions")).isEqualTo(3);
  }

  @Test
  void aDeleteMarkerHidesNothingAndLeavesAWarningWithoutTheKey() {
    WormPort port = worm.conditional();
    String version = port.putIfAbsent(KEY, FIRST);
    String marker = server.mark(worm.production, KEY);

    assertThat(port.list("checkpoints/production/")).containsExactly(KEY);
    assertThat(port.versions(KEY)).containsExactly(version);
    assertThat(port.read(KEY, version)).hasValue(FIRST);
    assertThat(port.read(KEY, marker)).isEmpty();
    assertThat(port.retention(KEY, marker)).isEmpty();
    assertThat(warnings("delete markers"))
        .isNotEmpty()
        .containsOnly("worm bucket holds delete markers: environment=production count=1");
  }

  @Test
  void aKeyThatIsOnlyADeleteMarkerIsNotListed() {
    server.mark(worm.production, KEY);

    assertThat(worm.conditional().list("checkpoints/")).isEmpty();
    assertThat(worm.conditional().versions(KEY)).isEmpty();
  }

  @Test
  void aVersionThatDoesNotExistReadsAsEmpty() {
    WormPort port = worm.conditional();
    port.putIfAbsent(KEY, FIRST);
    String unknown = "v" + "0".repeat(32);

    for (String version : List.of(unknown, "99", "")) {
      assertThat(port.read(KEY, version)).as(version).isEmpty();
      assertThat(port.retention(KEY, version)).as(version).isEmpty();
    }
  }

  /** O mesmo status do identificador malformado, com a versão na listagem, é falha. */
  @ParameterizedTest
  @CsvSource({"400, InvalidArgument", "405, MethodNotAllowed"})
  void aRefusedReadOfAListedVersionIsAFailure(int status, String code) {
    WormPort port = worm.conditional();
    String version = port.putIfAbsent(KEY, FIRST);
    server.failing("GetObjectVersion", status, code, Integer.MAX_VALUE);
    server.failing("GetObjectRetention", status, code, Integer.MAX_VALUE);

    assertThatThrownBy(() -> port.read(KEY, version)).isExactlyInstanceOf(WormException.class);
    assertThatThrownBy(() -> port.retention(KEY, version)).isExactlyInstanceOf(WormException.class);
  }

  // Listagem

  @Test
  void everyKeyIsListedPastThePageOfTheProvider() {
    List<String> written = new ArrayList<>();
    for (int i = 1; i <= 2500; i++) {
      String key = "checkpoints/production/" + String.format("%020d", i);
      server.write(worm.production, key, FIRST);
      written.add(key);
    }

    assertThat(worm.conditional().list("checkpoints/production/")).isEqualTo(written);
    assertThat(server.count("ListObjectVersions")).isEqualTo(3);
  }

  @Test
  void aKeyWithManyVersionsIsListedOnceAcrossSmallPages() {
    server.pageSize(3);
    for (String key : List.of("a", "b", "c", "d")) {
      for (int i = 0; i < 2; i++) {
        server.write(worm.production, "tombstones/production/" + key, FIRST);
      }
    }

    assertThat(worm.conditional().list("tombstones/production/"))
        .containsExactly(
            "tombstones/production/a",
            "tombstones/production/b",
            "tombstones/production/c",
            "tombstones/production/d");
  }

  @Test
  void aPrefixWithoutTheEnvironmentJoinsTheBucketsInOrder() {
    server.write(worm.production, "tombstones/production/b", FIRST);
    server.write(worm.production, "checkpoints/production/1", FIRST);
    server.write(worm.sandbox, "checkpoints/sandbox/1", FIRST);
    server.write(worm.sandbox, "tombstones/sandbox/a", FIRST);
    WormPort port = worm.conditional();

    assertThat(port.list("tombstones/"))
        .containsExactly("tombstones/production/b", "tombstones/sandbox/a");
    assertThat(port.list(""))
        .containsExactly(
            "checkpoints/production/1",
            "checkpoints/sandbox/1",
            "tombstones/production/b",
            "tombstones/sandbox/a");
    assertThat(port.list("tombstones/sand")).containsExactly("tombstones/sandbox/a");
    assertThat(port.list("nothing/")).isEmpty();
  }

  @Test
  void aPrefixWithTheEnvironmentAsksOnlyItsBucket() {
    worm.conditional().list("checkpoints/production/");
    assertThat(server.countOn(worm.production)).isEqualTo(1);
    assertThat(server.countOn(worm.sandbox)).isZero();

    worm.conditional().list("tombstones/sandbox/");
    assertThat(server.countOn(worm.production)).isEqualTo(1);
    assertThat(server.countOn(worm.sandbox)).isEqualTo(1);
  }

  @Test
  void aKeyOfAnotherEnvironmentIsNeverListedAndLeavesAWarningWithoutTheKey() {
    server.write(worm.production, "checkpoints/sandbox/7", FIRST);
    server.write(worm.production, "checkpoints/sandbox/7", SECOND);
    server.write(worm.production, "checkpoints/production/1", FIRST);
    WormPort port = worm.conditional();

    assertThat(port.list("checkpoints/sandbox/")).isEmpty();
    assertThat(warnings("another environment")).isEmpty();
    assertThat(port.list("checkpoints/")).containsExactly("checkpoints/production/1");
    assertThat(port.list("")).containsExactly("checkpoints/production/1");
    assertThat(warnings("another environment"))
        .hasSize(2)
        .containsOnly(
            "worm bucket holds keys of another environment: environment=production count=1");
  }

  /** Uma página que não diz se acabou, ou não diz de onde seguir, não vira lista curta. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "not xml",
        "<ListVersionsResult></ListVersionsResult>",
        "<ListVersionsResult><IsTruncated>true</IsTruncated></ListVersionsResult>",
        "<ListVersionsResult><IsTruncated>true</IsTruncated><NextKeyMarker>k</NextKeyMarker>"
            + "</ListVersionsResult>",
        "<ListVersionsResult><IsTruncated>false</IsTruncated><Version><Key>checkpoints/production/1"
            + "</Key></Version></ListVersionsResult>"
      })
  void anUnreadableListingIsAFailureAndNeverAShortList(String body) {
    server.answering("ListObjectVersions", body);
    WormPort port = worm.conditional();

    assertThatThrownBy(() -> port.list("checkpoints/production/"))
        .isExactlyInstanceOf(WormException.class);
    assertThatThrownBy(() -> port.versions(KEY)).isExactlyInstanceOf(WormException.class);
  }

  // Rota

  @ParameterizedTest
  @ValueSource(
      strings = {
        "tombstones/staging/a",
        "checkpoints/test/1",
        "production/checkpoints/1",
        "production"
      })
  void aKeyWithoutAConfiguredEnvironmentIsRefusedWithoutARequest(String key) {
    WormPort port = worm.conditional();

    assertThatThrownBy(() -> port.putIfAbsent(key, FIRST))
        .isInstanceOf(InvalidWormKeyException.class);
    assertThatThrownBy(() -> port.read(key, "1")).isInstanceOf(InvalidWormKeyException.class);
    assertThatThrownBy(() -> port.versions(key)).isInstanceOf(InvalidWormKeyException.class);
    assertThatThrownBy(() -> port.retention(key, "1")).isInstanceOf(InvalidWormKeyException.class);
    assertThat(server.requests()).isEmpty();
    assertThat(server.connections()).isZero();
  }

  @Test
  void everyOperationGoesToTheBucketOfTheEnvironmentOfTheKey() {
    WormPort port = worm.conditional();
    for (String key : List.of("checkpoints/sandbox/1", "tombstones/sandbox/a")) {
      String version = port.putIfAbsent(key, FIRST);
      port.read(key, version);
      port.versions(key);
      port.retention(key, version);
    }
    port.bucketLock(WormEnvironment.SANDBOX);
    assertThat(server.countOn(worm.production)).isZero();
    long onSandbox = server.countOn(worm.sandbox);
    assertThat(onSandbox).isEqualTo(server.requests().size());

    port.bucketLock(WormEnvironment.PRODUCTION);
    assertThat(server.countOn(worm.production)).isEqualTo(1);
    assertThat(server.countOn(worm.sandbox)).isEqualTo(onSandbox);
  }

  // As duas consultas

  @Test
  void theRetentionOfAVersionIsReportedAsTheProviderStoresIt() {
    WormPort port = worm.conditional();
    String version = port.putIfAbsent(KEY, FIRST);
    Instant until = START.plus(SimulatedWorm.RETENTION_DAYS, ChronoUnit.DAYS);

    assertThat(port.retention(KEY, version))
        .hasValue(new WormRetention(WormLockMode.COMPLIANCE, until));
    server.retainEveryVersion(worm.production, "GOVERNANCE", until);
    assertThat(port.retention(KEY, version))
        .hasValue(new WormRetention(WormLockMode.GOVERNANCE, until));
    server.retainEveryVersion(worm.production, null, null);
    assertThat(port.retention(KEY, version)).hasValue(new WormRetention(WormLockMode.NONE, null));
    server.relock(worm.production, false, null, 0);
    assertThat(port.retention(KEY, version)).hasValue(new WormRetention(WormLockMode.NONE, null));
  }

  /** Bucket sem Object Lock: o código que o servidor S3 local devolve no lugar do documentado. */
  @Test
  void theCodeOfTheLocalServerForAnUnlockedBucketMeansNoRetention() {
    WormPort port = worm.conditional();
    String version = port.putIfAbsent(KEY, FIRST);
    server.failing(
        "GetObjectRetention", 404, "ObjectLockConfigurationNotFoundError", Integer.MAX_VALUE);

    assertThat(port.retention(KEY, version)).hasValue(new WormRetention(WormLockMode.NONE, null));
  }

  /** O pedido recusado com 400 num bucket que tem Object Lock é falha, e não falta de bloqueio. */
  @Test
  void anInvalidRequestOnALockedBucketIsAFailure() {
    WormPort port = worm.conditional();
    String version = port.putIfAbsent(KEY, FIRST);
    server.failing("GetObjectRetention", 400, "InvalidRequest", Integer.MAX_VALUE);

    assertThatThrownBy(() -> port.retention(KEY, version)).isExactlyInstanceOf(WormException.class);
  }

  @Test
  void theBucketLockIsReportedAsTheProviderStoresIt() {
    WormPort port = worm.conditional();
    assertThat(port.bucketLock(WormEnvironment.PRODUCTION))
        .isEqualTo(new WormBucketLock(WormLockMode.COMPLIANCE, Duration.ofDays(3653)));
    server.relock(worm.production, true, "GOVERNANCE", 40);
    assertThat(port.bucketLock(WormEnvironment.PRODUCTION))
        .isEqualTo(new WormBucketLock(WormLockMode.GOVERNANCE, Duration.ofDays(40)));
    server.bucketLockedInYears(worm.production, 10);
    assertThat(port.bucketLock(WormEnvironment.PRODUCTION))
        .isEqualTo(new WormBucketLock(WormLockMode.COMPLIANCE, Duration.ofDays(3650)));
    server.plainBucket(worm.production);
    assertThat(port.bucketLock(WormEnvironment.PRODUCTION))
        .isEqualTo(new WormBucketLock(WormLockMode.NONE, null));
  }

  /** Bloqueio ligado sem retenção padrão: a retenção sai nula, e a regra recusa o bucket. */
  @Test
  void aLockWithoutADefaultRetentionHasNoRetentionAndIsRefusedByTheRule() {
    server.bucketWithoutDefaultRetention(worm.production);

    WormBucketLock lock = worm.conditional().bucketLock(WormEnvironment.PRODUCTION);

    assertThat(lock.mode()).isNotEqualTo(WormLockMode.NONE);
    assertThat(lock.defaultRetention()).isNull();
    assertThat(new WormCompliance(Duration.ofDays(1), false).bucketProblem(lock))
        .hasValue(WormCompliance.BucketProblem.SHORT_RETENTION);
    assertThat(new WormCompliance(null, true).bucketProblem(lock))
        .hasValue(WormCompliance.BucketProblem.SHORT_RETENTION);
  }

  static Stream<Arguments> queryFailures() {
    return Stream.of(
        Arguments.of(500, "InternalError"),
        Arguments.of(503, "ServiceUnavailable"),
        Arguments.of(403, "AccessDenied"),
        Arguments.of(404, "NoSuchBucket"),
        Arguments.of(501, "NotImplemented"));
  }

  @ParameterizedTest
  @MethodSource("queryFailures")
  void aFailedQueryIsNeverReadAsCompliance(int status, String code) {
    WormPort port = worm.conditional();
    String version = port.putIfAbsent(KEY, FIRST);
    server.failing("GetObjectRetention", status, code, Integer.MAX_VALUE);
    server.failing("GetObjectLockConfiguration", status, code, Integer.MAX_VALUE);

    assertThatThrownBy(() -> port.retention(KEY, version))
        .isExactlyInstanceOf(WormException.class)
        .hasMessageContaining("code=" + code);
    assertThatThrownBy(() -> port.bucketLock(WormEnvironment.PRODUCTION))
        .isExactlyInstanceOf(WormException.class)
        .hasMessageContaining("code=" + code);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "not xml",
        "<Retention></Retention>",
        "<Retention><Mode>COMPLIANCE</Mode></Retention>",
        "<Retention><RetainUntilDate>2037-01-01T00:00:00Z</RetainUntilDate></Retention>",
        "<Retention><Mode>LOCKED</Mode><RetainUntilDate>2037-01-01T00:00:00Z</RetainUntilDate>"
            + "</Retention>",
        "<Retention><Mode>COMPLIANCE</Mode><RetainUntilDate>later</RetainUntilDate></Retention>"
      })
  void anUnreadableRetentionIsAFailure(String body) {
    WormPort port = worm.conditional();
    String version = port.putIfAbsent(KEY, FIRST);
    server.answering("GetObjectRetention", body);

    assertThatThrownBy(() -> port.retention(KEY, version)).isExactlyInstanceOf(WormException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "not xml",
        "<ObjectLockConfiguration></ObjectLockConfiguration>",
        "<ObjectLockConfiguration><ObjectLockEnabled>Disabled</ObjectLockEnabled>"
            + "</ObjectLockConfiguration>",
        "<ObjectLockConfiguration><Rule><DefaultRetention><Mode>COMPLIANCE</Mode><Days>3653</Days>"
            + "</DefaultRetention></Rule></ObjectLockConfiguration>",
        "<ObjectLockConfiguration><ObjectLockEnabled>Enabled</ObjectLockEnabled><Rule></Rule>"
            + "</ObjectLockConfiguration>",
        "<ObjectLockConfiguration><ObjectLockEnabled>Enabled</ObjectLockEnabled><Rule>"
            + "<DefaultRetention><Days>3653</Days></DefaultRetention></Rule>"
            + "</ObjectLockConfiguration>",
        "<ObjectLockConfiguration><ObjectLockEnabled>Enabled</ObjectLockEnabled><Rule>"
            + "<DefaultRetention><Mode>LOCKED</Mode><Days>3653</Days></DefaultRetention></Rule>"
            + "</ObjectLockConfiguration>",
        "<ObjectLockConfiguration><ObjectLockEnabled>Enabled</ObjectLockEnabled><Rule>"
            + "<DefaultRetention><Mode>COMPLIANCE</Mode></DefaultRetention></Rule>"
            + "</ObjectLockConfiguration>"
      })
  void anUnreadableBucketLockIsAFailure(String body) {
    server.answering("GetObjectLockConfiguration", body);

    assertThatThrownBy(() -> worm.conditional().bucketLock(WormEnvironment.PRODUCTION))
        .isExactlyInstanceOf(WormException.class);
  }

  // Falhas, prazos e tentativas

  private interface Call {
    void on(WormPort port);
  }

  /** As leituras, com a operação do provedor que cada uma usa. */
  private static final Map<String, Call> READS =
      Map.of(
          "GetObjectVersion", port -> port.read(KEY, "v" + "0".repeat(32)),
          "ListObjectVersions", port -> port.list("checkpoints/production/"),
          "GetObjectRetention", port -> port.retention(KEY, "v" + "0".repeat(32)),
          "GetObjectLockConfiguration", port -> port.bucketLock(WormEnvironment.PRODUCTION));

  static Stream<String> reads() {
    return READS.keySet().stream().sorted();
  }

  @ParameterizedTest
  @MethodSource("reads")
  void aReadStopsAtTheConfiguredNumberOfAttempts(String operation) {
    worm.readAttempts = 4;
    server.failing(operation, 503, "SlowDown", Integer.MAX_VALUE);

    assertThatThrownBy(() -> READS.get(operation).on(worm.conditional()))
        .isExactlyInstanceOf(WormException.class)
        .hasMessageEndingWith("status=503 code=SlowDown");
    assertThat(server.count(operation)).isEqualTo(4);
  }

  @Test
  void aReadThatRecoversReturnsTheContent() {
    WormPort port = worm.conditional();
    String version = port.putIfAbsent(KEY, FIRST);
    server.failing("GetObjectVersion", 503, "SlowDown", 1);

    assertThat(port.read(KEY, version)).hasValue(FIRST);
    assertThat(server.count("GetObjectVersion")).isEqualTo(2);
  }

  @ParameterizedTest
  @MethodSource("reads")
  void aSlowResponsePastTheTimeoutIsAFailure(String operation) {
    worm.readTimeout = Duration.ofMillis(200);
    worm.readAttempts = 1;
    server.delaying(operation, Duration.ofSeconds(20), false);

    assertTimeoutPreemptively(
        Duration.ofSeconds(10),
        () ->
            assertThatThrownBy(() -> READS.get(operation).on(worm.conditional()))
                .isExactlyInstanceOf(WormException.class)
                .hasMessageContaining("status=none"));
  }

  /** Cada leitura do soquete fica dentro do prazo, e a resposta inteira não. */
  @Test
  void aResponseThatTricklesPastTheTimeoutIsAFailure() {
    worm.readTimeout = Duration.ofMillis(400);
    worm.readAttempts = 1;
    server.trickling("GetObjectVersion", Duration.ofMillis(200));
    String version = server.write(worm.production, KEY, FIRST);

    assertTimeoutPreemptively(
        Duration.ofSeconds(8),
        () ->
            assertThatThrownBy(() -> worm.conditional().read(KEY, version))
                .isExactlyInstanceOf(WormException.class));
  }

  @Test
  void aConnectionDroppedInTheMiddleOfTheBodyIsAFailure() {
    String version = server.write(worm.production, KEY, FIRST);
    server.droppingInsideTheBody("GetObjectVersion");
    server.droppingInsideTheBody("ListObjectVersions");
    server.droppingInsideTheBody("GetObjectRetention");
    server.droppingInsideTheBody("GetObjectLockConfiguration");
    WormPort port = worm.conditional();

    assertThatThrownBy(() -> port.read(KEY, version)).isExactlyInstanceOf(WormException.class);
    assertThatThrownBy(() -> port.list("checkpoints/")).isExactlyInstanceOf(WormException.class);
    assertThatThrownBy(() -> port.retention(KEY, version)).isExactlyInstanceOf(WormException.class);
    assertThatThrownBy(() -> port.bucketLock(WormEnvironment.PRODUCTION))
        .isExactlyInstanceOf(WormException.class);
  }

  /**
   * O provedor aplicou a gravação e a resposta não chegou, por atraso ou por queda da conexão: sai
   * falha, com uma só requisição, e a repetição de quem chama é recusada.
   */
  @ParameterizedTest
  @CsvSource({
    "CONDITIONAL, true",
    "CONDITIONAL, false",
    "UNCONDITIONAL, true",
    "UNCONDITIONAL, false"
  })
  void aWriteAppliedWithoutAResponseIsAFailureSentOnce(WriteMode mode, boolean slow) {
    worm.readTimeout = Duration.ofMillis(500);
    WormPort port = adapter(mode);
    // Numa conexão já usada, o cliente HTTP poderia reenviar o corpo por conta própria
    port.list("checkpoints/production/");
    if (slow) {
      server.delaying("PutObject", Duration.ofSeconds(20), true);
    } else {
      server.droppingBeforeTheResponse("PutObject");
    }

    assertTimeoutPreemptively(
        Duration.ofSeconds(10),
        () ->
            assertThatThrownBy(() -> port.putIfAbsent(KEY, FIRST))
                .isExactlyInstanceOf(WormException.class));
    assertThat(server.count("PutObject")).isEqualTo(1);
    assertThat(server.stored(worm.production, KEY)).hasSize(1);

    server.healthy();
    assertThatThrownBy(() -> port.putIfAbsent(KEY, FIRST))
        .isInstanceOf(WormObjectExistsException.class);
    assertThat(server.stored(worm.production, KEY)).hasSize(1);
  }

  @Test
  void aProviderOutOfReachIsAFailure() {
    WormPort port = worm.conditional();
    server.close();

    // Quem falha primeiro é a listagem de antes da gravação
    assertThatThrownBy(() -> port.putIfAbsent(KEY, FIRST))
        .isExactlyInstanceOf(WormException.class)
        .hasMessage("WORM list_versions failed: status=none code=ConnectException");
    assertThatThrownBy(() -> port.bucketLock(WormEnvironment.PRODUCTION))
        .isExactlyInstanceOf(WormException.class);
  }

  // Lista fixa de operações

  /** Controle da lista: a gravação com retenção explícita, pelo mesmo cliente, é recusada. */
  @Test
  void theFixedListRefusesEveryOtherRequest() {
    try (SimulatedS3 other = SimulatedS3.start(clock).lockedBucket("bucket", "COMPLIANCE", 1)) {
      S3WormProperties.Settings settings =
          new S3WormProperties.Settings(
              other.endpoint(),
              SimulatedS3.REGION,
              "access",
              "secret",
              WriteMode.CONDITIONAL,
              true,
              Duration.ofSeconds(2),
              Duration.ofSeconds(10),
              1,
              Map.of("production", "bucket"));
      try (S3WormClients clients = new S3WormClients(settings)) {
        clients
            .writer()
            .putObject(
                request ->
                    request
                        .bucket("bucket")
                        .key("k")
                        .contentMD5(SimulatedS3.md5(FIRST))
                        .objectLockMode(ObjectLockMode.COMPLIANCE)
                        .objectLockRetainUntilDate(START.plus(Duration.ofDays(2))),
                RequestBody.fromBytes(FIRST));
        clients.reader().listObjectsV2(request -> request.bucket("bucket"));
        clients.reader().deleteObject(request -> request.bucket("bucket").key("k"));
        String version = other.stored("bucket", "k").getFirst();
        assertThatThrownBy(() ->
                clients
                    .reader()
                    .deleteObject(request -> request.bucket("bucket").key("k").versionId(version)))
            .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() ->
                clients
                    .reader()
                    .putObjectRetention(request ->
                        request
                            .bucket("bucket")
                            .key("k")
                            .versionId(version)
                            .retention(
                                retention -> retention.mode("COMPLIANCE").retainUntilDate(START))))
            .isInstanceOf(RuntimeException.class);
        clients.reader().createBucket(request -> request.bucket("created"));
      }

      assertThat(other.requests())
          .extracting(SimulatedS3.Request::operation)
          .containsExactly(
              "PutObject",
              "ListObjects",
              "DeleteObject",
              "DeleteObjectVersion",
              "PutObjectRetention",
              "CreateBucket");
      assertThat(other.requests()).noneMatch(WormOperations::allowed);
      assertThat(other.requests().getFirst().objectLockHeaders())
          .containsExactly("x-amz-object-lock-mode", "x-amz-object-lock-retain-until-date");
      assertThatThrownBy(() -> WormOperations.assertOnlyAllowed(other.requests()))
          .isInstanceOf(AssertionError.class);
    }
  }
}
