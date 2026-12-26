package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.Reader;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Properties;
import org.bouncycastle.asn1.cmp.PKIStatus;
import org.bouncycastle.tsp.TSPAlgorithms;
import org.bouncycastle.tsp.TimeStampRequest;
import org.bouncycastle.tsp.TimeStampRequestGenerator;
import org.bouncycastle.tsp.TimeStampResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Comandos {@code generate} e {@code serve} do jar. */
class DevPkiMainTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-11T13:15:30Z"), ZoneOffset.UTC);

  @TempDir Path temp;

  private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
  private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
  private final PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
  private final PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);

  private static int freePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    }
  }

  @Test
  void generateIsIdempotentWithoutForce() throws Exception {
    Path dir = temp.resolve("pki");

    assertThat(DevPkiMain.generate(dir, 18319, false, CLOCK, out)).isZero();
    byte[] caKeyStore = Files.readAllBytes(dir.resolve(PkiStore.CA_PKCS12));
    String password = Files.readString(dir.resolve(PkiStore.PASSWORD_FILE));

    assertThat(DevPkiMain.generate(dir, 18319, false, CLOCK, out)).isZero();
    assertThat(Files.readAllBytes(dir.resolve(PkiStore.CA_PKCS12))).isEqualTo(caKeyStore);
    assertThat(Files.readString(dir.resolve(PkiStore.PASSWORD_FILE))).isEqualTo(password);
    assertThat(outBytes.toString(StandardCharsets.UTF_8)).contains("nada a fazer");

    assertThat(DevPkiMain.generate(dir, 18319, true, CLOCK, out)).isZero();
    assertThat(Files.readAllBytes(dir.resolve(PkiStore.CA_PKCS12))).isNotEqualTo(caKeyStore);
  }

  @Test
  void generateWritesTheCrlPortIntoTheCertificates() throws Exception {
    Path dir = temp.resolve("pki");

    DevPkiMain.generate(dir, 20555, false, CLOCK, out);

    assertThat(PkiStore.read(dir).crlBaseUri()).isEqualTo(URI.create("http://localhost:20555"));
  }

  @Test
  void runGeneratesIntoTheDirectoryGivenOnTheCommandLine() {
    Path dir = temp.resolve("pki");

    int exit =
        DevPkiMain.run(
            new String[] {"generate", "--dir", dir.toString(), "--crl-port", "20556"}, out, err);

    assertThat(exit).isZero();
    assertThat(PkiStore.exists(dir)).isTrue();
  }

  @Test
  void runRefusesUnknownCommandsAndOptions() {
    assertThat(DevPkiMain.run(new String[0], out, err)).isEqualTo(2);
    assertThat(DevPkiMain.run(new String[] {"sign"}, out, err)).isEqualTo(2);
    assertThat(DevPkiMain.run(new String[] {"generate", "--crl-port", "0"}, out, err)).isEqualTo(2);
    assertThat(DevPkiMain.run(new String[] {"generate", "--crl-port", "abc"}, out, err))
        .isEqualTo(2);
    assertThat(DevPkiMain.run(new String[] {"generate", "--tsa-port", "18318"}, out, err))
        .isEqualTo(2);
    assertThat(DevPkiMain.run(new String[] {"generate", "--dir"}, out, err)).isEqualTo(2);
    assertThat(errBytes.toString(StandardCharsets.UTF_8)).contains("uso:");
  }

  @Test
  void defaultsStayInsideTheLocalDirectoryAndOffTheCommonPorts() {
    assertThat(DevPkiMain.DEFAULT_DIR.startsWith(Path.of(".okei-local"))).isTrue();
    assertThat(DevPkiMain.DEFAULT_TSA_PORT)
        .isNotIn(80, 443, 8080, 8443, 5432, 9000)
        .isGreaterThan(1024);
    assertThat(DevPkiMain.DEFAULT_CRL_PORT)
        .isNotIn(80, 443, 8080, 8443, 5432, 9000)
        .isGreaterThan(1024);
  }

  @Test
  void serveAnswersCrlAndTimestampRequestsFromTheStoredMaterial() throws Exception {
    Path dir = temp.resolve("pki");
    int crlPort = freePort();
    DevPkiMain.generate(dir, crlPort, false, CLOCK, out);

    try (DevPkiMain.RunningServers servers = DevPkiMain.serve(dir, 0, CLOCK);
        HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<byte[]> crl =
          client.send(
              HttpRequest.newBuilder(
                      servers.crlBaseUri().resolve(CrlPublisher.INTERMEDIATE_CRL_PATH))
                  .build(),
              HttpResponse.BodyHandlers.ofByteArray());

      TimeStampRequest request =
          new TimeStampRequestGenerator()
              .generate(
                  TSPAlgorithms.SHA256,
                  MessageDigest.getInstance("SHA-256").digest(new byte[] {9}),
                  BigInteger.TEN);
      HttpResponse<byte[]> reply =
          client.send(
              HttpRequest.newBuilder(servers.tsaUri())
                  .header("Content-Type", DevPkiHttpServer.TIMESTAMP_QUERY)
                  .POST(HttpRequest.BodyPublishers.ofByteArray(request.getEncoded()))
                  .build(),
              HttpResponse.BodyHandlers.ofByteArray());

      assertThat(servers.crlBaseUri().getPort()).isEqualTo(crlPort);
      assertThat(crl.statusCode()).isEqualTo(200);
      assertThat(reply.statusCode()).isEqualTo(200);
      assertThat(reply.headers().firstValue("Content-Type"))
          .hasValue(DevPkiHttpServer.TIMESTAMP_REPLY);
      TimeStampResponse response = new TimeStampResponse(reply.body());
      response.validate(request);
      assertThat(response.getStatus()).isEqualTo(PKIStatus.GRANTED);
    }
  }

  @Test
  void tsaEndpointRefusesOtherMethodsAndContentTypes() throws Exception {
    Path dir = temp.resolve("pki");
    DevPkiMain.generate(dir, freePort(), false, CLOCK, out);

    try (DevPkiMain.RunningServers servers = DevPkiMain.serve(dir, 0, CLOCK);
        HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<Void> get =
          client.send(
              HttpRequest.newBuilder(servers.tsaUri()).GET().build(),
              HttpResponse.BodyHandlers.discarding());
      HttpResponse<Void> wrongType =
          client.send(
              HttpRequest.newBuilder(servers.tsaUri())
                  .header("Content-Type", "application/octet-stream")
                  .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[] {1}))
                  .build(),
              HttpResponse.BodyHandlers.discarding());

      assertThat(get.statusCode()).isEqualTo(405);
      assertThat(get.headers().firstValue("Allow")).hasValue("POST");
      assertThat(wrongType.statusCode()).isEqualTo(415);
    }
  }

  private static String storedCrlBaseUrl(Path dir) throws Exception {
    Properties properties = new Properties();
    try (Reader in = Files.newBufferedReader(dir.resolve(PkiStore.PROPERTIES_FILE))) {
      properties.load(in);
    }
    return properties.getProperty("crl.base-url");
  }

  @Test
  void withoutOptionsTheCertificatesPointToLocalhost() throws Exception {
    Path dir = temp.resolve("pki");

    assertThat(DevPkiMain.run(new String[] {"generate", "--dir", dir.toString()}, out, err))
        .isZero();

    TestPki pki = PkiStore.read(dir);
    assertThat(pki.crlBaseUri()).isEqualTo(URI.create("http://localhost:18319"));
    assertThat(storedCrlBaseUrl(dir)).isEqualTo("http://localhost:18319");
    assertThat(TestPkiGeneratorTest.crlUrls(pki.seal().certificate()))
        .containsExactly("http://localhost:18319/crl/intermediate.crl");
  }

  @Test
  void crlHostGoesIntoTheCertificatesAndTheProperties() throws Exception {
    Path dir = temp.resolve("pki");

    int exit =
        DevPkiMain.run(
            new String[] {"generate", "--dir", dir.toString(), "--crl-host", "okei-devtools"},
            out,
            err);

    assertThat(exit).as(errBytes.toString(StandardCharsets.UTF_8)).isZero();
    TestPki pki = PkiStore.read(dir);
    assertThat(storedCrlBaseUrl(dir)).isEqualTo("http://okei-devtools:18319");
    assertThat(TestPkiGeneratorTest.crlUrls(pki.intermediate().certificate()))
        .containsExactly("http://okei-devtools:18319/crl/root.crl");
    for (IssuedCertificate leaf :
        new IssuedCertificate[] {pki.seal(), pki.revokedSeal(), pki.tsa()}) {
      assertThat(TestPkiGeneratorTest.crlUrls(leaf.certificate()))
          .containsExactly("http://okei-devtools:18319/crl/intermediate.crl");
    }
  }

  @Test
  void crlHostAcceptsIpLiterals() throws Exception {
    DevPkiMain.generate(temp.resolve("v4"), "10.0.0.7", 18319, false, CLOCK, out);
    DevPkiMain.generate(temp.resolve("v6"), "::1", 18319, false, CLOCK, out);

    assertThat(storedCrlBaseUrl(temp.resolve("v4"))).isEqualTo("http://10.0.0.7:18319");
    assertThat(storedCrlBaseUrl(temp.resolve("v6"))).isEqualTo("http://[::1]:18319");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://okei-devtools",
        "okei-devtools:18319",
        "okei-devtools/crl",
        "okei_devtools",
        "-okei",
        "okei-",
        "okei..devtools",
        "300.1.1.1",
        "1.2.3",
        "[::1]",
        ""
      })
  void invalidCrlHostExitsWithUsage(String host) {
    Path dir = temp.resolve("pki");

    int exit =
        DevPkiMain.run(
            new String[] {"generate", "--dir", dir.toString(), "--crl-host", host}, out, err);

    assertThat(exit).isEqualTo(2);
    assertThat(errBytes.toString(StandardCharsets.UTF_8)).contains("uso:");
    assertThat(dir).doesNotExist();
  }

  @Test
  void existingMaterialWithAnotherCrlUrlIsKeptAndReported() throws Exception {
    Path dir = temp.resolve("pki");
    DevPkiMain.generate(dir, "localhost", 18319, false, CLOCK, out);
    byte[] caKeyStore = Files.readAllBytes(dir.resolve(PkiStore.CA_PKCS12));
    outBytes.reset();

    assertThat(DevPkiMain.generate(dir, "okei-devtools", 18319, false, CLOCK, out)).isZero();

    assertThat(Files.readAllBytes(dir.resolve(PkiStore.CA_PKCS12))).isEqualTo(caKeyStore);
    assertThat(storedCrlBaseUrl(dir)).isEqualTo("http://localhost:18319");
    assertThat(outBytes.toString(StandardCharsets.UTF_8))
        .contains("http://localhost:18319")
        .contains("http://okei-devtools:18319")
        .contains("--force");

    assertThat(DevPkiMain.generate(dir, "okei-devtools", 18319, true, CLOCK, out)).isZero();
    assertThat(storedCrlBaseUrl(dir)).isEqualTo("http://okei-devtools:18319");
  }

  @Test
  void serveBindsToLoopbackByDefault() throws Exception {
    DevPkiMain.Options options = DevPkiMain.Options.parse(new String[] {"serve"});

    assertThat(options).isNotNull();
    assertThat(options.bind()).isEqualTo(InetAddress.ofLiteral("127.0.0.1"));

    Path dir = temp.resolve("pki");
    DevPkiMain.generate(dir, freePort(), false, CLOCK, out);
    try (DevPkiMain.RunningServers servers = DevPkiMain.serve(dir, options.bind(), 0, CLOCK)) {
      assertThat(servers.tsa().address().getAddress().isLoopbackAddress()).isTrue();
      assertThat(servers.crl().address().getAddress().isLoopbackAddress()).isTrue();
    }
  }

  @Test
  void serveWithBindAnyListensOnAllInterfaces() throws Exception {
    DevPkiMain.Options options =
        DevPkiMain.Options.parse(new String[] {"serve", "--bind", "0.0.0.0"});
    assertThat(options).isNotNull();
    Path dir = temp.resolve("pki");
    DevPkiMain.generate(dir, freePort(), false, CLOCK, out);

    try (DevPkiMain.RunningServers servers = DevPkiMain.serve(dir, options.bind(), 0, CLOCK);
        HttpClient client = HttpClient.newHttpClient()) {
      assertThat(servers.tsa().address().getAddress().isAnyLocalAddress()).isTrue();
      assertThat(servers.crl().address().getAddress().isAnyLocalAddress()).isTrue();
      HttpResponse<Void> crl =
          client.send(
              HttpRequest.newBuilder(servers.crlBaseUri().resolve(CrlPublisher.ROOT_CRL_PATH))
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      assertThat(crl.statusCode()).isEqualTo(200);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"localhost", "okei-devtools", "0.0.0.0:18318", "256.0.0.1", "1.2.3", ""})
  void bindAcceptsOnlyIpLiterals(String value) {
    assertThat(DevPkiMain.Options.parse(new String[] {"serve", "--bind", value})).isNull();
  }

  @Test
  void networkOptionsBelongToTheirCommand() {
    assertThat(DevPkiMain.Options.parse(new String[] {"generate", "--bind", "0.0.0.0"})).isNull();
    assertThat(DevPkiMain.Options.parse(new String[] {"serve", "--crl-host", "localhost"}))
        .isNull();
    assertThat(DevPkiMain.Options.parse(new String[] {"serve", "--bind"})).isNull();
    assertThat(DevPkiMain.Options.parse(new String[] {"serve", "--bind", "::"})).isNotNull();
  }
}
