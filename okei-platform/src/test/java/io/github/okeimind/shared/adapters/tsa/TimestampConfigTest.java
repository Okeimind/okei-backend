package io.github.okeimind.shared.adapters.tsa;

import static io.github.okeimind.shared.TimestampEnvironment.PRODUCTION;
import static io.github.okeimind.shared.TimestampEnvironment.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.shared.StoredTimestampCheck;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.outbound.AddressPolicy;
import io.github.okeimind.shared.outbound.HostLookup;
import io.github.okeimind.shared.outbound.OutboundAutoConfiguration;
import io.github.okeimind.shared.outbound.OutboundClients;
import io.github.okeimind.shared.outbound.OutboundException;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.util.unit.DataSize;

/**
 * Configuração da TSA por ambiente: valores padrão, guarda de URL e de credenciais, âncoras em PEM,
 * isolamento entre ambientes e presença do bean só nos perfis {@code worker} e {@code seal}.
 */
class TimestampConfigTest {

  private static final Clock CLOCK = Clock.fixed(TsaTestPki.START, ZoneOffset.UTC);

  /** Resolução de nomes falsa: só os nomes daqui resolvem. */
  private static final HostLookup RESOLVER =
      host -> {
        Map<String, String> names =
            Map.of(
                "tsa.example.com", "93.184.216.34",
                "internal.example.com", "10.1.2.3",
                "metadata.example.com", "169.254.169.254");
        String address = names.get(host);
        if (address == null) {
          if (host.matches("[0-9.]+") || host.contains(":")) {
            return List.of(InetAddress.getByName(host));
          }
          throw new UnknownHostException("unknown");
        }
        return List.of(InetAddress.getByName(address));
      };

  private static String anchor;
  private static String canary;

  @BeforeAll
  static void fixtures() {
    TsaTestPki pki = TsaTestPki.get();
    anchor = pki.anchorOf(pki.production);
    canary = "canario" + new BigInteger(64, new SecureRandom()).toString(36);
  }

  @Test
  void defaultsFollowTheArchitectureValues() {
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(OutboundAutoConfiguration.class, TsaAutoConfiguration.class))
        .withBean(Clock.class, () -> CLOCK)
        .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("worker", "test"))
        .withPropertyValues(
            "okei.environment=test",
            "okei.outbound.allow-loopback=true",
            "okei.tsa.production.url=http://localhost:28318/tsa",
            "okei.tsa.production.trust-anchors=" + anchor)
        .run(context -> {
          TsaProperties properties = context.getBean(TsaProperties.class);
          assertThat(properties.maxSkew()).isEqualTo(Duration.ofMinutes(5));
          assertThat(properties.connectTimeout()).isEqualTo(Duration.ofSeconds(5));
          assertThat(properties.readTimeout()).isEqualTo(Duration.ofSeconds(10));
          assertThat(properties.maxLookups()).isEqualTo(32);
          assertThat(properties.maxConnections()).isEqualTo(128);
          assertThat(properties.maxResponseSize()).isEqualTo(DataSize.ofKilobytes(256));
          assertThat(context.getBean(TsaTimestampAdapter.class).configuredEnvironments())
              .containsExactly(PRODUCTION);
        });
  }

  // Tetos dos prazos e dos recursos

  /** O teto exato vale; um passo acima, só no modo local. */
  @ParameterizedTest
  @CsvSource({
    "connect-timeout, 10s, 10001ms, 10s",
    "read-timeout, 30s, 30001ms, 30s",
    "max-lookups, 64, 65, 64",
    "max-connections, 256, 257, 256"
  })
  void valueAboveTheCeilingIsRefusedOutsideTheLocalMode(
      String name, String ceiling, String above, String text) {
    String property = "okei.tsa." + name;
    create(property, ceiling, false).close();
    create(property, above, true).close();
    assertThatThrownBy(() -> create(property, above, false))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            "Refusing to start: "
                + property
                + " must be at most "
                + text
                + " outside the local mode");
  }

  @ParameterizedTest
  @CsvSource({"max-lookups, 0", "max-connections, 1"})
  void clientWithoutRoomForACallIsRefused(String name, String value) {
    assertThatThrownBy(() -> create("okei.tsa." + name, value, true))
        .rootCause()
        .hasMessageStartingWith("okei.tsa." + name + " must be");
  }

  @ParameterizedTest
  @ValueSource(strings = {"connect-timeout", "read-timeout"})
  void timeoutTooLongToCountIsRefusedAlsoInTheLocalMode(String name) {
    String property = "okei.tsa." + name;
    create(property, "1d", true).close();
    for (String value : List.of("86400001ms", "110000d", "PT2562047788015215H")) {
      assertThatThrownBy(() -> create(property, value, true))
          .rootCause()
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage(property + " must be at most 1 day");
    }
  }

  private static TsaTimestampAdapter create(String property, String value, boolean localOrTest) {
    TsaProperties properties =
        new Binder(
                new MapConfigurationPropertySource(
                    Map.of(
                        property,
                        value,
                        "okei.tsa.production.url",
                        "https://tsa.example.com/tsa",
                        "okei.tsa.production.trust-anchors",
                        anchor)))
            .bind("okei.tsa", TsaProperties.class)
            .get();
    return TsaTimestampAdapter.create(
        properties, CLOCK, new SimpleMeterRegistry(), outbound(localOrTest));
  }

  // Guarda de URL fora dos ambientes local e de teste

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://tsa.example.com/tsa",
        "https://127.0.0.1/tsa",
        "https://localhost/tsa",
        "https://api.localhost/tsa",
        "https://[::1]/tsa",
        "https://10.0.0.5/tsa",
        "https://172.16.4.4/tsa",
        "https://192.168.1.1/tsa",
        "https://169.254.169.254/tsa",
        "https://100.64.0.1/tsa",
        "https://0.0.0.0/tsa",
        "https://[fd00::1]/tsa",
        "https://[fe80::1]/tsa",
        "https://[::ffff:10.0.0.1]/tsa",
        "https://internal.example.com/tsa",
        "https://metadata.example.com/tsa",
        "https://unresolvable.example.com/tsa",
        "ftp://tsa.example.com/tsa",
        "tsa.example.com/tsa",
        "https:///tsa"
      })
  void outsideLocalAndTestOnlyPublicHttpsIsAccepted(String url) {
    String withCanary = url.replace("/tsa", "/tsa/" + canary);
    assertThatThrownBy(() -> read(endpoint(withCanary, null, null), false))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith("okei.tsa.production")
        .hasMessageNotContaining(canary)
        .hasMessageNotContaining(url);
  }

  @Test
  void publicHttpsIsAcceptedOutsideLocalAndTest() {
    TsaEndpoint endpoint = read(endpoint("https://tsa.example.com/tsa", null, null), false);
    assertThat(endpoint.url().toUri()).isEqualTo(URI.create("https://tsa.example.com/tsa"));
    assertThat(endpoint.https()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://okei:%s@tsa.example.com/tsa",
        "https://%s@tsa.example.com/tsa",
        "http://okei:%s@localhost:28318/tsa"
      })
  void urlWithUserAndPasswordIsRefusedWithoutRepeatingIt(String template) {
    String url = template.formatted(canary);
    for (boolean local : new boolean[] {true, false}) {
      assertThatThrownBy(() -> read(endpoint(url, null, null), local))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("must not carry credentials")
          .hasMessageNotContaining(canary);
    }
  }

  // Ambientes local e de teste

  @ParameterizedTest
  @ValueSource(
      strings = {"http://localhost:28318/tsa", "http://127.0.0.1:1/tsa", "http://[::1]:1/tsa"})
  void httpOnTheLoopbackIsAcceptedInLocalAndTest(String url) {
    assertThat(read(endpoint(url, null, null), true).https()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"http://tsa.example.com/tsa", "http://10.0.0.5/tsa"})
  void httpOutsideTheLoopbackIsRefusedEvenInLocalAndTest(String url) {
    assertThatThrownBy(() -> read(endpoint(url, null, null), true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("loopback");
  }

  // Credenciais

  @Test
  void credentialsAreRefusedOverHttp() {
    assertThatThrownBy(() -> read(endpoint("http://localhost:28318/tsa", "okei", canary), true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("only over https")
        .hasMessageNotContaining(canary);
  }

  @Test
  void credentialsOverHttpsBecomeABasicHeader() {
    TsaEndpoint endpoint = read(endpoint("https://tsa.example.com/tsa", "okei", canary), false);
    assertThat(endpoint.authorization()).startsWith("Basic ");
    assertThat(endpoint.toString()).doesNotContain(canary).doesNotContain("tsa.example.com");
  }

  @Test
  void userAndPasswordGoTogether() {
    assertThatThrownBy(() -> read(endpoint("https://tsa.example.com/tsa", "okei", null), false))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> read(endpoint("https://tsa.example.com/tsa", null, canary), false))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageNotContaining(canary);
    assertThatThrownBy(() -> read(endpoint("https://tsa.example.com/tsa", "ok:ei", canary), false))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageNotContaining(canary);
  }

  @Test
  void passwordNeverAppearsInTheTextOfTheConfiguration() {
    TsaProperties.Endpoint endpoint =
        endpoint("https://tsa.example.com/tsa/" + canary, "usuario" + canary, canary);
    TsaProperties properties =
        new TsaProperties(
            Duration.ofMinutes(5),
            Duration.ofSeconds(5),
            Duration.ofSeconds(10),
            32,
            128,
            DataSize.ofKilobytes(256),
            Duration.ofMinutes(10),
            endpoint,
            null);
    assertThat(endpoint.toString()).doesNotContain(canary);
    assertThat(properties.toString()).doesNotContain(canary);
  }

  // Âncoras e política

  @Test
  void trustAnchorsAreRequiredAndRead() {
    assertThatThrownBy(() ->
            read(
                new TsaProperties.Endpoint(
                    "https://tsa.example.com/tsa", List.of(), null, null, null),
                false))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("trust-anchors is required");
    assertThatThrownBy(() ->
            read(
                new TsaProperties.Endpoint(
                    "https://tsa.example.com/tsa",
                    List.of("file:/nao/existe/" + canary + ".pem"),
                    null,
                    null,
                    null),
                false))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not found")
        .hasMessageNotContaining(canary);
    assertThatThrownBy(() ->
            read(
                new TsaProperties.Endpoint(
                    "https://tsa.example.com/tsa",
                    List.of("classpath:application.yml"),
                    null,
                    null,
                    null),
                false))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not a PEM certificate");
  }

  @Test
  void optionalAnchorThatDoesNotExistIsSkippedButOneAnchorIsRequired() {
    TsaEndpoint endpoint =
        read(
            new TsaProperties.Endpoint(
                "https://tsa.example.com/tsa",
                List.of("optional:file:/nao/existe.pem", anchor),
                null,
                null,
                null),
            false);
    assertThat(endpoint.trustAnchors()).hasSize(1);
    assertThatThrownBy(() ->
            read(
                new TsaProperties.Endpoint(
                    "https://tsa.example.com/tsa",
                    List.of("optional:file:/nao/existe.pem"),
                    null,
                    null,
                    null),
                false))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("no certificate could be read");
  }

  @Test
  void acceptedPolicyMustBeAnOid() {
    assertThatThrownBy(() ->
            read(
                new TsaProperties.Endpoint(
                    "https://tsa.example.com/tsa", List.of(anchor), null, null, "politica"),
                false))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("accepted-policy");
    assertThat(
            read(
                    new TsaProperties.Endpoint(
                        "https://tsa.example.com/tsa", List.of(anchor), null, null, "2.999.1.1"),
                    false)
                .acceptedPolicy())
        .hasToString("2.999.1.1");
  }

  @Test
  void environmentWithoutAnyValueIsNotConfigured() {
    assertThat(TsaEndpoint.read(SANDBOX, null, outbound(false))).isNull();
    assertThat(
            TsaEndpoint.read(
                SANDBOX, new TsaProperties.Endpoint(null, null, null, null, null), outbound(false)))
        .isNull();
    assertThatThrownBy(() ->
            TsaEndpoint.read(
                SANDBOX,
                new TsaProperties.Endpoint(null, List.of(anchor), null, null, null),
                outbound(false)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("okei.tsa.sandbox.url is required");
  }

  // Perfis

  @ParameterizedTest
  @ValueSource(strings = {"api", "validator"})
  void apiAndValidatorHaveNoPortAndNeedNoTsaProperties(String profile) {
    runner(profile)
        .withPropertyValues("okei.tsa.production.url=http://tsa.example.com/tsa")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(TimestampPort.class);
          assertThat(context).doesNotHaveBean(StoredTimestampCheck.class);
          assertThat(context).doesNotHaveBean(TsaProperties.class);
        });
  }

  /** A conferência do carimbo guardado, sem rede, existe só no {@code worker}. */
  @ParameterizedTest
  @CsvSource({"worker, true", "seal, false"})
  void onlyTheWorkerHasTheStoredStampCheck(String profile, boolean present) {
    runner(profile)
        .withPropertyValues(
            "okei.tsa.sandbox.url=https://tsa.example.com/tsa",
            "okei.tsa.sandbox.trust-anchors=" + anchor)
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(TimestampPort.class);
          assertThat(context.getBeansOfType(StoredTimestampCheck.class)).hasSize(present ? 1 : 0);
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"worker", "seal"})
  void workerAndSealHaveThePort(String profile) {
    runner(profile)
        .withPropertyValues(
            "okei.tsa.sandbox.url=https://tsa.example.com/tsa",
            "okei.tsa.sandbox.trust-anchors=" + anchor)
        .run(context -> assertThat(context).hasSingleBean(TimestampPort.class));
  }

  @ParameterizedTest
  @ValueSource(strings = {"worker", "seal"})
  void workerAndSealOutsideLocalDoNotStartWithoutTsaConfiguration(String profile) {
    runner(profile)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("configure okei.tsa.production or okei.tsa.sandbox"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"worker", "seal"})
  void workerAndSealOutsideLocalDoNotStartWithAnHttpTsa(String profile) {
    runner(profile)
        .withPropertyValues(
            "okei.tsa.production.url=http://tsa.example.com/tsa/" + canary,
            "okei.tsa.production.trust-anchors=" + anchor)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("must use https")
                .hasMessageNotContaining(canary));
  }

  @Test
  void theApplicationInTheWorkerProfileDoesNotStartWithoutTsaConfiguration() {
    SpringApplicationBuilder application =
        new SpringApplicationBuilder(OkeiApplication.class)
            .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
            .profiles("worker")
            .initializers(KeystoreTestSupport.inMemoryKms())
            .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
            .web(WebApplicationType.NONE);
    assertThatThrownBy(() -> application.run().close())
        .rootCause()
        .hasMessageContaining("configure okei.tsa.production or okei.tsa.sandbox");
  }

  // IPv4 embutido em IPv6 e faixas reservadas

  /** Cada forma aponta para 127.0.0.1 ou para 169.254.169.254 (metadados da nuvem). */
  @ParameterizedTest(name = "{0}: {1}")
  @CsvSource({
    "NAT64 para 127.0.0.1, 64:ff9b::7f00:1",
    "NAT64 para 169.254.169.254, 64:ff9b::a9fe:a9fe",
    "NAT64 local para 127.0.0.1, 64:ff9b:1:7f00:0:100::",
    "NAT64 local para 169.254.169.254, 64:ff9b:1:a9fe:a9:fe00::",
    "6to4 para 127.0.0.1, 2002:7f00:1::",
    "6to4 para 169.254.169.254, 2002:a9fe:a9fe::",
    "IPv4-compatível para 127.0.0.1, ::7f00:1",
    "IPv4-compatível para 169.254.169.254, ::a9fe:a9fe",
    "Teredo com cliente 127.0.0.1, 2001:0:cb00:7107::80ff:fffe",
    "Teredo com cliente 169.254.169.254, 2001:0:cb00:7107::5601:5601",
    "Teredo com servidor 127.0.0.1, 2001:0:7f00:1::34ff:8ef8",
    "Teredo com servidor 169.254.169.254, 2001:0:a9fe:a9fe::34ff:8ef8",
    "IPv4 mapeado para 169.254.169.254, ::ffff:a9fe:a9fe",
    "198.18.0.0/15, 198.18.0.1",
    "192.0.0.0/24, 192.0.0.8",
    "240.0.0.0/4, 240.0.0.1",
    "broadcast, 255.255.255.255",
    "6to4 com IPv4 público, 2002:5db8:d822::",
    "Teredo com IPv4 público, 2001:0:5db8:d822::34ff:8ef8",
    "NAT64 com IPv4 público, 64:ff9b::5db8:d822",
    "IPv4-compatível com IPv4 público, ::5db8:d822",
    "relé 6to4, 192.88.99.1"
  })
  void embeddedInternalIpv4IsRefusedAtStartupAndOnEachConnection(String form, String literal)
      throws Exception {
    InetAddress address = InetAddress.getByName(literal);
    assertThat(AddressPolicy.publicOnly().test(address)).as(form).isFalse();

    String host = literal.contains(":") ? "[" + literal + "]" : literal;
    assertThatThrownBy(() -> read(endpoint("https://" + host + "/tsa", null, null), false))
        .as(form)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("must not point to a loopback, link-local or private address");

    assertThat(check(address)).as(form).hasValue(OutboundException.Reason.BLOCKED_ADDRESS);
  }

  @ParameterizedTest(name = "{0}: {1}")
  @CsvSource({"IPv4 público, 93.184.216.34", "IPv6 global, 2606:4700::1111"})
  void publicAddressOfEachFamilyIsAccepted(String form, String literal) throws Exception {
    InetAddress address = InetAddress.getByName(literal);
    assertThat(AddressPolicy.publicOnly().test(address)).as(form).isTrue();
    assertThat(check(address)).as(form).isEmpty();
  }

  // Modo local: perfil local ou test e okei.environment local ou test, os dois juntos

  @ParameterizedTest(name = "okei.environment={0}, perfis {1}")
  @CsvSource({
    "local, worker local",
    "test, worker test",
    "local, worker test",
    "test, worker local",
    "local, seal local",
    "test, seal test"
  })
  void httpOnTheLoopbackStartsOnlyInLocalMode(String okeiEnvironment, String profiles) {
    localModeRunner(okeiEnvironment, profiles.split(" "))
        .withPropertyValues("okei.outbound.allow-loopback=true")
        .run(context -> assertThat(context).hasSingleBean(TimestampPort.class));
  }

  /** Sem a liberação do loopback, nem o modo local aceita a TSA em loopback. */
  @Test
  void loopbackTsaInLocalModeNeedsTheRelease() {
    localModeRunner("test", "worker", "test")
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("okei.outbound.allow-loopback"));
  }

  @ParameterizedTest(name = "okei.environment={0}, perfis {1}")
  @CsvSource({
    "local, worker",
    "test, worker",
    "local, seal",
    "test, seal",
    "production, worker",
    "production, worker local",
    "production, worker test",
    "sandbox, seal test",
    ", worker",
    ", worker local",
    ", seal test"
  })
  void anyOtherCombinationKeepsTheGuardsAndRefusesToStart(String okeiEnvironment, String profiles) {
    localModeRunner(okeiEnvironment, profiles.split(" "))
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("must use https outside the local and test environments"));
  }

  /**
   * O perfil {@code worker} com {@code okei.environment=local} e sem o perfil {@code local} é uma
   * combinação parcial: a guarda global recusa a subida antes de a TSA ser lida.
   */
  @Test
  void theApplicationInTheWorkerProfileWithEnvironmentLocalButWithoutTheLocalProfileRefusesHttp() {
    SpringApplicationBuilder application =
        new SpringApplicationBuilder(OkeiApplication.class)
            .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
            .profiles("worker")
            .web(WebApplicationType.NONE);
    assertThatThrownBy(() ->
            application
                .run(
                    "--okei.environment=local",
                    "--okei.tsa.production.url=http://127.0.0.1:1/tsa",
                    "--okei.tsa.production.trust-anchors=" + anchor)
                .close())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            "okei.environment is 'local', but neither the local nor the test profile is active");
  }

  // Apoio

  private static ApplicationContextRunner localModeRunner(
      String okeiEnvironment, String... profiles) {
    ApplicationContextRunner runner =
        new ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(OutboundAutoConfiguration.class, TsaAutoConfiguration.class))
            .withBean(Clock.class, () -> CLOCK)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withInitializer(context -> context.getEnvironment().setActiveProfiles(profiles))
            .withPropertyValues(
                "okei.tsa.production.url=http://127.0.0.1:1/tsa",
                "okei.tsa.production.trust-anchors=" + anchor);
    return okeiEnvironment == null
        ? runner
        : runner.withPropertyValues("okei.environment=" + okeiEnvironment);
  }

  private static ApplicationContextRunner runner(String profile) {
    return new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(OutboundAutoConfiguration.class, TsaAutoConfiguration.class))
        .withBean(Clock.class, () -> CLOCK)
        .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
        .withBean(HostLookup.class, () -> RESOLVER)
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profile));
  }

  private static TsaProperties.Endpoint endpoint(String url, String username, String password) {
    return new TsaProperties.Endpoint(url, List.of(anchor), username, password, null);
  }

  private static OutboundClients outbound(boolean localOrTest) {
    TestOutbound outbound =
        localOrTest ? TestOutbound.localMode() : TestOutbound.outsideLocalMode();
    return outbound.lookup(RESOLVER).build();
  }

  /** A guarda da conexão com o nome resolvendo só para o endereço dado. */
  private static Optional<OutboundException.Reason> check(InetAddress address) {
    OutboundClients clients =
        TestOutbound.outsideLocalMode().lookup(name -> List.of(address)).build();
    return clients.check(clients.read("https://tsa.example.com/tsa"));
  }

  private static TsaEndpoint read(TsaProperties.Endpoint endpoint, boolean localOrTest) {
    TsaEndpoint read = TsaEndpoint.read(PRODUCTION, endpoint, outbound(localOrTest));
    assertThat(read).isNotNull();
    return read;
  }
}
