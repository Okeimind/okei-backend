package io.github.okeimind.shared.adapters.tsa;

import static io.github.okeimind.shared.TimestampEnvironment.PRODUCTION;
import static io.github.okeimind.shared.TimestampEnvironment.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.model.TimestampBinary;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.shared.InvalidTimestampException;
import io.github.okeimind.shared.InvalidTimestampException.Reason;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampException;
import io.github.okeimind.shared.TimestampRejectedException;
import io.github.okeimind.shared.TimestampUnavailableException;
import io.github.okeimind.shared.outbound.AddressPolicy;
import io.github.okeimind.shared.outbound.HostLookup;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.cms.ContentInfo;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.oiw.OIWObjectIdentifiers;
import org.bouncycastle.tsp.TimeStampRequest;
import org.bouncycastle.tsp.TimeStampToken;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Ataques à conferência do carimbo, pela porta e pelo {@code TSPSource} do DSS que ela expõe. A
 * TSA-espiã usa os certificados do {@code okei-devtools} e devolve respostas adulteradas; nenhum
 * token adulterado sai da porta, e cada recusa tem o motivo fixo da conferência que a pegou.
 */
class TimestampAttackIT {

  private static final MutableClock CLOCK = new MutableClock(TsaTestPki.START, ZoneOffset.UTC);

  private static TsaTestPki fixtures;
  private static SpyTsa productionSpy;
  private static SpyTsa sandboxSpy;
  private static TsaTimestampAdapter port;

  /** Por onde o teste chama: a porta ou o TSPSource do DSS que ela expõe. */
  enum Caller {
    PORT,
    DSS_TSP_SOURCE;

    byte[] stamp(TsaTimestampAdapter port, TimestampEnvironment environment, byte[] digest) {
      if (this == PORT) {
        return port.timestamp(environment, "SHA-256", digest).token();
      }
      TimestampBinary binary =
          port.tspSource(environment).getTimeStampResponse(DigestAlgorithm.SHA256, digest);
      return binary.getBytes();
    }
  }

  @BeforeAll
  static void start() {
    fixtures = TsaTestPki.get();
    productionSpy = SpyTsa.http(valid(fixtures.production));
    sandboxSpy = SpyTsa.http(valid(fixtures.sandbox));
    port =
        PortBuilder.with(CLOCK)
            .production(productionSpy.uri(), fixtures.anchorOf(fixtures.production))
            .sandbox(sandboxSpy.uri(), fixtures.anchorOf(fixtures.sandbox))
            .build();
  }

  @AfterAll
  static void stop() {
    port.close();
    productionSpy.close();
    sandboxSpy.close();
  }

  @BeforeEach
  void reset() {
    CLOCK.set(TsaTestPki.START);
    productionSpy.behavior(valid(fixtures.production));
    sandboxSpy.behavior(valid(fixtures.sandbox));
    productionSpy.clear();
    sandboxSpy.clear();
  }

  // Controle: a resposta correta passa pelos dois caminhos

  @ParameterizedTest
  @EnumSource(Caller.class)
  void validTimestampPasses(Caller caller) throws Exception {
    byte[] digest = digest("controle");
    byte[] token = caller.stamp(port, PRODUCTION, digest);
    TimeStampToken parsed = new TimeStampToken(ContentInfo.getInstance(token));
    assertThat(parsed.getTimeStampInfo().getMessageImprintDigest()).isEqualTo(digest);
  }

  // Carimbo de outra TSA

  static Stream<Arguments> foreignTimestamps() {
    TsaTestPki pki = TsaTestPki.get();
    return Stream.of(
        Arguments.of(
            "TSA de outra AC", signedBy(TsaTestPki.tsaOf(pki.other)), Reason.UNTRUSTED_TSA),
        Arguments.of(
            "certificado de selo da mesma AC, sem timeStamping",
            signedBy(TsaTestPki.signerOf(pki.production, pki.production.seal())),
            Reason.INVALID_TSA_CERTIFICATE),
        Arguments.of(
            "TSA da mesma AC com timeStamping não crítico",
            signedBy(TsaTestPki.signerOf(pki.production, pki.nonCriticalEkuTsa)),
            Reason.INVALID_TSA_CERTIFICATE),
        Arguments.of(
            "TSA da mesma AC vencida no genTime",
            signedBy(TsaTestPki.signerOf(pki.production, pki.expiredTsa)),
            Reason.INVALID_TSA_CERTIFICATE),
        Arguments.of(
            "TSA do sandbox apresentada em production",
            signedBy(TsaTestPki.tsaOf(pki.sandbox)),
            Reason.UNTRUSTED_TSA),
        Arguments.of(
            "assinatura com um byte alterado",
            (Function<TimeStampRequest, byte[]>)
                request ->
                    TokenMinter.withSignatureByteFlipped(
                        TokenMinter.granted(
                            TsaTestPki.tsaOf(pki.production), request, CLOCK.instant())),
            Reason.INVALID_SIGNATURE),
        Arguments.of(
            "cadeia embutida trocada pela de outra AC",
            (Function<TimeStampRequest, byte[]>)
                request ->
                    TokenMinter.withCertificates(
                        TokenMinter.granted(
                            TsaTestPki.tsaOf(pki.production), request, CLOCK.instant()),
                        List.of(
                            pki.production.tsa().certificate(),
                            pki.other.intermediate().certificate(),
                            pki.other.root().certificate())),
            Reason.UNTRUSTED_TSA),
        Arguments.of(
            "certificados embutidos trocados pelos de outra TSA",
            (Function<TimeStampRequest, byte[]>)
                request ->
                    TokenMinter.withCertificates(
                        TokenMinter.granted(
                            TsaTestPki.tsaOf(pki.production), request, CLOCK.instant()),
                        pki.other.chainOf(pki.other.tsa())),
            Reason.UNTRUSTED_TSA));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("foreignTimestamps")
  void timestampFromAnotherTsaIsRefused(
      String attack, Function<TimeStampRequest, byte[]> responder, Reason reason) {
    productionSpy.behavior(SpyTsa.reply(responder));
    for (Caller caller : Caller.values()) {
      assertRefused(caller, PRODUCTION, reason);
    }
  }

  @Test
  void productionTimestampPresentedInSandboxIsRefused() {
    sandboxSpy.behavior(valid(fixtures.production));
    for (Caller caller : Caller.values()) {
      assertRefused(caller, SANDBOX, Reason.UNTRUSTED_TSA);
    }
  }

  // Política aceita

  @Test
  void timestampUnderAnotherPolicyIsRefusedWhenThePolicyIsConfigured() throws Exception {
    try (TsaTimestampAdapter withPolicy =
        PortBuilder.with(CLOCK)
            .environment(
                PRODUCTION,
                new TsaProperties.Endpoint(
                    productionSpy.uri().toString(),
                    List.of(fixtures.anchorOf(fixtures.production)),
                    null,
                    null,
                    TokenMinter.POLICY))
            .build()) {
      for (Caller caller : Caller.values()) {
        productionSpy.behavior(valid(fixtures.production));
        byte[] token = caller.stamp(withPolicy, PRODUCTION, digest("política certa"));
        assertThat(
                new TimeStampToken(ContentInfo.getInstance(token)).getTimeStampInfo().getPolicy())
            .hasToString(TokenMinter.POLICY);

        productionSpy.behavior(withFields(fields -> fields.withPolicy("2.999.9.9")));
        assertRefused(
            caller, withPolicy, PRODUCTION, digest("outra política"), Reason.POLICY_MISMATCH);
      }
    }
  }

  @Test
  void timestampUnderAnotherPolicyIsAcceptedWithoutAConfiguredPolicy() {
    productionSpy.behavior(withFields(fields -> fields.withPolicy("2.999.9.9")));
    for (Caller caller : Caller.values()) {
      assertThat(caller.stamp(port, PRODUCTION, digest("sem política"))).isNotEmpty();
    }
  }

  // Nonce diferente

  @Test
  void nonceOfAnotherRequestIsRefused() {
    AtomicReference<BigInteger> previous = new AtomicReference<>();
    productionSpy.behavior(
        SpyTsa.reply(request -> {
          BigInteger other = previous.getAndSet(request.getNonce());
          TokenMinter.Fields fields =
              TokenMinter.Fields.echo(request, CLOCK.instant())
                  .withNonce(other == null ? BigInteger.TEN : other);
          return TokenMinter.granted(TsaTestPki.tsaOf(fixtures.production), fields);
        }));
    for (Caller caller : Caller.values()) {
      assertRefused(caller, PRODUCTION, Reason.NONCE_MISMATCH);
      assertRefused(caller, PRODUCTION, Reason.NONCE_MISMATCH);
    }
  }

  @Test
  void missingNonceIsRefused() {
    productionSpy.behavior(withFields(fields -> fields.withNonce(null)));
    for (Caller caller : Caller.values()) {
      assertRefused(caller, PRODUCTION, Reason.NONCE_MISMATCH);
    }
  }

  @Test
  void nonceOffByOneIsRefused() {
    productionSpy.behavior(
        withFields(fields -> fields.withNonce(fields.nonce().add(BigInteger.ONE))));
    for (Caller caller : Caller.values()) {
      assertRefused(caller, PRODUCTION, Reason.NONCE_MISMATCH);
    }
  }

  @Test
  void replayOfAnEarlierValidResponseForTheSameDigestIsRefused() {
    byte[] digest = digest("repetição");
    AtomicReference<byte[]> first = new AtomicReference<>();
    productionSpy.behavior(
        SpyTsa.reply(request -> {
          byte[] fresh =
              TokenMinter.granted(TsaTestPki.tsaOf(fixtures.production), request, CLOCK.instant());
          return first.compareAndSet(null, fresh) ? fresh : first.get();
        }));

    Caller.PORT.stamp(port, PRODUCTION, digest);
    for (Caller caller : Caller.values()) {
      assertRefused(caller, PRODUCTION, digest, Reason.NONCE_MISMATCH);
    }
  }

  @Test
  void tenThousandRequestsNeverRepeatANonce() throws Exception {
    productionSpy.behavior(SpyTsa.reply(request -> TokenMinter.status(2, 1 << 2, null)));
    int total = 10_000;
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Future<?>> calls = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        calls.add(
            pool.submit(() -> {
              for (int j = 0; j < total / 8; j++) {
                try {
                  port.timestamp(PRODUCTION, "SHA-256", new byte[32]);
                } catch (TimestampRejectedException expected) {
                  // a espiã recusa para responder rápido
                }
              }
              return null;
            }));
      }
      for (Future<?> call : calls) {
        call.get(5, TimeUnit.MINUTES);
      }
    } finally {
      pool.shutdownNow();
    }
    Set<BigInteger> nonces = new HashSet<>();
    productionSpy.received().forEach(r -> nonces.add(r.timestampRequest().getNonce()));
    assertThat(productionSpy.received()).hasSize(total);
    assertThat(nonces).hasSize(total).doesNotContainNull();
    assertThat(nonces)
        .allSatisfy(nonce -> assertThat(nonce.bitLength()).isGreaterThanOrEqualTo(64));
  }

  // Hash diferente

  @Test
  void validTokenOverAnotherDigestIsRefused() {
    productionSpy.behavior(
        withFields(fields -> fields.withDigest(fields.digestAlgorithm(), digest("outro"))));
    for (Caller caller : Caller.values()) {
      assertRefused(caller, PRODUCTION, Reason.MESSAGE_IMPRINT_MISMATCH);
    }
  }

  @Test
  void sameDigestUnderAnotherAlgorithmIsRefused() {
    for (ASN1ObjectIdentifier algorithm :
        List.of(OIWObjectIdentifiers.idSHA1, NISTObjectIdentifiers.id_sha512)) {
      productionSpy.behavior(withFields(fields -> fields.withDigest(algorithm, fields.digest())));
      for (Caller caller : Caller.values()) {
        assertRefused(caller, PRODUCTION, Reason.MESSAGE_IMPRINT_MISMATCH);
      }
    }
    productionSpy.behavior(
        withFields(fields ->
            fields.withDigest(
                OIWObjectIdentifiers.idSHA1, java.util.Arrays.copyOf(fields.digest(), 20))));
    assertRefused(Caller.PORT, PRODUCTION, Reason.MESSAGE_IMPRINT_MISMATCH);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 7, 128, 255})
  void digestWithOneBitFlippedIsRefused(int bit) {
    productionSpy.behavior(
        withFields(fields -> {
          byte[] flipped = fields.digest().clone();
          flipped[bit / 8] ^= (byte) (1 << (bit % 8));
          return fields.withDigest(fields.digestAlgorithm(), flipped);
        }));
    for (Caller caller : Caller.values()) {
      assertRefused(caller, PRODUCTION, Reason.MESSAGE_IMPRINT_MISMATCH);
    }
  }

  /**
   * 50 chamadas simultâneas, cada uma com o próprio resumo. A espiã espera as 50, responde em ordem
   * embaralhada e troca as respostas de duas delas: as duas saem recusadas e as outras 48 recebem o
   * carimbo do próprio resumo.
   */
  @ParameterizedTest
  @EnumSource(Caller.class)
  void fiftyConcurrentCallsEachGetTheirOwnTimestampOrAnError(Caller caller) throws Exception {
    int calls = 50;
    List<byte[]> digests = new ArrayList<>();
    for (int i = 0; i < calls; i++) {
      digests.add(digest("concorrente " + caller + " " + i));
    }
    int swappedA = 7;
    int swappedB = 31;
    CountDownLatch allArrived = new CountDownLatch(calls);
    Map<Integer, TimeStampRequest> requests = new ConcurrentHashMap<>();
    List<Integer> order = new ArrayList<>();
    for (int i = 0; i < calls; i++) {
      order.add(i);
    }
    Collections.shuffle(order);
    List<Semaphore> turns = new ArrayList<>();
    for (int i = 0; i < calls; i++) {
      turns.add(new Semaphore(0));
    }
    productionSpy.behavior((exchange, received) -> {
      TimeStampRequest request = received.timestampRequest();
      int index = indexOf(digests, request.getMessageImprintDigest());
      requests.put(index, request);
      allArrived.countDown();
      allArrived.await(30, TimeUnit.SECONDS);
      int position = order.indexOf(index);
      turns.get(position).acquire();
      int answerFor = index == swappedA ? swappedB : index == swappedB ? swappedA : index;
      byte[] body =
          TokenMinter.granted(
              TsaTestPki.tsaOf(fixtures.production), requests.get(answerFor), CLOCK.instant());
      SpyTsa.send(exchange, 200, "application/timestamp-reply", body);
      if (position + 1 < calls) {
        turns.get(position + 1).release();
      }
    });
    ExecutorService pool = Executors.newFixedThreadPool(calls);
    try {
      List<Future<Object>> results = new ArrayList<>();
      for (int i = 0; i < calls; i++) {
        byte[] digest = digests.get(i);
        results.add(
            pool.submit(() -> {
              try {
                return caller.stamp(port, PRODUCTION, digest);
              } catch (TimestampException e) {
                return e;
              }
            }));
      }
      allArrived.await(60, TimeUnit.SECONDS);
      turns.getFirst().release();
      for (int i = 0; i < calls; i++) {
        Object result = results.get(i).get(60, TimeUnit.SECONDS);
        if (i == swappedA || i == swappedB) {
          assertThat(result)
              .as("chamada %d", i)
              .isInstanceOfSatisfying(
                  InvalidTimestampException.class,
                  e -> assertThat(e.kind()).isEqualTo(Reason.MESSAGE_IMPRINT_MISMATCH));
        } else {
          assertThat(result).as("chamada %d", i).isInstanceOf(byte[].class);
          TimeStampToken token = new TimeStampToken(ContentInfo.getInstance((byte[]) result));
          assertThat(token.getTimeStampInfo().getMessageImprintDigest())
              .as("chamada %d", i)
              .isEqualTo(digests.get(i));
        }
      }
    } finally {
      pool.shutdownNow();
    }
  }

  // Ambientes, credenciais e redirecionamento

  @Test
  void eachEnvironmentReachesOnlyItsOwnTsa() {
    Caller.PORT.stamp(port, SANDBOX, digest("sandbox"));
    assertThat(sandboxSpy.received()).hasSize(1);
    assertThat(productionSpy.received()).isEmpty();

    Caller.PORT.stamp(port, PRODUCTION, digest("production"));
    assertThat(productionSpy.received()).hasSize(1);
    assertThat(sandboxSpy.received()).hasSize(1);
  }

  @Test
  void credentialsGoOnlyToTheConfiguredHttpsTsa() {
    TestTls tls = TestTls.get();
    String password = "senha-" + new BigInteger(64, new java.security.SecureRandom()).toString(36);
    try (SpyTsa production = SpyTsa.https(tls.server, valid(fixtures.production));
        SpyTsa sandbox = SpyTsa.https(tls.server, valid(fixtures.sandbox));
        TsaTimestampAdapter withCredentials =
            PortBuilder.with(CLOCK)
                .environment(
                    PRODUCTION,
                    PortBuilder.withCredentials(
                        production.uri(), "okei", password, fixtures.anchorOf(fixtures.production)))
                .sandbox(sandbox.uri(), fixtures.anchorOf(fixtures.sandbox))
                .build()) {
      withCredentials.timestamp(PRODUCTION, "SHA-256", digest("credencial"));
      withCredentials.timestamp(SANDBOX, "SHA-256", digest("sem credencial"));

      String expected =
          "Basic "
              + java.util.Base64.getEncoder()
                  .encodeToString(
                      ("okei:" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      assertThat(production.received())
          .singleElement()
          .extracting(SpyTsa.Received::authorization)
          .isEqualTo(expected);
      assertThat(sandbox.received())
          .singleElement()
          .extracting(SpyTsa.Received::authorization)
          .isNull();
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {301, 302, 303, 307, 308})
  void redirectIsNotFollowedAndTheTargetSeesNoRequestNorCredential(int status) {
    TestTls tls = TestTls.get();
    String password = "senha-" + new BigInteger(64, new java.security.SecureRandom()).toString(36);
    try (SpyTsa target = SpyTsa.https(tls.server, valid(fixtures.production));
        SpyTsa redirecting =
            SpyTsa.https(
                tls.server,
                SpyTsa.status(status, Map.of("Location", target.uri().toString()), new byte[0]));
        TsaTimestampAdapter withCredentials =
            PortBuilder.with(CLOCK)
                .environment(
                    PRODUCTION,
                    PortBuilder.withCredentials(
                        redirecting.uri(),
                        "okei",
                        password,
                        fixtures.anchorOf(fixtures.production)))
                .build()) {
      TimestampException failure = TimestampFailureIT.invoke(withCredentials, PRODUCTION);

      assertThat(failure)
          .isInstanceOfSatisfying(
              TimestampUnavailableException.class,
              e -> assertThat(e.kind()).isEqualTo(TimestampUnavailableException.Reason.REDIRECT));
      assertThat(redirecting.received()).hasSize(1);
      assertThat(target.received()).isEmpty();
    }
  }

  // Guarda de endereço na conexão (DNS rebinding)

  /**
   * O resolvedor alterna, a cada consulta, um IP público (documentação, sem rota) e o {@code
   * 127.0.0.1}, onde a espiã tem um certificado válido para o nome e responde com carimbo válido.
   * Com a guarda de fora de local e teste, nenhuma chamada chega à espiã, nem com a credencial.
   */
  @Test
  void dnsRebindingNeverTakesTheConnectionToAnInternalAddress() throws Exception {
    TestTls tls = TestTls.get();
    AtomicInteger lookups = new AtomicInteger();
    InetAddress publicAddress = InetAddress.getByName("203.0.113.7");
    InetAddress internal = InetAddress.getByName("127.0.0.1");
    HostLookup rebinding =
        host -> {
          if (!host.equals(TestTls.REBINDING_HOST)) {
            throw new UnknownHostException("unknown");
          }
          return List.of(lookups.getAndIncrement() % 2 == 0 ? publicAddress : internal);
        };
    try (SpyTsa internalTsa = SpyTsa.https(tls.server, valid(fixtures.production));
        TsaTimestampAdapter guarded =
            PortBuilder.with(CLOCK)
                .environment(
                    PRODUCTION,
                    PortBuilder.withCredentials(
                        internalTsa.uri(TestTls.REBINDING_HOST),
                        "okei",
                        "senha-" + UUID.randomUUID(),
                        fixtures.anchorOf(fixtures.production)))
                .outsideLocalAndTest()
                .ports(internalTsa.port())
                .resolver(rebinding)
                .approvedAddress(address ->
                    address.equals(publicAddress) || AddressPolicy.publicOnly().test(address))
                .connectTimeout(Duration.ofMillis(300))
                .readTimeout(Duration.ofMillis(600))
                .build()) {
      List<String> reasons = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        reasons.add(TimestampFailureIT.invoke(guarded, PRODUCTION).reason());
      }

      assertThat(internalTsa.received()).isEmpty();
      assertThat(reasons).contains("blocked_address").doesNotContain("ok");
      assertThat(lookups.get()).as("uma consulta na subida e uma por conexão").isGreaterThan(6);
    }
  }

  /**
   * A conexão vai exatamente ao endereço aprovado. Aqui a política aprova só o {@code 127.0.0.1}, e
   * o {@code ::1} faz o papel do endereço interno, com outra espiã na mesma porta: quando o nome
   * resolve para o aprovado, só a espiã dele recebe o pedido; quando uma conexão nova resolve para
   * o interno, ninguém recebe.
   */
  @Test
  void connectionGoesExactlyToTheApprovedAddress() throws Exception {
    TestTls tls = TestTls.get();
    InetAddress approved = InetAddress.getByName("127.0.0.1");
    InetAddress internal = InetAddress.getByName("::1");
    AtomicReference<List<InetAddress>> answer = new AtomicReference<>(List.of(approved));
    try (SpyTsa approvedTsa = SpyTsa.https(tls.server, valid(fixtures.production));
        SpyTsa internalTsa =
            SpyTsa.https(
                tls.server,
                valid(fixtures.production),
                new InetSocketAddress(internal, approvedTsa.port()));
        TsaTimestampAdapter pinned =
            PortBuilder.with(CLOCK)
                .production(
                    approvedTsa.uri(TestTls.PINNED_HOST), fixtures.anchorOf(fixtures.production))
                .resolver(host -> answer.get())
                .approvedAddress(approved::equals)
                .build()) {
      for (int i = 0; i < 3; i++) {
        pinned.timestamp(PRODUCTION, "SHA-256", digest("fixado " + i));
      }
      // Conexão nova, sem a do pool: a conexão já aberta continua presa ao endereço aprovado.
      answer.set(List.of(internal));
      TimestampException blocked;
      try (TsaTimestampAdapter fresh =
          PortBuilder.with(CLOCK)
              .production(
                  approvedTsa.uri(TestTls.PINNED_HOST), fixtures.anchorOf(fixtures.production))
              .resolver(host -> answer.get())
              .approvedAddress(approved::equals)
              .build()) {
        blocked = TimestampFailureIT.invoke(fresh, PRODUCTION);
      }

      assertThat(approvedTsa.received()).hasSize(3);
      assertThat(internalTsa.received()).isEmpty();
      assertThat(blocked)
          .isInstanceOfSatisfying(
              TimestampUnavailableException.class,
              e ->
                  assertThat(e.kind())
                      .isEqualTo(TimestampUnavailableException.Reason.BLOCKED_ADDRESS));
    }
  }

  /**
   * Resposta de DNS com um endereço aprovado e um interno, em qualquer ordem: a tentativa inteira é
   * recusada e nenhuma das duas espiãs, na mesma porta, recebe conexão.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void dnsAnswerMixingAnApprovedAndAnInternalAddressRefusesTheAttempt(boolean approvedFirst)
      throws Exception {
    TestTls tls = TestTls.get();
    InetAddress approved = InetAddress.getByName("127.0.0.1");
    InetAddress internal = InetAddress.getByName("::1");
    List<InetAddress> answer =
        approvedFirst ? List.of(approved, internal) : List.of(internal, approved);
    try (SpyTsa approvedTsa = SpyTsa.https(tls.server, valid(fixtures.production));
        SpyTsa internalTsa =
            SpyTsa.https(
                tls.server,
                valid(fixtures.production),
                new InetSocketAddress(internal, approvedTsa.port()));
        TsaTimestampAdapter port =
            PortBuilder.with(CLOCK)
                .production(
                    approvedTsa.uri(TestTls.PINNED_HOST), fixtures.anchorOf(fixtures.production))
                .resolver(host -> answer)
                .approvedAddress(approved::equals)
                .build()) {
      TimestampException failure = TimestampFailureIT.invoke(port, PRODUCTION);

      assertThat(failure)
          .isInstanceOfSatisfying(
              TimestampUnavailableException.class,
              e ->
                  assertThat(e.kind())
                      .isEqualTo(TimestampUnavailableException.Reason.BLOCKED_ADDRESS));
      assertThat(approvedTsa.received()).isEmpty();
      assertThat(internalTsa.received()).isEmpty();
    }
  }

  /** O TLS confere o nome da URL, e não o IP aprovado: nome fora do certificado não conecta. */
  @Test
  void tlsIsCheckedAgainstTheHostnameOfTheUrl() throws Exception {
    InetAddress approved = InetAddress.getByName("127.0.0.1");
    try (SpyTsa spy = SpyTsa.https(TestTls.get().server, valid(fixtures.production));
        TsaTimestampAdapter port =
            PortBuilder.with(CLOCK)
                .production(
                    spy.uri("tsa-sem-certificado.test"), fixtures.anchorOf(fixtures.production))
                .resolver(host -> List.of(approved))
                .approvedAddress(approved::equals)
                .build()) {
      TimestampException failure = TimestampFailureIT.invoke(port, PRODUCTION);

      assertThat(failure)
          .isInstanceOfSatisfying(
              TimestampUnavailableException.class,
              e ->
                  assertThat(e.kind())
                      .isEqualTo(TimestampUnavailableException.Reason.CONNECTION_FAILED));
      assertThat(spy.received()).isEmpty();
    }
  }

  // Apoio

  private static void assertRefused(
      Caller caller, TimestampEnvironment environment, Reason reason) {
    assertRefused(caller, environment, digest("alvo " + System.nanoTime()), reason);
  }

  private static void assertRefused(
      Caller caller, TimestampEnvironment environment, byte[] digest, Reason reason) {
    assertRefused(caller, port, environment, digest, reason);
  }

  private static void assertRefused(
      Caller caller,
      TsaTimestampAdapter target,
      TimestampEnvironment environment,
      byte[] digest,
      Reason reason) {
    try {
      caller.stamp(target, environment, digest);
      fail("%s: o carimbo adulterado passou", caller);
    } catch (InvalidTimestampException e) {
      assertThat(e.kind()).as(caller.name()).isEqualTo(reason);
      assertThat(e.retryable()).isFalse();
    } catch (Throwable e) {
      fail("%s: a porta deixou escapar %s", caller, e.getClass().getName());
    }
  }

  static SpyTsa.Behavior valid(TestPki pki) {
    return SpyTsa.reply(
        request -> TokenMinter.granted(TsaTestPki.tsaOf(pki), request, CLOCK.instant()));
  }

  private static Function<TimeStampRequest, byte[]> signedBy(TokenMinter.Signer signer) {
    return request -> TokenMinter.granted(signer, request, CLOCK.instant());
  }

  private static SpyTsa.Behavior withFields(
      Function<TokenMinter.Fields, TokenMinter.Fields> change) {
    return SpyTsa.reply(request ->
        TokenMinter.granted(
            TsaTestPki.tsaOf(fixtures.production),
            change.apply(TokenMinter.Fields.echo(request, CLOCK.instant()))));
  }

  static byte[] digest(String text) {
    try {
      return MessageDigest.getInstance("SHA-256")
          .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static int indexOf(List<byte[]> digests, byte[] digest) {
    for (int i = 0; i < digests.size(); i++) {
      if (MessageDigest.isEqual(digests.get(i), digest)) {
        return i;
      }
    }
    throw new IllegalStateException("unknown digest");
  }
}
