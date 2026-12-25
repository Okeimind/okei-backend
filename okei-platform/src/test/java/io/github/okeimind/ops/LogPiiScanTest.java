package io.github.okeimind.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.github.okeimind.OkeiApplication;
import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.paging.PagingTestConfiguration;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.notifications.internal.NotificationLogScan;
import io.github.okeimind.ops.logging.LogFields;
import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.shared.RoleCatalogDriver;
import io.github.okeimind.shared.TestEnvironments;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Varredura do log de aplicação: token de link, segredo de credencial, código de uso único,
 * telefone, CPF e e-mail entram em requisições reais por caminho, cabeçalho, cookie, corpo e
 * parâmetro, inclusive em requisições que terminam em 4xx e 5xx, em corpo recusado pela leitura
 * estrita (campo desconhecido, nome repetido e tipo errado), em corpo acima do teto (413, com um
 * valor com cara de chave de API no {@code Authorization}), em requisição que o Tomcat recusa antes
 * da aplicação (cabeçalho com caractere de controle e acima do limite), em exceções lançadas por
 * filtro e em exceção concatenada ao texto da mensagem e numa thread solta que termina com exceção,
 * e nenhum deles aparece nas linhas de log capturadas, nem literal, nem codificado em URL, nem em
 * base64. As listagens paginadas recebem o mesmo: cursor com cara de token, parâmetro desconhecido,
 * {@code limit} e filtro com cara de CPF, em respostas 200, 400 e 422.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
@Import({
  LogScanTestController.class,
  LogPiiScanTest.FailingFilters.class,
  TestRoutesSecurity.class,
  PagingTestConfiguration.class
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ApiRole
class LogPiiScanTest {

  @DynamicPropertySource
  static void cursorKey(DynamicPropertyRegistry registry) {
    registry.add(HmacKeys.CURSOR_KEY, TestCursorKeys::generated);
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String LOOSE_THREAD = "log-scan-loose";

  private final String token = LogTestData.linkToken();
  private final String secret = LogTestData.credentialSecret();
  private final String otp = LogTestData.otp();
  private final String phone = LogTestData.phone();
  private final String email = LogTestData.email();
  private final String cpf = LogTestData.cpf();
  private final String apiKeyLike =
      "ak_"
          + "live_"
          + LogTestData.credentialSecret().substring(0, 16)
          + "."
          + LogTestData.linkToken();
  private final String hyphenPhone = LogTestData.formattedPhone();
  private final String minusPhone = LogTestData.formattedPhone();
  private final String softHyphenPhone = LogTestData.phone();
  private final String zeroWidthPhone = LogTestData.phone();
  private final String arabicPhone = LogTestData.phone();
  private final String extendedArabicPhone = LogTestData.phone();
  private final String devanagariPhone = LogTestData.formattedPhone();
  private final String combinedPhone = LogTestData.formattedPhone();
  private final String lineBreakPhone = LogTestData.phone();
  private final String fullWidthCpf = LogTestData.formattedCpf(LogTestData.cpf());
  private final String invisibleEmail = "signer\u200B" + System.nanoTime() + "@example\u00AD.com";
  private final Map<String, String> rareFormats =
      Map.ofEntries(
          Map.entry("underscored-phone", LogTestData.underscoredPhone()),
          Map.entry("no-break-space-phone", LogTestData.phoneWithNoBreakSpaces()),
          Map.entry("narrow-no-break-space-phone", LogTestData.phoneSeparatedBy("\u202F")),
          Map.entry("tab-phone", LogTestData.phoneSeparatedBy("\t")),
          Map.entry("slash-phone", LogTestData.phoneWithSlashAfterTheAreaCode(true)),
          Map.entry("accented-user-email", LogTestData.emailWithAccentInTheUser()),
          Map.entry("accented-domain-email", LogTestData.emailWithAccentInTheDomain()),
          Map.entry("encoded-dot-email", LogTestData.emailWithEncodedDot()),
          Map.entry("unicode-hyphen-phone", hyphenPhone.replace("-", "\u2011")),
          Map.entry("minus-sign-phone", minusPhone.replace("-", "\u2212")),
          Map.entry("soft-hyphen-phone", LogTestData.interleaved(softHyphenPhone, "\u00AD")),
          Map.entry("zero-width-space-phone", LogTestData.interleaved(zeroWidthPhone, "\u200B")),
          Map.entry("arabic-indic-phone", LogTestData.inDigits(arabicPhone, 0x0660)),
          Map.entry(
              "extended-arabic-indic-phone", LogTestData.inDigits(extendedArabicPhone, 0x06F0)),
          Map.entry("devanagari-phone", LogTestData.inDigits(devanagariPhone, 0x0966)),
          Map.entry(
              "combined-phone",
              LogTestData.interleaved(
                  LogTestData.inDigits(combinedPhone.replace("-", "\u2010"), 0x0660), "\u200B")),
          Map.entry("line-break-phone", LogTestData.interleaved(lineBreakPhone, "\n")),
          Map.entry("full-width-cpf", LogTestData.fullWidth(fullWidthCpf)),
          Map.entry("invisible-email", invisibleEmail));

  private final Map<String, Integer> statusByRequest = new LinkedHashMap<>();
  private final Map<String, String> requestIdByRequest = new LinkedHashMap<>();
  private final Map<String, String> returnedRequestIdByRequest = new LinkedHashMap<>();
  private final Map<String, String> bodyByRequest = new LinkedHashMap<>();

  @LocalServerPort private int port;

  private List<String> lines = List.of();

  @BeforeAll
  void sendRequestsWithSensitiveValues() {
    String credentials =
        """
        {"secret": "%s", "otp": "%s", "phone": "%s", "email": "%s"}
        """
            .formatted(secret, otp, phone, email);
    Map<String, String> bearer = Map.of("Authorization", "Bearer " + secret);

    try (CapturedLogs captured = CapturedLogs.start()) {
      call("link-ok", "GET", "/s/" + token, Map.of(), null);
      call("link-server-error", "GET", "/s/" + token + "?fail=server", Map.of(), null);
      call("link-client-error", "GET", "/s/" + token + "?fail=client", Map.of(), null);
      call("link-unknown-route", "GET", "/s/" + token + "/consent", Map.of(), null);
      call("link-wrong-method", "POST", "/s/" + token, Map.of(), "");
      call("credentials-ok", "POST", "/test/log-scan/credentials", bearer, credentials);
      call(
          "credentials-server-error",
          "POST",
          "/test/log-scan/credentials?fail=server",
          bearer,
          credentials);
      call(
          "credentials-malformed",
          "POST",
          "/test/log-scan/credentials",
          bearer,
          "{\"secret\": \"" + secret + "\", \"otp\": " + otp + ",");
      call("credentials-no-header", "POST", "/test/log-scan/credentials", Map.of(), credentials);
      call("otp-ok", "GET", "/test/log-scan/otp?code=" + otp, Map.of(), null);
      call(
          "otp-type-mismatch",
          "GET",
          "/test/log-scan/otp?code=" + otp + "&attempt=" + token,
          Map.of(),
          null);
      call(
          "filter-error",
          "GET",
          "/test/log-scan/filter?value=" + URLEncoder.encode(phone, StandardCharsets.UTF_8),
          Map.of(),
          null);
      call(
          "filter-servlet-exception",
          "GET",
          "/test/log-scan/servlet-filter?token=" + token + "&secret=" + secret,
          Map.of(),
          null);
      call(
          "filter-servlet-exception-cause",
          "GET",
          "/test/log-scan/servlet-filter-cause?token=" + token + "&secret=" + secret,
          Map.of(),
          null);
      call(
          "filter-servlet-exception-unrelated-cause",
          "GET",
          "/test/log-scan/servlet-filter-unrelated-cause?token=" + token + "&secret=" + secret,
          Map.of(),
          null);
      call(
          "invalid-cookie",
          "GET",
          "/test/log-scan/otp?code=" + otp,
          // O Tomcat grava o cookie inválido inteiro: o token vem antes do segredo porque o
          // segredo em hexadecimal pode ter 8 dígitos seguidos, que a máscara de número esconde.
          Map.of("Cookie", "sid=" + token + "." + secret + "\"x; code=" + otp),
          null);
      call(
          "numbers-stuck-together",
          "POST",
          "/test/log-scan/contacts",
          Map.of(),
          "{\"phone\": \"%s\", \"cpf\": \"%s\"}".formatted(phone, cpf));
      call(
          "percent-encoded",
          "GET",
          "/test/log-scan/callback?next=%2Fs%2F"
              + token
              + "&to="
              + URLEncoder.encode(email, StandardCharsets.UTF_8),
          Map.of(),
          null);
      call(
          "concatenated-exception",
          "GET",
          "/test/log-scan/concatenated?token=" + token + "&secret=" + secret,
          Map.of(),
          null);
      call(
          "rare-formats",
          "POST",
          "/test/log-scan/formats",
          Map.of(),
          JSON.writeValueAsString(rareFormats));
      call(
          "strict-unknown-field",
          "POST",
          "/test/log-scan/strict",
          Map.of(),
          "{\"text\": \"ok\", \"note\": \"%s\", \"otp\": \"%s\"}".formatted(secret, otp));
      call(
          "strict-duplicate-field",
          "POST",
          "/test/log-scan/strict",
          Map.of(),
          "{\"text\": \"%s\", \"text\": \"%s\"}".formatted(token, secret));
      call(
          "strict-wrong-type",
          "POST",
          "/test/log-scan/strict",
          Map.of(),
          "{\"text\": %s}".formatted(phone.substring(1)));
      call(
          "validation-failed",
          "POST",
          "/test/log-scan/validated",
          Map.of(),
          "{\"label\": \" \", \"note\": \"%s\"}".formatted(secret));
      rawCall("invalid-percent-encoding", "/test/log-scan/otp?code=" + token + "%ZZ" + otp);
      call(
          "payload-too-large",
          "POST",
          "/v1/test/log-scan/payload",
          Map.of("Authorization", "Bearer " + apiKeyLike),
          "{\"secret\": \"%s\", \"token\": \"%s\", \"pad\": \"%s\"}"
              .formatted(secret, token, "x".repeat(262_144)));
      rawRequest(
          "tomcat-control-character",
          "GET /test/log-scan/otp HTTP/1.1\r\nHost: localhost\r\nX-Token: "
              + token
              + "\u001b"
              + secret
              + "\r\nAuthorization: Bearer "
              + apiKeyLike
              + "\r\nConnection: close\r\n\r\n");
      rawRequest(
          "tomcat-header-too-large",
          "GET /s/"
              + token
              + " HTTP/1.1\r\nHost: localhost\r\nX-Token: "
              + (token + secret + apiKeyLike).repeat(200)
              + "\r\nConnection: close\r\n\r\n");
      Map<String, String> pagingCaller =
          Map.of("Authorization", PagingTestConfiguration.accountAuthorization());
      String paging = "/v1/test/paging/items?";
      call("paging-ok", "GET", paging + "limit=5&external_reference=" + cpf, pagingCaller, null);
      call("paging-invalid-cursor", "GET", paging + "cursor=" + token, pagingCaller, null);
      call(
          "paging-unknown-parameter",
          "GET",
          paging + "cpf=" + cpf + "&" + token + "=" + secret,
          pagingCaller,
          null);
      call("paging-invalid-limit", "GET", paging + "limit=" + cpf, pagingCaller, null);
      call(
          "paging-too-long-filter",
          "GET",
          paging + "external_reference=" + cpf + token + secret + secret + secret + secret,
          pagingCaller,
          null);
      call(
          "paging-repeated-filter",
          "GET",
          paging + "external_reference=" + cpf + "&external_reference=" + token,
          pagingCaller,
          null);
      callWithRequestId("token-as-request-id", token);
      callWithRequestId("secret-as-request-id", secret);
      callWithRequestId("otp-as-request-id", otp);
      callWithRequestId("phone-as-request-id", phone.substring(1));
      failInALooseThread(LOOSE_THREAD, "bg " + token + " " + secret + " " + otp);
      lines = captured.lines();
    }
  }

  @Test
  void requestsReachedTheExpectedOutcomes() {
    assertThat(statusByRequest)
        .containsEntry("link-ok", 200)
        .containsEntry("link-server-error", 500)
        .containsEntry("link-client-error", 404)
        .containsEntry("link-unknown-route", 404)
        .containsEntry("link-wrong-method", 405)
        .containsEntry("credentials-ok", 202)
        .containsEntry("credentials-server-error", 500)
        // O código sem aspas é número onde o corpo espera texto, mas a leitura estrita segue para
        // reunir os outros campos e chega ao fim truncado do JSON: corpo malformado, 400.
        .containsEntry("credentials-malformed", 400)
        .containsEntry("credentials-no-header", 400)
        .containsEntry("payload-too-large", 413)
        .containsEntry("tomcat-control-character", 400)
        .containsEntry("tomcat-header-too-large", 400)
        .containsEntry("otp-ok", 200)
        .containsEntry("otp-type-mismatch", 422)
        .containsEntry("filter-error", 500)
        .containsEntry("filter-servlet-exception", 500)
        .containsEntry("filter-servlet-exception-cause", 500)
        .containsEntry("filter-servlet-exception-unrelated-cause", 500)
        .containsEntry("invalid-cookie", 200)
        .containsEntry("numbers-stuck-together", 202)
        .containsEntry("percent-encoded", 200)
        .containsEntry("concatenated-exception", 200)
        .containsEntry("rare-formats", 202)
        .containsEntry("strict-unknown-field", 422)
        .containsEntry("strict-duplicate-field", 422)
        .containsEntry("strict-wrong-type", 422)
        .containsEntry("validation-failed", 422)
        .containsEntry("invalid-percent-encoding", 400)
        .containsEntry("paging-ok", 200)
        .containsEntry("paging-invalid-cursor", 400)
        .containsEntry("paging-unknown-parameter", 400)
        .containsEntry("paging-invalid-limit", 422)
        .containsEntry("paging-too-long-filter", 422)
        .containsEntry("paging-repeated-filter", 400)
        .containsEntry("token-as-request-id", 200)
        .containsEntry("secret-as-request-id", 200)
        .containsEntry("otp-as-request-id", 200)
        .containsEntry("phone-as-request-id", 200);
  }

  @Test
  void refusalsBeforeTheApplicationDoNotEchoWhatWasSent() {
    for (String name :
        List.of("payload-too-large", "tomcat-control-character", "tomcat-header-too-large")) {
      String body = bodyByRequest.get(name);
      assertThat(body).as(name).contains("\"request_id\":\"");
      assertThat(body)
          .as(name)
          .doesNotContain(token, secret, apiKeyLike, "Bearer", "<html", "Tomcat");
    }
  }

  /**
   * Corpo recusado pela Bean Validation: o 422 diz o campo e o motivo e não devolve o valor, que
   * também não vai ao log ({@link #noInjectedValueReachesTheLogs()}).
   */
  @Test
  void validationRefusalDoesNotEchoTheValue() {
    String body = bodyByRequest.get("validation-failed");
    assertThat(body)
        .contains("\"code\":\"validation_failed\"")
        .contains("{\"field\":\"label\",\"reason\":\"required\"}")
        .contains("{\"field\":\"note\",\"reason\":\"too_long\"}")
        .contains("\"request_id\":\"")
        .doesNotContain(secret);
  }

  /**
   * Subida recusada pela conferência do papel de conexão, na concessão a mais, na conexão, na
   * consulta e na troca de papel: o driver de teste põe a URL, o usuário e a senha na mensagem
   * dele, e nem o log nem a exceção da subida os traz.
   */
  @ParameterizedTest
  @CsvSource({
    "memberOf=app_migrator, role app_api is a member of app_migrator.",
    "connect=refused, could not be checked (SQLSTATE 08001).",
    "query=refused, could not be checked (SQLSTATE 42501).",
    "query=broken, could not be checked (no SQLSTATE).",
    "role=app_worker, acts as app_worker but its session belongs to app_api."
  })
  void startupRefusedByTheDatabaseRoleCheckTellsNoConnectionValue(String catalog, String reason) {
    String databaseName = "db" + UUID.randomUUID().toString().replace("-", "");
    String password = LogTestData.linkToken();
    SpringApplicationBuilder application =
        new SpringApplicationBuilder(OkeiApplication.class)
            .profiles("api")
            .web(WebApplicationType.NONE)
            .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
            .initializers(new ApiRole.Initializer());

    Throwable failure;
    List<String> logged;
    try (CapturedLogs captured = CapturedLogs.start()) {
      failure =
          withTheLogAsItIs(() ->
              catchThrowable(() ->
                  application
                      .run(
                          "--spring.autoconfigure.exclude=",
                          "--spring.flyway.enabled=false",
                          "--spring.datasource.driver-class-name="
                              + RoleCatalogDriver.class.getName(),
                          "--spring.datasource.url="
                              + RoleCatalogDriver.PREFIX
                              + databaseName
                              + "?"
                              + catalog,
                          "--spring.datasource.username=app_api",
                          "--spring.datasource.password=" + password,
                          "--okei.database.migration-role=okei_admin")
                      .close()));
      logged = captured.lines();
    }

    assertThat(failure).as("the api must not start").isNotNull();
    StringBuilder told = new StringBuilder(String.join("", logged));
    assertThat(told).contains("Refusing to start: ").contains(reason);
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      told.append(cause);
    }
    Set<String> canaries = formsOf(password);
    canaries.addAll(formsOf(databaseName));
    assertThat(canaries).noneMatch(canary -> told.indexOf(canary) >= 0);
  }

  /** Sobe outra aplicação sem ela reconfigurar o Logback, que perderia o appender do teste. */
  private static <T> T withTheLogAsItIs(Supplier<T> start) {
    System.setProperty(LoggingSystem.SYSTEM_PROPERTY, LoggingSystem.NONE);
    try {
      return start.get();
    } finally {
      System.clearProperty(LoggingSystem.SYSTEM_PROPERTY);
    }
  }

  @Test
  void noInjectedValueReachesTheLogs() {
    assertThat(lines).isNotEmpty();
    String output = String.join("", lines);

    Map<String, Set<String>> forms = new LinkedHashMap<>();
    forms.put("link token", formsOf(token));
    forms.put("credential secret", formsOf(secret));
    forms.put("one-time code", formsOf(otp));
    Set<String> phoneForms = formsOf(phone);
    phoneForms.addAll(formsOf(phone.substring(1)));
    forms.put("phone", phoneForms);
    forms.put("email", formsOf(email));
    Set<String> cpfForms = formsOf(cpf);
    cpfForms.addAll(formsOf(LogTestData.formattedCpf(cpf)));
    forms.put("cpf", cpfForms);
    forms.put("api key", formsOf(apiKeyLike));
    rareFormats.forEach((format, value) -> forms.put(format, formsOf(value)));

    List<String> found = new ArrayList<>();
    forms.forEach((name, values) ->
        values.stream()
            .filter(output::contains)
            .forEach(value -> found.add(name + " as " + value)));
    assertThat(found).as("injected values found in the logs").isEmpty();
  }

  /**
   * Caminhos de falha do material de chave: nenhuma linha de log nem texto de exceção traz a chave
   * mestra de teste, a KEK de dados, a chave do signatário, a {@code wrapped_key} nem a AAD, em
   * hexadecimal, Base64 ou como lista de bytes.
   */
  /**
   * Caminhos de falha da destruição de chave, da união, do verificador, da reescrita, da
   * verificação de partições e do ciclo de WAL: nenhuma linha de log, texto de exceção nem rótulo
   * de métrica traz a chave do signatário, a {@code wrapped_key}, a chave mestra de teste, o {@code
   * key_ref}, o nome do gatilho a mais, o corpo da função trocada, o hash dele nem o {@code
   * proconfig}, e a falha do ciclo não traz nome de segmento do {@code pg_wal}.
   */
  /**
   * Caminhos de falha da ferramenta de operação (cadastro de operador, identidade recusada,
   * provisionamento com a linha recusada na mensagem do driver, falha no {@code COMMIT}, falha
   * inesperada e queda entre os dois eventos de estado): nenhum nome, argumento, linha recusada nem
   * mensagem de exceção chega ao log nem às saídas, que trazem só o motivo e o SQLSTATE.
   */
  @Test
  void opsToolFailurePathsLeaveNoCanaryInLogsNorInTheToolOutput() {
    io.github.okeimind.ops.cli.OpsFailureLogScan scan =
        io.github.okeimind.ops.cli.OpsFailureLogScan.run();

    assertThat(scan.outputs).hasSize(8).allMatch(output -> output.startsWith("erro: "));
    String output = String.join("", scan.lines) + String.join("", scan.outputs);
    List<String> found = new ArrayList<>();
    scan.canaries.forEach((name, value) ->
        formsOf(value).stream().filter(output::contains).forEach(form -> found.add(name)));
    assertThat(found).as("tool values found in logs or outputs").isEmpty();
    assertThat(output).doesNotContain("Failing row");
  }

  @Test
  void keyDestructionFailurePathsLeaveNoKeyBytesInLogsExceptionsOrMetrics(@TempDir Path directory)
      throws Exception {
    io.github.okeimind.privacy.DestructionLogScan scan =
        io.github.okeimind.privacy.DestructionLogScan.run(directory);

    assertThat(scan.lines).isNotEmpty();
    assertThat(scan.exceptionTexts).hasSizeGreaterThanOrEqualTo(7);
    assertThat(String.join("\n", scan.meterTexts))
        .contains("okei.privacy.destruction.verifier.last.success");
    assertThat(scan.canaries)
        .containsOnlyKeys(
            "master key",
            "signer key",
            "wrapped key",
            "key ref",
            "trigger name",
            "function body",
            "function body hash",
            "function config",
            "rule name",
            "function name");
    String output =
        String.join("", scan.lines)
            + String.join("", scan.exceptionTexts)
            + String.join("", scan.meterTexts);
    List<String> found = new ArrayList<>();
    scan.canaries.forEach((name, values) ->
        values.stream().filter(output::contains).forEach(value -> found.add(name)));
    assertThat(found).as("key material found in logs, exceptions or metrics").isEmpty();
    assertThat(String.join("", scan.lines))
        .contains("destroyed_key_present")
        .contains("keystore last successes not read at startup")
        .contains(
            "control run: control=destruction_verifier environment=all result=record_failed"
                + " failure=org.postgresql.util.PSQLException")
        .contains("keystore_rewrite_overdue")
        .contains("keystore_partition_unprotected")
        .contains("signer_key partition kek fails trigger")
        .contains("signer_key partition parent fails destroy_function")
        .contains("signer_key partition tombstone_log fails rule")
        .contains("signer_key partition parent fails maintainer_functions")
        .contains("keystore_app_plan_unprotected")
        .contains("keystore_secret_statistics")
        .contains("dead row versions")
        .contains("keystore_wal_cycle_overdue")
        .contains("keystore WAL cycle did not finish: FAILED")
        .contains("keystore WAL cycle did not finish: RETAINED");
    // A falha do ciclo de WAL não traz nome de segmento nem de arquivo do pg_wal, e as métricas
    // dele não têm rótulo.
    assertThat(scan.walSegmentNames).isNotEmpty();
    for (String segment : scan.walSegmentNames) {
      assertThat(output).as("segmento do pg_wal").doesNotContain(segment);
    }
    assertThat(output).doesNotContain("pg_wal/");
    List<String> walCycleMeters =
        scan.meterTexts.stream().filter(text -> text.contains("okei.keystore.wal.")).toList();
    assertThat(walCycleMeters).hasSizeGreaterThanOrEqualTo(5);
    for (String text : walCycleMeters) {
      assertThat(text).as(text).doesNotContain("tag(");
    }
    assertThat(String.join("", scan.meterTexts)).doesNotContain("key_ref");
    // O único rótulo das métricas do keystore é partition, com o resto (0 a 15), other ou a tabela.
    java.util.regex.Pattern tag = java.util.regex.Pattern.compile("tag\\(([^=]+)=([^)]*)\\)");
    List<String> keystoreMeters =
        scan.meterTexts.stream().filter(text -> text.contains("okei.keystore.")).toList();
    assertThat(keystoreMeters).isNotEmpty();
    for (String text : keystoreMeters) {
      java.util.regex.Matcher matcher = tag.matcher(text);
      while (matcher.find()) {
        assertThat(matcher.group(1)).as(text).isEqualTo("partition");
        assertThat(matcher.group(2))
            .as(text)
            .matches(
                "[0-9]|1[0-5]|other|parent|kek|tombstone_log|maintenance_run|signer_key_rewrite");
      }
    }
  }

  /**
   * Caminhos de falha do HMAC da trilha e da cifra de campo e de imagem: adulteração, vínculo
   * trocado, linha do keystore copiada e chave destruída. Nenhuma linha de log nem texto de exceção
   * traz o texto claro, a chave, as subchaves, o texto cifrado inteiro, o HMAC nem o {@code
   * key_ref}.
   */
  @Test
  void cryptoFailurePathsLeaveNoPlaintextKeyCiphertextOrHmacInLogsOrExceptions() throws Exception {
    io.github.okeimind.privacy.crypto.CryptoLogScan scan =
        io.github.okeimind.privacy.crypto.CryptoLogScan.run();

    assertThat(scan.lines).hasSizeGreaterThanOrEqualTo(25);
    assertThat(scan.exceptionTexts).hasSizeGreaterThanOrEqualTo(25);
    assertThat(scan.canaries)
        .containsOnlyKeys(
            "signer key",
            "trail subkey",
            "field subkey",
            "image subkey",
            "plaintext",
            "key_ref",
            "ciphertext",
            "hmac",
            "wrapped key");
    String output = String.join("", scan.lines) + String.join("", scan.exceptionTexts);
    List<String> found = new ArrayList<>();
    scan.canaries.forEach((name, values) ->
        values.stream().filter(output::contains).forEach(value -> found.add(name)));
    assertThat(found).as("crypto material found in logs or exceptions").isEmpty();
    assertThat(String.join("", scan.exceptionTexts))
        .contains("ciphertext does not authenticate with its binding")
        .contains("unknown ciphertext format version")
        .contains("signer key is unavailable: destroyed or absent")
        .contains("signer key is unavailable: the keystore row does not unwrap");
    for (String line : scan.lines) {
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(JSON.readTree(line).propertyNames());
    }
  }

  @Test
  void keyMaterialFailurePathsLeaveNoKeyBytesInLogsOrExceptions(@TempDir Path directory)
      throws Exception {
    KeyMaterialLogScan scan = KeyMaterialLogScan.run(directory);

    assertThat(scan.lines).isNotEmpty();
    assertThat(scan.exceptionTexts).hasSizeGreaterThanOrEqualTo(10);
    assertThat(scan.canaries)
        .containsOnlyKeys("master key", "data key", "signer key", "aad", "wrapped key");
    String output = String.join("", scan.lines) + String.join("", scan.exceptionTexts);
    List<String> found = new ArrayList<>();
    scan.canaries.forEach((name, values) ->
        values.stream().filter(output::contains).forEach(value -> found.add(name)));
    assertThat(found).as("key material found in logs or exceptions").isEmpty();
    for (String line : scan.lines) {
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(JSON.readTree(line).propertyNames());
    }
  }

  /**
   * Recusas do acesso ao storage por ambiente, nas quatro operações e na montagem da chave: a chave
   * do objeto não chega ao log nem ao texto da exceção, e nenhuma recusa chama a porta.
   */
  @Test
  void objectKeyRefusalsLeaveNoKeyInLogsOrExceptions() {
    ObjectKeyLogScan scan = ObjectKeyLogScan.run();

    assertThat(scan.portCalls).isZero();
    assertThat(scan.exceptionTexts).hasSize(25);
    assertThat(scan.lines).hasSizeGreaterThanOrEqualTo(25);
    assertThat(scan.canary).as("canário sem dígitos").doesNotContainPattern("[0-9]");
    assertThat(ObjectKeyLogScan.lettersOnly(new byte[] {0x01, 0x23, 0x45, 0x67, (byte) 0x89}))
        .isEqualTo("ghijklmnop");
    assertThat(String.join("", scan.controlLines)).as("controle").contains(scan.canary);
    String output = String.join("", scan.lines) + String.join("", scan.exceptionTexts);
    assertThat(output).doesNotContain(scan.canary);
    for (String line : scan.lines) {
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(JSON.readTree(line).propertyNames());
    }
  }

  /**
   * Caminhos de falha da trilha: recusa do banco com a linha no texto, {@code append} fora de
   * transação, sem ator, com a plataforma fora dos tipos automáticos e com tipo inválido; recusas
   * do catálogo (campo pessoal em claro com nome próprio e no lugar do HMAC, texto da recusa em
   * claro, tipo desconhecido, caractere nulo no valor e no nome, surrogate isolado); o evento de
   * destruição de chave recusado pelo banco; e o item 3 do verificador de destruição reprovando. O
   * log e o texto das exceções não trazem nenhum canário dos campos do {@code data}; o {@code
   * append} registra só a operação, o motivo, o tipo e o escopo opaco, e o verificador só o alerta
   * e a contagem, com os {@code key_ref} só no relatório.
   */
  @Test
  void auditFailurePathsLeaveNoPayloadInLogsOrExceptions(@TempDir Path directory) {
    AuditLogScan scan = AuditLogScan.run(directory);

    assertThat(scan.exceptionTexts).hasSize(14);
    assertThat(scan.lines)
        .filteredOn(line -> line.contains("audit "))
        .hasSizeGreaterThanOrEqualTo(14);
    String output = String.join("", scan.lines) + String.join("", scan.exceptionTexts);
    List<String> found = new ArrayList<>();
    scan.canaries.forEach((name, value) ->
        formsOf(value).stream().filter(output::contains).forEach(form -> found.add(name)));
    assertThat(found).as("audit payload found in logs or exceptions").isEmpty();
    String scope = scopeOf(scan);
    assertThat(scan.lines)
        .filteredOn(
            line -> JSON.readTree(line).get("logger").asString().endsWith(".JdbcAuditTrail"))
        .extracting(line -> JSON.readTree(line).get("message").asString())
        .containsExactlyInAnyOrder(
            "audit append refused: reason=WRITE_FAILED type=signer.signed scope=" + scope,
            "audit append refused: reason=outside_transaction type=signer.signed scope=" + scope,
            "audit start refused: reason=outside_transaction type=invalid scope=" + scope,
            "audit append refused: reason=NO_ACTOR type=signer.signed scope=" + scope,
            "audit append refused: reason=PLATFORM_NOT_AUTOMATIC type=signer.signed scope=" + scope,
            "audit append refused: reason=INVALID_EVENT type=invalid scope=" + scope,
            "audit append refused: reason=UNKNOWN_FIELD type=signer.signed scope=" + scope,
            "audit append refused: reason=INVALID_FIELD type=signer.signed scope=" + scope,
            "audit append refused: reason=INVALID_FIELD type=signer.refused scope=" + scope,
            "audit append refused: reason=UNKNOWN_TYPE type=signer.teleported scope=" + scope,
            "audit append refused: reason=INVALID_EVENT type=signer.refused scope=" + scope,
            "audit append refused: reason=INVALID_EVENT type=signer.refused scope=" + scope,
            "audit append refused: reason=INVALID_EVENT type=signer.refused scope=" + scope,
            "audit append refused: reason=WRITE_FAILED type=signer.key_destroyed scope=" + scope);
    for (String line : scan.lines) {
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(JSON.readTree(line).propertyNames());
    }
    // O verificador de destruição: log só com o alerta e a contagem; key_ref só no relatório.
    List<String> verifierLines =
        scan.lines.stream()
            .filter(line ->
                JSON.readTree(line).get("logger").asString().endsWith(".DestructionVerifier"))
            .toList();
    assertThat(verifierLines)
        .anySatisfy(line -> assertThat(line).contains("key_destruction_incomplete count=3"));
    for (UUID keyRef : scan.verifierKeyRefs) {
      assertThat(String.join("", scan.lines)).doesNotContain(keyRef.toString());
    }
    assertThat(scan.verifierReport).isNotNull();
    assertThat(
            scan.verifierReport.of(
                io.github.okeimind.privacy.DestructionVerifier.Alert.KEY_DESTRUCTION_INCOMPLETE))
        .containsExactlyInAnyOrderElementsOf(scan.verifierKeyRefs);
    assertThat(
            scan.verifierReport.toInvestigate(
                io.github.okeimind.privacy.DestructionVerifier.Alert.KEY_DESTRUCTION_INCOMPLETE))
        .containsExactlyInAnyOrderElementsOf(scan.verifierKeyRefs);
    assertThat(verifierLines)
        .anySatisfy(
            line -> assertThat(line).contains("key_destruction_incomplete count=3 to investigate"));
  }

  /**
   * Caminhos de falha do verificador da trilha: cadeia quebrada, checkpoint que não confere,
   * reescrita consistente, escopo apagado, folha de outro ambiente, lacuna e evento retroativo, com
   * canários no payload, no tipo, no ator e no token do carimbo. O log, o relatório e as exceções
   * trazem só ids opacos, {@code seq}, motivos e contagens: nenhum canário e nenhum tenant. No
   * escopo de conta, o id do escopo é o da conta: ele vai ao relatório e não ao log.
   */
  @Test
  void auditVerifierFailurePathsLeaveNoPayloadTokenOrTenantInLogsOrReports() {
    io.github.okeimind.audit.verify.VerifierLogScan scan =
        io.github.okeimind.audit.verify.VerifierLogScan.run();

    assertThat(scan.failedReports).isEqualTo(19);
    assertThat(scan.lines)
        .filteredOn(line -> line.contains("audit verify"))
        .hasSizeGreaterThanOrEqualTo(19);
    assertThat(scan.exceptionTexts).hasSize(1);
    String output =
        String.join("", scan.lines)
            + String.join("", scan.reports)
            + String.join("", scan.exceptionTexts);
    List<String> found = new ArrayList<>();
    scan.canaries.forEach((name, value) ->
        formsOf(value).stream().filter(output::contains).forEach(form -> found.add(name)));
    scan.tenantIds.stream().filter(output::contains).findAny().ifPresent(id -> found.add("tenant"));
    assertThat(found).as("payload, token or tenant found in logs or reports").isEmpty();
    assertThat(String.join("", scan.lines))
        .contains("reason=HASH_MISMATCH")
        .contains("STAMP_INVALID")
        .contains("ANCHORED_HEAD_MISMATCH")
        .contains("LEAF_FROM_OTHER_ENVIRONMENT");
    // Escopo de conta: o id do escopo é o da conta; vai ao relatório, que o perito usa para achar o
    // escopo, e não vai ao log, que tem só o tipo do escopo
    assertThat(String.join("", scan.lines)).doesNotContain(scan.accountScopeId);
    assertThat(scan.accountScopeReport).contains("account:" + scan.accountScopeId);
    assertThat(String.join("", scan.lines)).contains("scope_type=account");
    for (String line : scan.lines) {
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(JSON.readTree(line).propertyNames());
    }
  }

  /**
   * Caminhos de falha do job da âncora: TSA fora do ar e recusada, WORM fora do ar na leitura e na
   * escrita, queda entre a WORM e o banco, checkpoint regravado da WORM que não confere e as
   * rodadas paradas seguintes, versão extra, cauda apagada e banco à frente da WORM, e a mesma
   * divergência em duas conferências diárias, com canários no carimbo, no escopo e na chave da
   * WORM. Nenhuma linha traz um canário, nem codificado.
   */
  @Test
  void anchorFailurePathsLeaveNoTokenScopeWormKeyOrCredentialInLogs() {
    io.github.okeimind.audit.anchor.AnchorLogScan scan =
        io.github.okeimind.audit.anchor.AnchorLogScan.run();

    String output =
        String.join("", scan.lines)
            + String.join("", scan.exceptionTexts)
            + String.join("", scan.metricTags);
    List<String> found = new ArrayList<>();
    scan.canaries.forEach((name, value) ->
        formsOf(value).stream().filter(output::contains).forEach(form -> found.add(name)));
    assertThat(found).as("token, scope, WORM key or credential found").isEmpty();
    assertThat(String.join("", scan.providerErrorBodies))
        .as("controle: o corpo de erro do provedor traz os canários")
        .contains(scan.canaries.get("key"), scan.canaries.get("access key"));
    assertThat(output).doesNotContain("<Error>", "AWSAccessKeyId", "Authorization", "X-Amz-");
    assertThat(String.join("\n", scan.metricTags))
        .contains("okei.anchor.checkpoint.last.success", "okei.anchor.conference.last.success");
    assertThat(String.join("", scan.controlLines)).contains(scan.canaries.get("token"));
    assertThat(String.join("", scan.lines))
        .contains("outcome=STAMP_UNAVAILABLE")
        .contains("anchor stamp refused")
        .contains("anchor last checkpoint not read at startup")
        .contains("security control clock anomaly: control=checkpoint")
        .contains("outcome=WORM_UNAVAILABLE")
        .contains("anchor round failed")
        .contains("reason=restored_leaf_mismatch")
        .contains("anchor halt recheck")
        .contains("reason=worm_object_invalid")
        .contains("reason=checkpoints_missing")
        .contains("reason=extra_version")
        .contains("reason=database_ahead")
        .contains("anchor conference: environment=production outcome=CONFERRED")
        .contains(
            "control run: control=anchor_conference environment=production result=record_failed"
                + " failure=org.postgresql.util.PSQLException")
        .contains(
            "control run: control=anchor_conference environment=sandbox result=read_failed"
                + " failure=org.postgresql.util.PSQLException")
        .contains("control startup run: control=anchor_conference environment=sandbox result=now")
        .contains(
            "control startup run: control=anchor_conference environment=sandbox"
                + " result=retry_scheduled",
            "control startup run: control=anchor_conference environment=sandbox result=failed"
                + " failure=java.lang.IllegalStateException")
        .contains(
            "alert=anchor_divergence environment=production checkpoint_id=1"
                + " reason=checkpoint_differs")
        .contains("reason=worm_not_compliant")
        .contains("alert=anchor_extra_version")
        .containsPattern(
            "(?s)(checkpoint_id=2 reason=checkpoint_differs.*conferred_through=1 alerts=1.*){2}")
        .contains("anchor conference: environment=production outcome=WORM_UNAVAILABLE")
        .contains(
            "worm provider call failed: operation=put environment=production status=403"
                + " code=AccessDenied")
        .contains("operation=read environment=production status=503 code=SlowDown")
        .contains("operation=retention environment=production status=500 code=other")
        .contains("operation=bucket_lock environment=production")
        .contains("worm bucket holds keys of another environment: environment=production count=1")
        .contains("worm bucket holds delete markers: environment=production count=1")
        .contains("worker refused");
    assertThat(String.join("", scan.exceptionTexts))
        .contains("okei.worm.provider.sandbox.bucket")
        .contains("the worker profile needs TimestampPort")
        .contains("configuration is incomplete; configure okei.worm.provider.write-mode")
        .contains("the WORM bucket of the sandbox environment");
    for (String line : scan.lines) {
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(JSON.readTree(line).propertyNames());
    }
  }

  /**
   * Falhas do cliente de saída (endereço recusado, redirecionamento, prazo, resposta grande, TLS,
   * conexão e porta) e URL recusada na leitura, com canário na URL, no nome consultado, no {@code
   * Location}, nos cabeçalhos e nos corpos, com o log raiz em {@code DEBUG}. Nem o log, nem a
   * exceção, nem a métrica trazem um canário ou o endereço.
   */
  @Test
  void outboundFailuresLeaveOnlyTheClientAndTheReasonInLogs() {
    io.github.okeimind.shared.outbound.OutboundLogScan scan =
        io.github.okeimind.shared.outbound.OutboundLogScan.run(false);

    assertThat(scan.outcomes)
        .contains(
            "blocked_address",
            "redirect",
            "timeout",
            "response_too_large",
            "tls",
            "connect",
            "port",
            "status 200",
            "status 500",
            "url scheme",
            "url user_info",
            "url reserved_name",
            "url host",
            "url port",
            "url illegal_character",
            "url malformed",
            "url fragment",
            "url ip_literal",
            "url too_long")
        .doesNotContain("accepted");
    String output =
        String.join("", scan.lines)
            + String.join("", scan.exceptionTexts)
            + String.join("", scan.metricTags);
    assertThat(canariesIn(scan, output)).as("canary found").isEmpty();
    assertThat(output).doesNotContain(scan.addresses);
    assertThat(scan.metricTags)
        .contains("okei.outbound.failures", "client=webhook", "client=tsa", "reason=redirect")
        .allMatch(tag ->
            tag.equals("okei.outbound.failures")
                || Set.of("client=webhook", "client=tsa").contains(tag)
                || tag.startsWith("reason=")
                    && Set.of(
                            "blocked_address",
                            "redirect",
                            "timeout",
                            "response_too_large",
                            "tls",
                            "connect",
                            "port")
                        .contains(tag.substring("reason=".length())));
    assertThat(String.join("", scan.lines))
        .contains("outbound attempt failed client=webhook reason=blocked_address")
        .contains("outbound attempt failed client=tsa reason=tls");
    for (String line : scan.lines) {
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(JSON.readTree(line).propertyNames());
    }
  }

  /** Controle: em {@code DEBUG}, o HttpClient registra a URL; quem o segura é a configuração. */
  @Test
  void httpClientDebugLogWouldCarryTheUrlAndIsHeldByTheConfiguration() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    assertThat(context.getLogger("org.apache.hc").getLevel())
        .isEqualTo(ch.qos.logback.classic.Level.WARN);

    io.github.okeimind.shared.outbound.OutboundLogScan scan =
        io.github.okeimind.shared.outbound.OutboundLogScan.run(true);

    assertThat(canariesIn(scan, String.join("", scan.lines))).contains("host", "path", "query");
  }

  private static List<String> canariesIn(
      io.github.okeimind.shared.outbound.OutboundLogScan scan, String output) {
    List<String> found = new ArrayList<>();
    scan.canaries.forEach((name, value) ->
        formsOf(value).stream().filter(output::contains).forEach(form -> found.add(name)));
    return found;
  }

  /**
   * Caminhos de falha de {@code INSERT} e {@code UPDATE} das sete tabelas do envelope: o driver
   * devolve a linha inteira na mensagem, e nenhuma linha de log nem texto de exceção traz o contato
   * cifrado, o nome cifrado, a chave de objeto, a referência, o nome do documento, o motivo do
   * cancelamento ou o código de recusa.
   */
  @Test
  void envelopeWriteFailuresLeaveNoRowDataInLogsOrExceptions() {
    EnvelopeWriteLogScan scan = EnvelopeWriteLogScan.run();

    assertThat(scan.exceptionTexts).hasSize(13);
    assertThat(scan.lines).hasSizeGreaterThanOrEqualTo(13);
    String driver = String.join("", scan.driverMessages);
    List<String> reachedTheDriver = new ArrayList<>();
    scan.canaries.forEach((name, values) ->
        values.stream()
            .filter(driver::contains)
            .findAny()
            .ifPresent(v -> reachedTheDriver.add(name)));
    assertThat(reachedTheDriver)
        .as("controle: os canários chegam à mensagem do driver")
        .containsExactlyInAnyOrder("name_enc", "email_enc", "phone_enc", "text");

    String output = String.join("", scan.lines) + String.join("", scan.exceptionTexts);
    List<String> found = new ArrayList<>();
    scan.canaries.forEach((name, values) ->
        values.stream().filter(output::contains).forEach(value -> found.add(name)));
    assertThat(found).as("row data found in logs or exceptions").isEmpty();
    assertThat(output).doesNotContain("Failing row contains");
    for (String line : scan.lines) {
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(JSON.readTree(line).propertyNames());
    }
  }

  /**
   * Falhas do {@code INSERT} no outbox (chave duplicada, política e restrição) com canário no
   * destino mascarado: a mensagem do driver traz a linha, e nem o log nem a exceção a trazem. O
   * escritor registra só o motivo, o tipo e o {@code event_id}.
   */
  @Test
  void outboxWriteFailuresLeaveOnlyTheReasonTheTypeAndTheEventIdInLogs() {
    OutboxWriteLogScan scan = OutboxWriteLogScan.run();

    assertThat(scan.exceptionTexts).hasSize(OutboxWriteLogScan.STATES.size());
    assertThat(String.join("", scan.driverMessages))
        .as("controle: o canário chega à mensagem do driver")
        .contains(scan.canary)
        .contains("Failing row contains");
    String output = String.join("", scan.lines) + String.join("", scan.exceptionTexts);
    assertThat(output).doesNotContain(scan.canary).doesNotContain("Failing row contains");
    assertThat(scan.lines)
        .filteredOn(
            line -> JSON.readTree(line).get("logger").asString().endsWith(".CheckedOutboxWriter"))
        .extracting(line -> JSON.readTree(line).get("message").asString())
        .containsExactlyElementsOf(
            scan.eventIds.stream()
                .map(id -> "outbox write refused: reason=WRITE_FAILED type=otp.sent event_id=" + id)
                .toList());
    for (String line : scan.lines) {
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(JSON.readTree(line).propertyNames());
    }
  }

  /**
   * Conferência dos gatilhos do banco principal com um gatilho a mais, um trocado, uma função
   * alterada e a leitura do catálogo com erro. Quem altera o banco escolhe os nomes, o corpo e o
   * dono: nada disso, nem o hash do corpo, chega ao log, à métrica ou ao resultado, que têm só a
   * tabela e o item.
   */
  @Test
  void mainTriggerGuardLeavesNoDefinitionBodyHashOrObjectNameInLogsOrMetrics() {
    io.github.okeimind.ops.internal.guard.MainTriggerGuardLogScan scan =
        io.github.okeimind.ops.internal.guard.MainTriggerGuardLogScan.run();

    assertThat(scan.canaries).hasSize(9);
    assertThat(String.join("", scan.read))
        .as("controle: os canários chegam à conferência")
        .contains(scan.canaries.values());
    String output =
        String.join("", scan.lines) + String.join("", scan.metrics) + String.join("", scan.results);
    List<String> found = new ArrayList<>();
    scan.canaries.forEach((name, value) ->
        formsOf(value).stream().filter(output::contains).forEach(form -> found.add(name)));
    assertThat(found).as("database text found").isEmpty();
    assertThat(output).doesNotContainPattern("[0-9a-f]{64}").doesNotContain("search_path");
    assertThat(String.join("", scan.lines))
        .contains("main_trigger_changed: table audit_event fails trigger")
        .contains("main_trigger_changed: table outbox_event fails trigger")
        .contains("main_trigger_changed: table control_run fails trigger_function")
        .contains("main_trigger_changed: table other fails rule")
        .contains("main_trigger_changed: table none fails role")
        .contains("main trigger guard failed: failure=java.sql.SQLException");
    for (String line : scan.lines) {
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(JSON.readTree(line).propertyNames());
    }
  }

  /**
   * Job em três fases, com o valor da primeira fase na mensagem da exceção de cada fase: sucesso,
   * falha em cada uma, repetição, lease que não confere e falha que sobe do {@code COMMIT}. A fila
   * registra o id, o tipo, a tentativa e a classe do erro. O valor não chega ao log, ao erro
   * gravado na fila, à exceção que atravessa a transação nem ao {@link Error} que chega ao
   * agendador.
   */
  @Test
  void valueOfAPhasedJobStaysOutOfLogsRecordedErrorsAndExceptions() {
    JobPhasesLogScan scan = JobPhasesLogScan.run();

    assertThat(scan.canaries).hasSize(10).doesNotHaveDuplicates();
    assertThat(scan.applied)
        .as("execuções que gravaram: sucesso, repetição e dois COMMIT")
        .isEqualTo(4);
    assertThat(scan.exceptionTexts).as("prepare, apply e lease").hasSize(3);
    assertThat(scan.recordedErrors)
        .containsExactly(
            "java.lang.IllegalStateException",
            "java.lang.IllegalStateException",
            "java.lang.IllegalStateException",
            "java.lang.IllegalStateException",
            "java.lang.IllegalStateException");
    assertThat(scan.escapedErrors)
        .hasSize(2)
        .allMatch(text -> text.contains("job phase ended with java.lang.AssertionError"));
    assertThat(String.join("", scan.controlLines))
        .as("controle")
        .contains(scan.canaries.getFirst());
    String output =
        String.join("", scan.lines)
            + String.join("", scan.exceptionTexts)
            + String.join("", scan.escapedErrors)
            + scan.valueTexts;
    assertThat(output)
        .contains("failed on attempt 1", "lost its lease before finishing")
        .contains("ended with java.lang.AssertionError", "keeps its lease")
        .contains("something failed after its commit: java.lang.IllegalStateException")
        .contains("something failed after its commit: java.lang.AssertionError")
        .doesNotContain(scan.canaries);
    for (String line : scan.lines) {
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(JSON.readTree(line).propertyNames());
    }
  }

  /**
   * Envio do código de uso único por e-mail e por SMS, no {@code JobRunner} real e sobre os sinks,
   * com um servidor que repete o endereço na resposta: aceite, destino recusado, recusa provisória,
   * servidor fora do ar, conteúdo recusado, identificador repetido no banco e tentativas esgotadas.
   * O logger raiz fica em TRACE, com os níveis próprios do {@code application.yml}, e os eventos
   * são lidos antes da máscara.
   */
  @Test
  void destinationAndCodeOfANotificationStayOutOfLogsMetricsAndRecordedErrors() throws Exception {
    NotificationLogScan scan = NotificationLogScan.run();

    assertThat(scan.outcomes)
        .containsExactlyInAnyOrder(
            "email accepted: done",
            "email refused: done",
            "email busy: io.github.okeimind.notifications.NotificationUnavailableException",
            "email down: io.github.okeimind.notifications.NotificationUnavailableException",
            "email link: done",
            "email duplicate: io.github.okeimind.notifications.internal"
                + ".NotificationRepository$DuplicateMessageException",
            "email exhausted: io.github.okeimind.notifications.internal"
                + ".OtpSendHandler$SendAttemptsExhaustedException",
            "sms accepted: done",
            "sms refused: done",
            "sms busy: io.github.okeimind.notifications.NotificationUnavailableException",
            "sms down: io.github.okeimind.notifications.NotificationUnavailableException",
            "sms link: done",
            "sms duplicate: io.github.okeimind.notifications.internal"
                + ".NotificationRepository$DuplicateMessageException",
            "sms exhausted: io.github.okeimind.notifications.internal"
                + ".OtpSendHandler$SendAttemptsExhaustedException");
    assertThat(scan.serverReplies).as("controle: o servidor repete o endereço").isNotEmpty();
    assertThat(scan.serverReplies).allMatch(reply -> reply.contains("@"));
    assertThat(String.join("", scan.controlEvents))
        .as("controle: o valor escrito de propósito aparece na captura")
        .contains(scan.sentinels.getFirst());
    assertThat(scan.sentinels).hasSizeGreaterThanOrEqualTo(14 * 2);
    String output = String.join("\n", scan.events) + String.join("\n", scan.meters);
    assertThat(output)
        .contains("status sent, provider local_sink", "status failed, provider local_sink")
        .contains("notification not sent: channel email", "notification not sent: channel sms")
        .contains("okei.notifications.sent")
        .as("controle: a captura está em TRACE")
        .contains("Executing prepared SQL statement");
    assertThat(scan.sentinels).allSatisfy(value -> assertThat(output).doesNotContain(value));
  }

  private static String scopeOf(AuditLogScan scan) {
    return scan.lines.stream()
        .filter(line -> line.contains("scope=envelope:"))
        .map(line -> line.replaceAll("(?s).*scope=(envelope:[0-9a-f-]{36}).*", "$1"))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void everyLineIsJsonWithOnlyAllowedFields() {
    for (String line : lines) {
      assertThat(line).endsWith("\n");
      assertThat(line.strip()).doesNotContain("\n");
      JsonNode json = JSON.readTree(line);
      assertThat(LogFields.DEFAULT_ALLOWED).containsAll(json.propertyNames());
    }
  }

  @Test
  void consoleAppenderUsesTheStructuredEncoder() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);

    assertThat(CapturedLogs.consoleEncoder(root.getAppender("CONSOLE")))
        .isInstanceOf(StructuredLogEncoder.class);
  }

  @Test
  void serverErrorIsLoggedWithRequestIdAndExceptionClassOnly() {
    JsonNode error = lineWithRequestId("link-server-error", "Unhandled exception");

    assertThat(error.get("level").asString()).isEqualTo("ERROR");
    assertThat(error.get("error_type").asString()).isEqualTo("java.lang.IllegalStateException");
    assertThat(error.get("error_stack").asString())
        .startsWith("java.lang.IllegalStateException\n\tat ");
  }

  @Test
  void exceptionThrownInAFilterIsLoggedWithoutItsMessage() {
    assertThat(lines)
        .anySatisfy(line -> {
          JsonNode json = JSON.readTree(line);
          assertThat(json.path("error_type").asString())
              .isEqualTo("java.lang.IllegalStateException");
          assertThat(json.path("error_stack").asString()).contains("FailingFilter");
        });
  }

  @Test
  void phoneAndEmailInAMessageAreMasked() {
    JsonNode phoneLine = lineWithRequestId("credentials-ok", "Verification code sent to");
    JsonNode emailLine = lineWithRequestId("credentials-ok", "Copy of the invitation sent to");

    assertThat(phoneLine.get("message").asString())
        .isEqualTo("Verification code sent to +***********" + phone.substring(phone.length() - 2));
    assertThat(emailLine.get("message").asString())
        .isEqualTo("Copy of the invitation sent to s***@***.com");
  }

  @Test
  void servletExceptionFromAFilterIsLoggedWithTheClassNameInsteadOfTheMessage() {
    List<JsonNode> tomcatErrors =
        lines.stream()
            .map(JSON::readTree)
            .filter(json -> json.path("message").asString().contains("threw exception ["))
            .toList();

    assertThat(tomcatErrors).hasSize(3);
    assertThat(tomcatErrors)
        .extracting(json -> json.get("message").asString())
        .containsOnly(
            "Servlet.service() for servlet [dispatcherServlet] in context with path [] threw"
                + " exception [jakarta.servlet.ServletException] with root cause");
    assertThat(tomcatErrors)
        .extracting(json -> json.get("error_type").asString())
        .containsExactlyInAnyOrder(
            "jakarta.servlet.ServletException",
            "java.lang.IllegalStateException",
            "java.io.IOException");
    assertThat(tomcatErrors)
        .extracting(json -> json.path("request_id").asString())
        .containsExactlyInAnyOrder(
            returnedRequestIdByRequest.get("filter-servlet-exception"),
            returnedRequestIdByRequest.get("filter-servlet-exception-cause"),
            returnedRequestIdByRequest.get("filter-servlet-exception-unrelated-cause"));
  }

  @Test
  void stuckNumbersAndPercentEncodedValuesAreMasked() {
    JsonNode contacts = lineWithRequestId("numbers-stuck-together", "SMS to");
    JsonNode callback = lineWithRequestId("percent-encoded", "Callback received");

    assertThat(contacts.get("message").asString())
        .startsWith("SMS to +************* **26, phone_***********")
        .contains("cpfx*********" + cpf.substring(9));
    assertThat(callback.get("message").asString())
        .isEqualTo("Callback received next=/s/{token}&to=s***@***.com");
  }

  @Test
  void rareFormatsOfPhoneAndEmailAreMasked() {
    String underscored = rareFormats.get("underscored-phone");
    String noBreak = rareFormats.get("no-break-space-phone");

    assertThat(messageOf("rare-formats", "Contact underscored-phone: "))
        .isEqualTo("Contact underscored-phone: **_*****_**" + lastTwo(underscored));
    assertThat(messageOf("rare-formats", "Contact no-break-space-phone: "))
        .isEqualTo(
            "Contact no-break-space-phone: +**\u00A0**\u00A0*****\u00A0**" + lastTwo(noBreak));
    String narrow = rareFormats.get("narrow-no-break-space-phone");
    assertThat(messageOf("rare-formats", "Contact narrow-no-break-space-phone: "))
        .isEqualTo(
            "Contact narrow-no-break-space-phone: +**\u202F**\u202F*****\u202F**"
                + lastTwo(narrow));
    assertThat(messageOf("rare-formats", "Contact tab-phone: "))
        .isEqualTo("Contact tab-phone: +**\t**\t*****\t**" + lastTwo(rareFormats.get("tab-phone")));
    assertThat(messageOf("rare-formats", "Contact slash-phone: "))
        .isEqualTo("Contact slash-phone: **/*****-**" + lastTwo(rareFormats.get("slash-phone")));
    assertThat(messageOf("rare-formats", "Contact accented-user-email: "))
        .isEqualTo("Contact accented-user-email: u***@***.com");
    assertThat(messageOf("rare-formats", "Contact accented-domain-email: "))
        .isEqualTo("Contact accented-domain-email: s***@***.test");
    assertThat(messageOf("rare-formats", "Contact encoded-dot-email: "))
        .isEqualTo("Contact encoded-dot-email: s***@***.com");
  }

  @Test
  void phonesWithUnicodeHyphensInvisiblesAndOtherDigitsAreMasked() {
    Map<String, String> expected = new LinkedHashMap<>();
    expected.put("unicode-hyphen-phone", "(**) *****\u2011**" + lastTwo(hyphenPhone));
    expected.put("minus-sign-phone", "(**) *****\u2212**" + lastTwo(minusPhone));
    expected.put(
        "soft-hyphen-phone",
        LogTestData.interleaved("+***********" + lastTwo(softHyphenPhone), "\u00AD"));
    expected.put(
        "zero-width-space-phone",
        LogTestData.interleaved("+***********" + lastTwo(zeroWidthPhone), "\u200B"));
    expected.put(
        "arabic-indic-phone", LogTestData.inDigits("+***********" + lastTwo(arabicPhone), 0x0660));
    expected.put(
        "extended-arabic-indic-phone",
        LogTestData.inDigits("+***********" + lastTwo(extendedArabicPhone), 0x06F0));
    expected.put(
        "devanagari-phone",
        LogTestData.inDigits("(**) *****-**" + lastTwo(devanagariPhone), 0x0966));
    expected.put(
        "combined-phone",
        LogTestData.interleaved(
            LogTestData.inDigits("(**) *****\u2010**" + lastTwo(combinedPhone), 0x0660), "\u200B"));

    expected.put(
        "line-break-phone",
        LogTestData.interleaved("+***********" + lastTwo(lineBreakPhone), "\n"));
    expected.put("full-width-cpf", LogTestData.fullWidth("***.***.***-" + lastTwo(fullWidthCpf)));
    expected.put("invisible-email", "s***@***.com");

    expected.forEach((format, masked) -> {
      String prefix = "Contact " + format + ": ";
      assertThat(messageOf("rare-formats", prefix)).as(format).isEqualTo(prefix + masked);
    });
  }

  @Test
  void exceptionConcatenatedToTheMessageIsWrittenWithClassNamesOnly() {
    JsonNode line = lineWithRequestId("concatenated-exception", "Lookup failed");

    assertThat(line.get("message").asString())
        .isEqualTo(
            "Lookup failed: java.lang.IllegalStateException: java.lang.IllegalStateException");
    assertThat(line.get("error_type").asString()).isEqualTo("java.lang.IllegalStateException");
  }

  @Test
  void uncaughtExceptionInALooseThreadIsLoggedWithTheExceptionAttached() {
    JsonNode line =
        lines.stream()
            .map(JSON::readTree)
            .filter(json -> LOOSE_THREAD.equals(json.path("thread").asString()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no line for the loose thread"));

    assertThat(line.get("level").asString()).isEqualTo("ERROR");
    assertThat(line.get("error_type").asString()).isEqualTo("java.lang.IllegalStateException");
    assertThat(line.get("error_stack").asString()).contains("LogPiiScanTest");
  }

  @Test
  void uncaughtExceptionWritesNothingToStandardErrorAndOneJsonLineToStandardOutput() {
    String looseToken = LogTestData.linkToken();
    String threadName = "log-scan-stderr";
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream originalOut = System.out;
    PrintStream originalErr = System.err;
    try {
      System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
      System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
      failInALooseThread(threadName, "bg " + looseToken);
    } finally {
      System.setOut(originalOut);
      System.setErr(originalErr);
    }

    assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
    String output = out.toString(StandardCharsets.UTF_8);
    assertThat(output).doesNotContain(looseToken);
    assertThat(output.lines().map(JSON::readTree))
        .anySatisfy(json -> {
          assertThat(json.path("thread").asString()).isEqualTo(threadName);
          assertThat(json.path("error_type").asString())
              .isEqualTo("java.lang.IllegalStateException");
        });
  }

  @Test
  void requestIdThatIsNotAUuidIsReplacedByAGeneratedOne() {
    for (String name :
        List.of(
            "token-as-request-id",
            "secret-as-request-id",
            "otp-as-request-id",
            "phone-as-request-id")) {
      String returned = returnedRequestIdByRequest.get(name);
      assertThat(returned).as(name).isNotEqualTo(requestIdByRequest.get(name));
      assertThat(UUID.fromString(returned).version()).as(name).isEqualTo(7);
    }
  }

  private String messageOf(String request, String messagePrefix) {
    return lineWithRequestId(request, messagePrefix).get("message").asString();
  }

  private static String lastTwo(String value) {
    return value.substring(value.length() - 2);
  }

  private JsonNode lineWithRequestId(String request, String messagePrefix) {
    String requestId = requestIdByRequest.get(request);
    return lines.stream()
        .map(JSON::readTree)
        .filter(json -> requestId.equals(json.path("request_id").asString()))
        .filter(json -> json.path("message").asString().startsWith(messagePrefix))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no line for " + request + ": " + messagePrefix));
  }

  /** Forma literal, codificada em URL e em base64 (padrão e URL, com e sem preenchimento). */
  private static Set<String> formsOf(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    Set<String> forms = new LinkedHashSet<>();
    forms.add(value);
    String json = JSON.writeValueAsString(value);
    forms.add(json.substring(1, json.length() - 1));
    forms.add(URLEncoder.encode(value, StandardCharsets.UTF_8));
    forms.add(Base64.getEncoder().encodeToString(bytes));
    forms.add(Base64.getEncoder().withoutPadding().encodeToString(bytes));
    forms.add(Base64.getUrlEncoder().encodeToString(bytes));
    forms.add(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
    return forms;
  }

  private void call(
      String name, String method, String path, Map<String, String> headers, String body) {
    send(name, UUID.randomUUID().toString(), method, path, headers, body);
  }

  private void callWithRequestId(String name, String requestId) {
    send(name, requestId, "GET", "/test/log-scan/otp?code=" + otp, Map.of(), null);
  }

  private void send(
      String name,
      String requestId,
      String method,
      String path,
      Map<String, String> headers,
      String body) {
    requestIdByRequest.put(name, requestId);
    BodyPublisher publisher =
        body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body);
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("X-Request-Id", requestId)
            .method(method, publisher);
    if (body != null) {
      request.header("Content-Type", "application/json");
    }
    headers.forEach(request::header);
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response =
          client.send(request.build(), HttpResponse.BodyHandlers.ofString());
      statusByRequest.put(name, response.statusCode());
      bodyByRequest.put(name, response.body());
      returnedRequestIdByRequest.put(
          name, response.headers().firstValue("X-Request-Id").orElseThrow());
    } catch (IOException e) {
      throw new IllegalStateException("HTTP call failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("HTTP call interrupted", e);
    }
  }

  /** Thread sem handler próprio que termina com uma exceção não tratada. */
  private static void failInALooseThread(String name, String message) {
    Thread loose =
        new Thread(
            () -> {
              throw new IllegalStateException(message);
            },
            name);
    loose.start();
    try {
      loose.join(10_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while waiting for " + name, e);
    }
  }

  /** GET escrito direto no socket, para um alvo que o {@code HttpClient} recusa montar. */
  private void rawCall(String name, String target) {
    String requestId = UUID.randomUUID().toString();
    requestIdByRequest.put(name, requestId);
    try (Socket socket = new Socket("localhost", port)) {
      socket.setSoTimeout(10_000);
      OutputStream out = socket.getOutputStream();
      out.write(
          ("GET "
                  + target
                  + " HTTP/1.1\r\nHost: localhost\r\nX-Request-Id: "
                  + requestId
                  + "\r\nConnection: close\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      statusByRequest.put(name, Integer.parseInt(response.substring(9, 12)));
    } catch (IOException e) {
      throw new IllegalStateException("Raw HTTP call failed", e);
    }
  }

  /** Requisição escrita direto no socket, para o que o Tomcat recusa antes da aplicação. */
  private void rawRequest(String name, String request) {
    try (Socket socket = new Socket("localhost", port)) {
      socket.setSoTimeout(10_000);
      OutputStream out = socket.getOutputStream();
      out.write(request.getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      statusByRequest.put(name, Integer.parseInt(response.substring(9, 12)));
      bodyByRequest.put(name, response);
    } catch (IOException e) {
      throw new IllegalStateException("Raw HTTP call failed", e);
    }
  }

  /** Filtros que falham com os valores recebidos na mensagem da exceção. */
  @TestConfiguration(proxyBeanMethods = false)
  static class FailingFilters {

    @Bean
    FilterRegistrationBean<Filter> failingFilter() {
      return register(
          "/test/log-scan/filter",
          (request, response, chain) -> {
            throw new IllegalStateException("Rejected value " + request.getParameter("value"));
          });
    }

    @Bean
    FilterRegistrationBean<Filter> servletExceptionFilter() {
      return register(
          "/test/log-scan/servlet-filter",
          (request, response, chain) -> {
            throw new ServletException(
                "probe " + request.getParameter("token") + " " + request.getParameter("secret"));
          });
    }

    @Bean
    FilterRegistrationBean<Filter> servletExceptionWithCauseFilter() {
      return register(
          "/test/log-scan/servlet-filter-cause",
          (request, response, chain) -> {
            throw new ServletException(
                new IllegalStateException(
                    "token "
                        + request.getParameter("token")
                        + " secret "
                        + request.getParameter("secret")));
          });
    }

    @Bean
    FilterRegistrationBean<Filter> servletExceptionWithUnrelatedCauseFilter() {
      return register(
          "/test/log-scan/servlet-filter-unrelated-cause",
          (request, response, chain) -> {
            throw new ServletException(
                "token " + request.getParameter("token") + " " + request.getParameter("secret"),
                new IOException("storage unavailable"));
          });
    }

    private static FilterRegistrationBean<Filter> register(String path, Filter filter) {
      FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(filter);
      registration.addUrlPatterns(path);
      return registration;
    }
  }

  /**
   * O corte da trava das tarefas agendadas, feito e com falha: sai só o nome da tarefa, sem o
   * instante, o prazo nem a mensagem do banco.
   */
  @Test
  void theLimitOfTheSchedulerLockLogsOnlyTheTask() {
    SchedulerLockLogScan scan = SchedulerLockLogScan.run();

    assertThat(String.join("", scan.controlLines)).as("controle").contains(scan.canary);
    assertThat(String.join("", scan.lines))
        .contains("scheduler lock limited to the longest run of its task: task=audit-anchor")
        .contains("scheduler lock limit failed: task=audit-anchor")
        .doesNotContain(scan.canary, "lock_until", scan.instant, "PT37M", "2220000");
  }
}
