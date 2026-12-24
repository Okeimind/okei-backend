package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.devtools.PkiOptions;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.devtools.TestPkiGenerator;
import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.net.URI;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Qual certificado de selo cada ambiente aceita. A subida é a de verdade, e em todos os casos da
 * tabela a âncora da cadeia está na lista: quem decide é a marca de AC de teste.
 */
class SealSignerAnchorIT {

  private static final String PRODUCTION = "okei.signer.anchors.production-file";
  private static final String SANDBOX = "okei.signer.anchors.sandbox-file";
  private static final String WRONG_CA =
      "Refusing to start: the seal certificate chain comes from a CA that this environment does not"
          + " accept";

  @TempDir Path temp;
  private static final Map<String, TestCa.Issued> SEALS = new HashMap<>();
  private static X509Certificate unrelated;

  @BeforeAll
  static void issue() {
    SEALS.put("none", SignerRig.seal(TestCa.Marker.NONE));
    for (String origin : List.of("okei-devtools", "okei-integration", "okei-sandbox")) {
      SEALS.put(origin, SignerRig.seal(TestCa.Marker.of(origin)));
    }
    SEALS.put("okei-other", SignerRig.seal(TestCa.Marker.of("okei-other")));
    SEALS.put("OKEI-SANDBOX", SignerRig.seal(TestCa.Marker.of("OKEI-SANDBOX")));
    SEALS.put("empty", SignerRig.seal(new TestCa.Marker(new byte[0], false)));
    for (String origin : List.of("okei-devtools", "okei-integration", "okei-sandbox")) {
      byte[] text = origin.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
      // O texto sem o DER em volta, e o UTF8String com um byte sobrando.
      SEALS.put("raw " + origin, SignerRig.seal(new TestCa.Marker(text, false)));
      byte[] longer = java.util.Arrays.copyOf(TestCa.Marker.of(origin).value(), text.length + 3);
      SEALS.put("trailing " + origin, SignerRig.seal(new TestCa.Marker(longer, false)));
    }
    unrelated = TestCa.root("Outra raiz", TestCa.Marker.NONE).certificate();
  }

  private SignerRig rig(String environment, SealEnvironment tenant, TestCa.Issued seal) {
    SignerRig rig = new SignerRig(tenant, temp, seal);
    rig.properties.put("okei.environment", environment);
    if (!List.of("local", "test").contains(environment)) {
      rig.properties.remove("okei.signer.profiles");
    }
    rig.certificates(other(tenant), unrelated);
    return rig;
  }

  private static String own(SealEnvironment tenant) {
    return tenant == SealEnvironment.PRODUCTION ? PRODUCTION : SANDBOX;
  }

  private static String other(SealEnvironment tenant) {
    return tenant == SealEnvironment.PRODUCTION ? SANDBOX : PRODUCTION;
  }

  /** Ambiente, tenant e a única origem aceita, por literal. */
  private static final List<String[]> TABLE =
      List.of(
          new String[] {"local", "PRODUCTION", "okei-devtools"},
          new String[] {"local", "SANDBOX", "okei-devtools"},
          new String[] {"test", "PRODUCTION", "okei-devtools"},
          new String[] {"test", "SANDBOX", "okei-devtools"},
          new String[] {"integration", "PRODUCTION", "okei-integration"},
          new String[] {"integration", "SANDBOX", "okei-integration"},
          new String[] {"staging", "PRODUCTION", "none"},
          new String[] {"staging", "SANDBOX", "okei-sandbox"},
          new String[] {"production", "PRODUCTION", "none"},
          new String[] {"production", "SANDBOX", "okei-sandbox"});

  static Stream<Arguments> table() {
    return TABLE.stream()
        .flatMap(row ->
            SEALS.keySet().stream()
                .sorted()
                .map(origin ->
                    Arguments.of(
                        row[0], SealEnvironment.valueOf(row[1]), origin, origin.equals(row[2]))));
  }

  @ParameterizedTest(name = "{0}, {1}, marca [{2}]: aceito={3}")
  @MethodSource("table")
  void originTable(String environment, SealEnvironment tenant, String origin, boolean accepted) {
    SignerRig rig = rig(environment, tenant, SEALS.get(origin));

    if (accepted) {
      assertThatCode(() -> rig.open().close()).doesNotThrowAnyException();
    } else {
      assertThatThrownBy(() -> rig.open().close())
          .isInstanceOf(StartupRefusedException.class)
          .hasMessage(WRONG_CA);
    }
  }

  /** Basta um certificado da cadeia: a marca só na raiz, só na intermediária ou só na folha. */
  @ParameterizedTest
  @CsvSource({"true, false, false", "false, true, false", "false, false, true"})
  void oneMarkedCertificateInTheChainIsRefusedInProduction(
      boolean root, boolean intermediate, boolean leaf) {
    TestCa.Issued seal =
        TestCa.root("Raiz", mark(root))
            .intermediate("Intermediária", mark(intermediate))
            .issue(TestCa.Leaf.seal(mark(leaf)));
    SignerRig rig = rig("production", SealEnvironment.PRODUCTION, seal);

    assertThatThrownBy(rig::open).hasMessage(WRONG_CA);
  }

  /** O contrário no sandbox: a cadeia toda precisa da marca. */
  @ParameterizedTest
  @CsvSource({"false, true, true", "true, false, true", "true, true, false"})
  void oneUnmarkedCertificateInTheChainIsRefusedInTheSandbox(
      boolean root, boolean intermediate, boolean leaf) {
    TestCa.Issued seal =
        TestCa.root("Raiz", mark(root))
            .intermediate("Intermediária", mark(intermediate))
            .issue(TestCa.Leaf.seal(mark(leaf)));
    SignerRig rig = rig("production", SealEnvironment.SANDBOX, seal);

    assertThatThrownBy(rig::open).hasMessage(WRONG_CA);
  }

  private static TestCa.Marker mark(boolean marked) {
    return marked ? TestCa.Marker.of("okei-sandbox") : TestCa.Marker.NONE;
  }

  /** A âncora que não veio no PKCS#12 também é conferida. */
  @Test
  void aMarkedAnchorOutsideThePkcs12IsRefusedInProduction() {
    TestCa.Issued full =
        TestCa.root("Raiz", mark(true))
            .intermediate("Intermediária", mark(false))
            .issue(TestCa.Leaf.seal(mark(false)));
    TestCa.Issued withoutRoot = new TestCa.Issued(full.keys(), full.chain().subList(0, 2));
    SignerRig rig = rig("production", SealEnvironment.PRODUCTION, withoutRoot);
    rig.certificates(PRODUCTION, full.chain().getLast());

    assertThatThrownBy(rig::open).hasMessage(WRONG_CA);
  }

  @Test
  void theRealDevtoolsSealStartsLocallyAndNeverInProduction() {
    TestPki pki =
        TestPkiGenerator.generate(
            new PkiOptions(
                Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC),
                URI.create("http://127.0.0.1:1")));
    TestCa.Issued seal =
        new TestCa.Issued(
            new KeyPair(pki.seal().certificate().getPublicKey(), pki.seal().privateKey()),
            List.of(
                pki.seal().certificate(),
                pki.intermediate().certificate(),
                pki.root().certificate()));

    assertThatCode(() -> rig("local", SealEnvironment.PRODUCTION, seal).open().close())
        .doesNotThrowAnyException();
    for (String environment : List.of("integration", "staging", "production")) {
      for (SealEnvironment tenant : SealEnvironment.values()) {
        assertThatThrownBy(() -> rig(environment, tenant, seal).open())
            .as(environment + " " + tenant)
            .hasMessage(WRONG_CA);
      }
    }
  }

  // Lista de permissão

  @ParameterizedTest
  @EnumSource(SealEnvironment.class)
  void aChainThatDoesNotReachTheListIsRefused(SealEnvironment tenant) {
    String origin = tenant == SealEnvironment.PRODUCTION ? "none" : "okei-sandbox";
    SignerRig rig = rig("production", tenant, SEALS.get(origin));
    rig.certificates(own(tenant), SignerRig.seal(TestCa.Marker.NONE).chain().getLast());

    assertThatThrownBy(rig::open)
        .isInstanceOf(StartupRefusedException.class)
        .hasMessage(
            "Refusing to start: the seal certificate chain does not reach a trust anchor in "
                + own(tenant));
  }

  /** Mesmo nome e mesma marca, outra chave: o nome do titular nunca decide. */
  @Test
  void anAnchorWithTheSameNameAndAnotherKeyIsRefused() {
    SignerRig rig = rig("production", SealEnvironment.SANDBOX, SEALS.get("okei-sandbox"));
    rig.certificates(
        SANDBOX, TestCa.root("AC Raiz TESTE", TestCa.Marker.of("okei-sandbox")).certificate());

    assertThatThrownBy(rig::open).hasMessageContaining("does not reach a trust anchor");
  }

  @ParameterizedTest
  @ValueSource(strings = {"local", "integration", "production"})
  void aMissingOrEmptyListOfTheInstanceIsRefused(String environment) {
    for (SealEnvironment tenant : SealEnvironment.values()) {
      SignerRig rig = rig(environment, tenant, SEALS.get("okei-devtools"));
      String refusal = "Refusing to start: " + own(tenant) + " has no trust anchor";
      rig.properties.remove(own(tenant));
      assertThatThrownBy(rig::open).hasMessage(refusal);
      rig.certificates(own(tenant));
      assertThatThrownBy(rig::open).hasMessage(refusal);
    }
  }

  @ParameterizedTest
  @EnumSource(SealEnvironment.class)
  void bothListsAreRequiredOutsideLocalTestAndIntegration(SealEnvironment tenant) {
    String origin = tenant == SealEnvironment.PRODUCTION ? "none" : "okei-sandbox";
    for (String environment : List.of("staging", "production")) {
      SignerRig rig = rig(environment, tenant, SEALS.get(origin));
      rig.properties.remove(other(tenant));
      assertThatThrownBy(rig::open)
          .hasMessage("Refusing to start: " + other(tenant) + " has no trust anchor");
      rig.certificates(other(tenant));
      assertThatThrownBy(rig::open)
          .hasMessage("Refusing to start: " + other(tenant) + " has no trust anchor");
    }
  }

  @ParameterizedTest
  @CsvSource({"local, okei-devtools", "test, okei-devtools", "integration, okei-integration"})
  void theOtherListIsOptionalInLocalTestAndIntegration(String environment, String origin) {
    for (SealEnvironment tenant : SealEnvironment.values()) {
      SignerRig rig = rig(environment, tenant, SEALS.get(origin));
      rig.properties.remove(other(tenant));

      assertThatCode(() -> rig.open().close()).doesNotThrowAnyException();
    }
  }

  @ParameterizedTest
  @CsvSource({
    "local, okei-devtools, okei-devtools",
    "integration, okei-integration, okei-integration",
    "production, none, okei-sandbox"
  })
  void anAnchorInBothListsIsRefused(String environment, String production, String sandbox) {
    for (SealEnvironment tenant : SealEnvironment.values()) {
      TestCa.Issued seal = SEALS.get(tenant == SealEnvironment.PRODUCTION ? production : sandbox);
      SignerRig rig = rig(environment, tenant, seal);
      rig.certificates(other(tenant), unrelated, seal.chain().getLast());

      assertThatThrownBy(rig::open)
          .hasMessage(
              "Refusing to start: " + PRODUCTION + " and " + SANDBOX + " share a trust anchor");
    }
  }

  /** A mesma AC com outro certificado também é interseção. */
  @Test
  void theSameCaKeyInAnotherCertificateIsStillAnIntersection() {
    TestCa root = TestCa.root("Raiz", TestCa.Marker.NONE);
    SignerRig rig =
        rig(
            "production",
            SealEnvironment.PRODUCTION,
            root.issue(TestCa.Leaf.seal(TestCa.Marker.NONE)));
    rig.certificates(SANDBOX, root.reissued("Raiz renovada"));

    assertThatThrownBy(rig::open).hasMessageContaining("share a trust anchor");
  }

  /** Âncora vencida e renovada, com o mesmo nome e a mesma chave; a intermediária não muda. */
  private record Renewal(X509Certificate expired, X509Certificate renewed, TestCa.Issued seal) {

    static Renewal of(TestCa.Marker marker) {
      TestCa root =
          TestCa.root("Raiz", marker, TestCa.NOT_BEFORE, SignerRig.NOW.minus(Duration.ofDays(1)));
      X509Certificate renewed =
          root.reissued("Raiz", marker, SignerRig.NOW.minus(Duration.ofDays(30)), TestCa.NOT_AFTER);
      return new Renewal(
          root.certificate(),
          renewed,
          root.intermediate("Intermediária", marker).issue(TestCa.Leaf.seal(marker)));
    }

    /** O PKCS#12 sem raiz, com a vencida ou com a renovada. */
    List<TestCa.Issued> packages() {
      List<X509Certificate> below = seal.chain().subList(0, 2);
      return List.of(
          new TestCa.Issued(seal.keys(), below),
          seal,
          new TestCa.Issued(seal.keys(), List.of(below.get(0), below.get(1), renewed)));
    }
  }

  /** O validador do JDK, com as duas na mão, escolhia uma sem ordem fixa: daí as repetições. */
  @ParameterizedTest
  @EnumSource(SealEnvironment.class)
  void anExpiredAnchorDoesNotHideTheRenewedOne(SealEnvironment tenant) {
    Renewal renewal =
        Renewal.of(
            tenant == SealEnvironment.PRODUCTION
                ? TestCa.Marker.NONE
                : TestCa.Marker.of("okei-sandbox"));
    for (TestCa.Issued seal : renewal.packages()) {
      SignerRig rig = rig("production", tenant, seal);
      for (int i = 0; i < 10; i++) {
        rig.certificates(own(tenant), renewal.expired(), renewal.renewed());
        assertThatCode(() -> rig.open().close()).doesNotThrowAnyException();
        rig.certificates(own(tenant), renewal.renewed(), renewal.expired());
        assertThatCode(() -> rig.open().close()).doesNotThrowAnyException();
      }
    }
  }

  @Test
  void onlyTheExpiredAnchorIsRefusedEveryTime() {
    Renewal renewal = Renewal.of(TestCa.Marker.NONE);
    for (TestCa.Issued seal : renewal.packages()) {
      SignerRig rig = rig("production", SealEnvironment.PRODUCTION, seal);
      rig.certificates(PRODUCTION, renewal.expired());
      for (int i = 0; i < 5; i++) {
        assertThatThrownBy(rig::open)
            .isInstanceOf(StartupRefusedException.class)
            .hasMessageContaining("must be within their validity");
      }
    }
  }

  /** O que sobra na cadeia não ajuda nem escapa da marca. */
  @Test
  void aMarkedCertificateOutsideThePathIsStillRefusedInProduction() {
    Renewal renewal = Renewal.of(TestCa.Marker.NONE);
    X509Certificate marked = TestCa.root("Raiz", mark(true)).certificate();
    List<X509Certificate> chain =
        List.of(renewal.seal().chain().get(0), renewal.seal().chain().get(1), marked);
    SignerRig rig =
        rig(
            "production",
            SealEnvironment.PRODUCTION,
            new TestCa.Issued(renewal.seal().keys(), chain));
    rig.certificates(PRODUCTION, renewal.renewed());

    assertThatThrownBy(rig::open).hasMessage(WRONG_CA);
  }

  /** Um certificado que se declara a própria âncora não tem caminho nenhum abaixo dela. */
  @Test
  void aSealThatIsItsOwnAnchorIsRefused() {
    TestCa.Marker marker = TestCa.Marker.of("okei-sandbox");
    TestCa own = TestCa.root("Selo", marker);
    SignerRig rig = rig("production", SealEnvironment.SANDBOX, own.issued());

    assertThatThrownBy(rig::open).hasMessageContaining("does not reach a trust anchor");
  }

  private static TestCa.Issued sealUntil(Instant notAfter) {
    TestCa.Marker marker = TestCa.Marker.of("okei-devtools");
    return TestCa.root("Raiz", marker).issue(TestCa.Leaf.seal(marker).expiringAt(notAfter));
  }

  /**
   * A validade é vista no relógio injetado. As datas partem do relógio do sistema, e os dois
   * discordam nos dois sentidos em qualquer dia em que o teste rode.
   */
  @Test
  void theValidityOfTheSealCertificateFollowsTheInjectedClock() {
    Instant now = Instant.now();
    SignerRig expired =
        rig("local", SealEnvironment.SANDBOX, sealUntil(now.plus(Duration.ofDays(1))));
    expired.clock.set(now.plus(Duration.ofDays(2)));
    assertThatThrownBy(expired::open).hasMessageContaining("does not reach a trust anchor");

    SignerRig valid =
        rig("local", SealEnvironment.SANDBOX, sealUntil(now.minus(Duration.ofDays(1))));
    valid.clock.set(now.minus(Duration.ofDays(2)));
    assertThatCode(() -> valid.open().close()).doesNotThrowAnyException();
  }

  /** O OID por literal também do lado de quem confere. */
  @Test
  void theMarkerIsReadByTheReservedOid() {
    X509Certificate marked = SEALS.get("okei-sandbox").certificate();

    assertThat(marked.getExtensionValue("2.25.129685407192893312866876761888538411758"))
        .isEqualTo(HexFormat.of().parseHex("040e0c0c6f6b65692d73616e64626f78"));
    assertThat(TestMarkerReader.isMarked(marked)).isTrue();
    assertThat(TestMarkerReader.isMarked(SEALS.get("none").certificate())).isFalse();
  }
}
