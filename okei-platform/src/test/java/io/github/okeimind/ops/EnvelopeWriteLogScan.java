package io.github.okeimind.ops;

import io.github.okeimind.envelopes.internal.EnvelopeRepository;
import io.github.okeimind.envelopes.internal.EnvelopeRows;
import io.github.okeimind.envelopes.internal.SigningLinkRepository;
import io.github.okeimind.envelopes.state.DocumentStatus;
import io.github.okeimind.envelopes.state.EnvelopeStatus;
import io.github.okeimind.envelopes.state.SignerStatus;
import io.github.okeimind.envelopes.state.SigningLinkStatus;
import io.github.okeimind.files.internal.FileRepository;
import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.shared.TableAccessException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Caminhos de falha de {@code INSERT} e {@code UPDATE} dos repositórios das sete tabelas do
 * envelope para a varredura de log. O driver é simulado: cada comando falha com a mensagem que o
 * PostgreSQL monta para uma restrição violada, com a linha inteira ({@code Failing row contains
 * (...)}) feita dos valores que o repositório passou, e o SQLSTATE {@code 23514}. Os canários,
 * gerados por código, ficam no texto cifrado do contato, no nome cifrado, na chave de objeto, na
 * referência do integrador, no nome do documento, no motivo do cancelamento e no código de recusa.
 * Cada exceção é registrada no log com a exceção anexada, como faria um chamador descuidado.
 */
final class EnvelopeWriteLogScan {

  private static final Logger CALLER =
      LoggerFactory.getLogger("io.github.okeimind.envelopes.caller");
  private static final SecureRandom RANDOM = new SecureRandom();

  final List<String> lines = new ArrayList<>();
  final List<String> exceptionTexts = new ArrayList<>();
  final List<String> driverMessages = new ArrayList<>();
  final Map<String, Set<String>> canaries = new LinkedHashMap<>();

  static EnvelopeWriteLogScan run() {
    EnvelopeWriteLogScan scan = new EnvelopeWriteLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      scan.exercise();
      scan.lines.addAll(captured.lines());
    }
    return scan;
  }

  private void exercise() {
    DataSource failing = failingDataSource();
    EnvelopeRepository envelopes = new EnvelopeRepository(failing);
    SigningLinkRepository links = new SigningLinkRepository(failing);
    FileRepository files = new FileRepository(failing);

    String name = text("name");
    String email = text("email") + "@example.com";
    String phone = "+55119" + (10_000_000 + RANDOM.nextInt(89_999_999));
    byte[] nameEnc = cipher(name);
    byte[] emailEnc = cipher(email);
    byte[] phoneEnc = cipher(phone);
    canary("name_enc", nameEnc);
    canary("email_enc", emailEnc);
    canary("phone_enc", phoneEnc);
    String storageKey = "documents/" + text("key");
    String reference = text("reference");
    String documentName = text("document") + ".pdf";
    String cancelReason = text("reason") + " motivo do cancelamento";
    String rejection = text("rejection");
    for (String value : List.of(storageKey, reference, documentName, cancelReason, rejection)) {
      canary("text", value.getBytes(StandardCharsets.UTF_8));
      canaries.get("text").add(value);
    }

    UUID id = UUID.randomUUID();
    EnvelopeRows.Tenant tenant =
        new EnvelopeRows.Tenant(UUID.randomUUID(), UUID.randomUUID(), "production");
    Instant now = Instant.parse("2026-12-12T10:00:00.123456789Z");

    attempt(() ->
        files.insert(
            new FileRepository.NewFile(
                id,
                tenant.organizationId(),
                tenant.accountId(),
                "production",
                UUID.randomUUID(),
                storageKey,
                10,
                now,
                now)));
    attempt(() -> files.markValid(id, 10, nameEnc, 1));
    attempt(() -> files.markRejected(id, rejection));
    attempt(() ->
        envelopes.insertEnvelope(
            new EnvelopeRows.NewEnvelope(
                id, tenant, reference, "parallel", now, true, "before_content", now, null, null)));
    attempt(() ->
        envelopes.insertDocument(
            new EnvelopeRows.NewDocument(
                id, id, tenant, 0, documentName, id, nameEnc, storageKey)));
    attempt(() ->
        envelopes.insertSigner(
            new EnvelopeRows.NewSigner(
                id,
                id,
                tenant,
                reference,
                "party",
                1,
                "[]",
                true,
                "{}",
                UUID.randomUUID(),
                nameEnc,
                emailEnc,
                phoneEnc,
                "s***@***.com",
                "+***00",
                now)));
    attempt(() ->
        envelopes.insertSignatureField(
            new EnvelopeRows.NewSignatureField(id, id, id, tenant, 1, 1, 1, 1, 1)));
    attempt(() ->
        links.insertLink(
            new EnvelopeRows.NewSigningLink(id, id, tenant, emailEnc, "creation", now)));
    attempt(() ->
        links.insertSession(
            new EnvelopeRows.NewSigningSession(id, id, tenant, phoneEnc, now, now)));
    attempt(() ->
        envelopes.changeEnvelopeStatus(
            id, EnvelopeStatus.IN_PROGRESS, EnvelopeStatus.CANCELED, now, cancelReason));
    attempt(
        () -> envelopes.changeDocumentStatus(id, DocumentStatus.PENDING, DocumentStatus.NO_FINAL));
    attempt(
        () -> envelopes.changeSignerStatus(id, SignerStatus.PENDING, SignerStatus.CANCELED, now));
    attempt(() -> links.changeLinkStatus(id, SigningLinkStatus.ACTIVE, SigningLinkStatus.INACTIVE));
  }

  private void attempt(Runnable write) {
    try {
      write.run();
    } catch (TableAccessException e) {
      exceptionTexts.add(KeyMaterialLogScan.textOf(e));
      CALLER.warn("envelope write failed: " + e, e);
      return;
    }
    throw new AssertionError("the failure path did not fail");
  }

  /**
   * {@code DataSource} cujo comando falha com a mensagem do PostgreSQL para um {@code CHECK}
   * violado, com a linha montada dos valores ligados ao comando.
   */
  private DataSource failingDataSource() {
    InvocationHandler dataSource =
        (proxy, method, arguments) ->
            switch (method.getName()) {
              case "getConnection" -> connection();
              case "isWrapperFor" -> false;
              case "hashCode" -> System.identityHashCode(proxy);
              case "equals" -> proxy == arguments[0];
              case "toString" -> "failing data source";
              default -> null;
            };
    return (DataSource)
        Proxy.newProxyInstance(
            DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, dataSource);
  }

  private Connection connection() {
    InvocationHandler connection =
        (proxy, method, arguments) ->
            switch (method.getName()) {
              case "prepareStatement" -> statement((String) arguments[0], (Connection) proxy);
              case "getMetaData" -> metaData();
              case "getAutoCommit" -> true;
              case "isClosed", "isReadOnly", "isWrapperFor" -> false;
              case "hashCode" -> System.identityHashCode(proxy);
              case "equals" -> proxy == arguments[0];
              case "toString" -> "failing connection";
              default -> null;
            };
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, connection);
  }

  /** Metadados mínimos: o banco se apresenta como PostgreSQL. */
  private static java.sql.DatabaseMetaData metaData() {
    InvocationHandler metaData =
        (proxy, method, arguments) -> {
          Class<?> type = method.getReturnType();
          if (type == String.class) {
            return "PostgreSQL";
          }
          if (type == boolean.class) {
            return false;
          }
          if (type == int.class) {
            return 0;
          }
          return null;
        };
    return (java.sql.DatabaseMetaData)
        Proxy.newProxyInstance(
            java.sql.DatabaseMetaData.class.getClassLoader(),
            new Class<?>[] {java.sql.DatabaseMetaData.class},
            metaData);
  }

  private PreparedStatement statement(String sql, Connection owner) {
    Map<Integer, Object> values = new java.util.TreeMap<>();
    String table = sql.replaceAll("(?s).*?(?:INTO|UPDATE) public\\.(\\w+).*", "$1");
    InvocationHandler statement =
        (proxy, method, arguments) -> {
          String name = method.getName();
          if (name.startsWith("set")
              && arguments != null
              && arguments.length >= 2
              && arguments[0] instanceof Integer index) {
            values.put(index, arguments[1]);
            return null;
          }
          return switch (name) {
            case "executeUpdate", "execute", "executeLargeUpdate" -> {
              String message =
                  "ERROR: new row for relation \""
                      + table
                      + "\" violates check constraint \""
                      + table
                      + "_check\"\n  Detail: Failing row contains ("
                      + render(values)
                      + ").";
              driverMessages.add(message);
              throw new SQLException(message, "23514");
            }
            case "isClosed", "isWrapperFor" -> false;
            case "getUpdateCount" -> -1;
            case "getConnection" -> owner;
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == arguments[0];
            case "toString" -> sql;
            default -> null;
          };
        };
    return (PreparedStatement)
        Proxy.newProxyInstance(
            PreparedStatement.class.getClassLoader(),
            new Class<?>[] {PreparedStatement.class},
            statement);
  }

  private static String render(Map<Integer, Object> values) {
    List<String> rendered = new ArrayList<>();
    for (Object value : values.values()) {
      rendered.add(
          value instanceof byte[] bytes
              ? "\\x" + HexFormat.of().formatHex(bytes)
              : String.valueOf(value));
    }
    return String.join(", ", rendered);
  }

  private static String text(String label) {
    return label + "-" + LogTestData.letters(12);
  }

  /** Texto cifrado de teste com o canário em claro dentro: o pior caso para a varredura. */
  private static byte[] cipher(String value) {
    byte[] plain = value.getBytes(StandardCharsets.UTF_8);
    byte[] bytes = new byte[1 + 12 + plain.length + 16];
    bytes[0] = 1;
    System.arraycopy(plain, 0, bytes, 13, plain.length);
    return bytes;
  }

  private void canary(String name, byte[] bytes) {
    Set<String> forms = canaries.computeIfAbsent(name, n -> new LinkedHashSet<>());
    forms.addAll(LogTestData.loggedForms(HexFormat.of().formatHex(bytes)));
    forms.addAll(LogTestData.loggedForms(Base64.getEncoder().encodeToString(bytes)));
    String text = new String(bytes, StandardCharsets.ISO_8859_1).replaceAll("[^ -~]", "");
    if (text.length() >= 12) {
      forms.add(text);
    }
  }
}
