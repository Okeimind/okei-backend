package io.github.okeimind.shared.adapters.tsa;

import static io.github.okeimind.shared.TimestampEnvironment.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;
import io.github.okeimind.shared.TimestampUnavailableException;
import io.github.okeimind.shared.outbound.HostLookup;
import io.github.okeimind.shared.outbound.OutboundClients;
import io.github.okeimind.shared.outbound.OutboundException;
import io.github.okeimind.shared.outbound.OutboundHttp;
import io.github.okeimind.shared.outbound.OutboundPost;
import io.github.okeimind.shared.outbound.OutboundUrl;
import io.github.okeimind.shared.outbound.RefusedUrlException;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A URL da TSA passa pela leitura e pela guarda da saída, as mesmas dos webhooks. */
class TsaEndpointTest {

  private static final String URL = "https://tsa.example.com/tsa";

  private static String anchor;

  @BeforeAll
  static void readAnchor() throws Exception {
    TsaTestPki fixtures = TsaTestPki.get();
    anchor = fixtures.anchorOf(fixtures.production);
  }

  private static TsaEndpoint read(String url, OutboundClients outbound) {
    return TsaEndpoint.read(
        PRODUCTION, new TsaProperties.Endpoint(url, List.of(anchor), null, null, null), outbound);
  }

  private static HostLookup answering(String... addresses) {
    return host -> Arrays.stream(addresses).map(TestOutbound::address).toList();
  }

  @Test
  void publicNameOnPort443IsAccepted() {
    OutboundClients outbound =
        TestOutbound.outsideLocalMode()
            .lookup(answering("93.184.216.34", "2606:2800:220:1:248:1893:25c8:1946"))
            .build();
    assertThat(read(" " + URL + " ", outbound).url().toUri()).hasToString(URL);
  }

  /**
   * A porta da TSA vem da URL dela, e a dos webhooks continua só a da lista: a mesma URL é recusada
   * na leitura do integrador e, lida pela TSA, na conexão do cliente dos webhooks.
   */
  @Test
  void portOfTheTsaUrlIsNotOpenedForWebhooks() {
    String url = "https://tsa.example.com:8443/tsa";
    OutboundClients outbound =
        TestOutbound.outsideLocalMode().lookup(answering("93.184.216.34")).build();
    TsaEndpoint endpoint = read(url, outbound);
    assertThat(endpoint.url().toUri()).hasToString(url);

    assertThatThrownBy(() -> outbound.read(url))
        .isInstanceOfSatisfying(
            RefusedUrlException.class,
            e -> assertThat(e.reason()).isEqualTo(RefusedUrlException.Reason.PORT));
    try (OutboundHttp webhook = outbound.webhook()) {
      assertThatThrownBy(() ->
              webhook.send(
                  new OutboundPost(endpoint.url(), "application/json", Map.of(), new byte[0])))
          .isInstanceOfSatisfying(
              OutboundException.class,
              e -> assertThat(e.reason()).isEqualTo(OutboundException.Reason.PORT));
    }
  }

  /** O cliente da TSA também não vai a outra porta: só às das URLs configuradas. */
  @Test
  void tsaClientReachesOnlyThePortsOfItsUrls() {
    OutboundClients outbound =
        TestOutbound.outsideLocalMode().lookup(answering("93.184.216.34")).build();
    OutboundUrl first = outbound.readConfigured("https://tsa.example.com:8443/tsa");
    OutboundUrl second = outbound.readConfigured("https://tsa.example.com:9443/tsa");
    OutboundUrl onDefault = outbound.readConfigured(URL);

    OutboundClients own = outbound.onPortsOf(List.of(first, second));
    assertThat(own.check(first)).isEmpty();
    assertThat(own.check(second)).isEmpty();
    assertThat(own.check(onDefault)).hasValue(OutboundException.Reason.PORT);
    assertThat(outbound.onPortsOf(List.of()).check(onDefault)).isEmpty();
    assertThat(outbound.onPortsOf(List.of()).check(first)).hasValue(OutboundException.Reason.PORT);
  }

  /** Um endereço recusado na resposta basta, em qualquer posição. */
  @ParameterizedTest
  @CsvSource({
    "93.184.216.34, 10.0.0.1",
    "169.254.169.254, 93.184.216.34",
    "93.184.216.34, 168.63.129.16",
    "93.184.216.34, 2002:5db8:d822::"
  })
  void mixedDnsAnswerIsRefusedAtTheStart(String first, String second) {
    OutboundClients outbound =
        TestOutbound.outsideLocalMode().lookup(answering(first, second)).build();
    assertThatThrownBy(() -> read(URL, outbound))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith("okei.tsa.production.url must not point to")
        .hasNoCause();
  }

  /** O teto de endereços por resposta é o da guarda, também na subida. */
  @Test
  void dnsAnswerWithTooManyAddressesIsRefusedAtTheStart() {
    String[] most = Collections.nCopies(16, "93.184.216.34").toArray(String[]::new);
    String[] tooMany = Collections.nCopies(17, "93.184.216.34").toArray(String[]::new);
    TestOutbound outbound = TestOutbound.outsideLocalMode();
    assertThat(read(URL, outbound.lookup(answering(most)).build()).https()).isTrue();
    assertThatThrownBy(() -> read(URL, outbound.lookup(answering(tooMany)).build()))
        .hasMessageStartingWith("okei.tsa.production.url must not point to");
  }

  /** A falha da TSA conta no rótulo dela, e não no dos webhooks. */
  @Test
  void failuresAreCountedAsTheTsaClient() throws Exception {
    int port;
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.ofLiteral("127.0.0.1"))) {
      port = socket.getLocalPort();
    }
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboundClients outbound = TestOutbound.localMode().registry(registry).build();
    TsaEndpoint endpoint = read("http://127.0.0.1:" + port + "/tsa", outbound);
    Clock clock = Clock.fixed(TsaTestPki.START, ZoneOffset.UTC);
    try (TsaHttpClient client =
        TsaHttpClient.open(PortBuilder.with(clock).properties(), clock, outbound)) {
      assertThatThrownBy(() -> client.post(endpoint, new byte[0]))
          .isInstanceOf(TimestampUnavailableException.class);
    }
    assertThat(registry.get("okei.outbound.failures").counters())
        .filteredOn(counter -> counter.count() > 0)
        .singleElement()
        .satisfies(counter -> assertThat(counter.getId().getTag("client")).isEqualTo("tsa"));
  }

  @ParameterizedTest
  @CsvSource({
    "https://93.184.216.34/tsa, nor use an IP address as the host",
    "https://2130706433/tsa, nor use an IP address as the host",
    "https://tsa.example.internal/tsa, must not point to",
    "https://tsa.example.com:0/tsa, port is not valid",
    "https://tsa.example.com:65536/tsa, port is not valid",
    "https://tsa/tsa, must have a domain name as the host",
    "https://tsa.example.com/tsa#a, must not have a fragment",
    "http://tsa.example.com/tsa, must use https"
  })
  void urlRefusedByTheReaderStopsTheStartWithoutRepeatingIt(String url, String message) {
    OutboundClients outbound =
        TestOutbound.outsideLocalMode().lookup(answering("93.184.216.34")).build();
    assertThatThrownBy(() -> read(url, outbound))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith("okei.tsa.production.url")
        .hasMessageContaining(message)
        .hasMessageNotContaining("example.com")
        .hasMessageNotContaining("93.184")
        .hasNoCause();
  }

  @Test
  void nameThatDoesNotResolveIsRefusedAtTheStart() {
    OutboundClients outbound =
        TestOutbound.outsideLocalMode()
            .lookup(host -> {
              throw new UnknownHostException(host);
            })
            .build();
    assertThatThrownBy(() -> read(URL, outbound))
        .hasMessage("okei.tsa.production.url host could not be resolved")
        .hasNoCause();
  }

  @ParameterizedTest
  @ValueSource(strings = {"http://localhost:28318/tsa", "http://127.0.0.1:28318/tsa"})
  void loopbackNeedsTheReleaseInTheLocalMode(String url) {
    assertThat(read(url, TestOutbound.localMode().build()).https()).isFalse();
    assertThatThrownBy(() -> read(url, TestOutbound.localMode().withoutLoopback().build()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("okei.outbound.allow-loopback");
  }

  /** O adaptador não tem cópia da política, da resolução nem do cliente. */
  @Test
  void theAdapterHasNoAddressRuleResolverOrClientOfItsOwn() {
    JavaClasses adapter =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("io.github.okeimind.shared.adapters.tsa");
    assertThat(adapter.contain(TsaHttpClient.class)).isTrue();
    ArchRuleDefinition.noClasses()
        .should()
        .dependOnClassesThat()
        .haveNameMatching("java\\.net\\.(Inet.*|Socket.*|IDN)")
        .orShould()
        .dependOnClassesThat()
        .resideInAnyPackage("org.apache.hc..", "java.net.http..", "javax.net..")
        .check(adapter);
  }
}
