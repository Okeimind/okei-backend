package io.github.okeimind.api.paging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.api.paging.ListingDeclaration.FilterDeclaration;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantScope;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Paginação contra o PostgreSQL 18, com as migrações reais e as tabelas-isca de {@code
 * db/paging_bait.sql}, lidas como {@code app_api}. Confere a precisão de microssegundo do cursor, a
 * ordem do banco para {@code uuid} nas fronteiras de sinal e com ids do {@link UuidV7Generator}, a
 * mesma ordem em duas travessias, o filtro exato com curingas, injeção, caixa, espaço e acento
 * decomposto, e a travessia da tabela de tenant pela política padrão. Imprime o plano de uma página
 * funda sobre 10.000 linhas, sem critério.
 */
@Testcontainers
class PagingKeysetIT {

  private static final Instant BASE = Instant.parse("2026-12-01T10:00:00.000001Z");

  private static final ListingDeclaration KEYSET =
      new ListingDeclaration(
          "keyset_bait",
          Direction.NEWEST_FIRST,
          List.of(FilterDeclaration.exact("external_reference", 255)),
          false);

  private static final ListingDeclaration TENANT =
      new ListingDeclaration("tenant_page_bait", Direction.NEWEST_FIRST, List.of(), false);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;

  private final Paging paging = new Paging(TestCursorKeys.bytesOf(TestCursorKeys.generated()));
  private final TenantScope scope =
      TenantScope.account("production", UUID.randomUUID(), UUID.randomUUID());

  /** Uma linha lida do banco. */
  record Row(UUID id, Instant createdAt, String reference) {
    PagePosition position() {
      return new PagePosition(createdAt, id);
    }
  }

  @BeforeAll
  static void createTheBaitTables() throws Exception {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(resource("/db/paging_bait.sql"));
    }
  }

  @BeforeEach
  void emptyTheSimpleTable() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("TRUNCATE paging_test.keyset_bait");
    }
  }

  // Precisão do instante

  @ParameterizedTest
  @ValueSource(ints = {1, 2, 3, 7})
  void rowsOneMicrosecondApartOrAtTheSameInstantAreNeitherRepeatedNorLost(int limit)
      throws Exception {
    List<UUID> ids = new ArrayList<>(SignedIds.ACROSS_THE_SIGN);
    int next = 0;
    for (int micro = 0; micro < 6; micro++) {
      insert(ids.get(next++), BASE.plus(micro, ChronoUnit.MICROS), "r");
    }
    for (int same = 0; same < 6; same++) {
      insert(ids.get(next++), BASE.plus(3, ChronoUnit.MICROS), "r");
    }
    insert(ids.get(next), BASE.minus(1, ChronoUnit.MICROS), "r");

    List<Row> seen = traverse(limit, null);

    assertThat(seen).containsExactlyElementsOf(databaseOrder());
    assertThat(seen).hasSize(13).doesNotHaveDuplicates();
    assertThat(seen.stream().map(Row::createdAt).distinct())
        .as("instantes distintos a 1 µs")
        .hasSize(7);
  }

  @Test
  void cursorKeepsTheMicrosecondOfTheColumn() throws Exception {
    insert(UUID.randomUUID(), BASE.plus(999_999, ChronoUnit.MICROS), "r");
    insert(UUID.randomUUID(), BASE.plus(999_998, ChronoUnit.MICROS), "r");

    PageRequest first = paging.read("limit=1", KEYSET, scope);
    Page<Row> page = first.page(query(first), Row::position);
    PageRequest second = paging.read("limit=1&cursor=" + page.nextCursor(), KEYSET, scope);

    assertThat(second.after())
        .get()
        .extracting(PagePosition::createdAt)
        .isEqualTo(BASE.plus(999_999, ChronoUnit.MICROS));
    assertThat(query(second))
        .extracting(Row::createdAt)
        .containsExactly(BASE.plus(999_998, ChronoUnit.MICROS));
  }

  // Ordem do banco para uuid

  @Test
  void idsAcrossTheSignBoundaryFollowTheDatabaseOrderInTwoTraversals() throws Exception {
    MutableClock clock = new MutableClock(BASE, ZoneOffset.UTC);
    UuidV7Generator generator = new UuidV7Generator(clock);
    for (UUID id : SignedIds.ACROSS_THE_SIGN) {
      insert(id, BASE, "r");
    }
    for (int i = 0; i < 16; i++) {
      insert(generator.next(), BASE, "r");
    }

    List<Row> first = traverse(1, null);
    List<Row> second = traverse(3, null);

    assertThat(first).containsExactlyElementsOf(databaseOrder()).hasSize(32);
    assertThat(second).containsExactlyElementsOf(first);
    List<UUID> unsigned = first.stream().map(Row::id).toList();
    List<UUID> signed = unsigned.stream().sorted(Comparator.reverseOrder()).toList();
    assertThat(unsigned)
        .as("controle: a comparação com sinal do Java daria outra ordem")
        .isNotEqualTo(signed);
    assertThat(unsigned)
        .isEqualTo(unsigned.stream().sorted(MemoryRows.UNSIGNED.reversed()).toList());
  }

  // Filtro exato

  @Test
  void exactFilterMatchesOnlyTheRowWithExactlyThatText() throws Exception {
    List<String> values =
        List.of(
            "abc",
            "a%",
            "%",
            "_",
            "a_c",
            "\\",
            "a\\%",
            "' OR '1'='1",
            "'",
            "\"",
            "a",
            "a ",
            "A",
            "ABC",
            "é",
            "é",
            "ac");
    for (String value : values) {
      insert(UUID.randomUUID(), BASE, value);
    }

    for (String value : values) {
      PageRequest request = paging.read("external_reference=" + encode(value), KEYSET, scope);
      Page<Row> page = request.page(query(request), Row::position);

      assertThat(page.data()).as(value).extracting(Row::reference).containsExactly(value);
      assertThat(page.nextCursor()).isNull();
    }
  }

  @Test
  void missingValueGivesAnEmptyPageAndTheTooLongOrNulValueAnswers422() throws Exception {
    insert(UUID.randomUUID(), BASE, "a");

    PageRequest missing = paging.read("external_reference=b", KEYSET, scope);
    Page<Row> page = missing.page(query(missing), Row::position);

    assertThat(page.data()).isEmpty();
    assertThat(page.nextCursor()).isNull();
    for (String query :
        List.of(
            "external_reference=" + "a".repeat(256),
            "external_reference=a%00",
            "external_reference=%00")) {
      assertThatThrownBy(() -> paging.read(query, KEYSET, scope))
          .isInstanceOfSatisfying(
              DomainException.class,
              refused -> assertThat(refused.status().httpStatus()).isEqualTo(422));
    }
  }

  @Test
  void filterAndCursorTogetherWalkOnlyTheFilteredRows() throws Exception {
    for (int i = 0; i < 9; i++) {
      insert(UUID.randomUUID(), BASE.plusSeconds(i), i % 3 == 0 ? "x" : "y");
    }

    List<Row> seen = traverse(1, "x");

    assertThat(seen).extracting(Row::reference).containsOnly("x").hasSize(3);
  }

  // Tabela de tenant

  @Test
  void tenantTableTraversalShowsOnlyTheRowsTheScopeSees() throws Exception {
    UUID organization = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    UUID accountA = UUID.randomUUID();
    UUID accountB = UUID.randomUUID();
    UUID accountC = UUID.randomUUID();
    for (int i = 0; i < 12; i++) {
      insertTenant(organization, accountA, BASE.plusSeconds(i), "a" + i);
      insertTenant(organization, accountB, BASE.plusSeconds(i), "b" + i);
      insertTenant(other, accountC, BASE.plusSeconds(i), "c" + i);
    }

    List<String> asA = traverseTenant(TenantScope.account("production", organization, accountA), 5);
    List<String> asOrganization = traverseTenant(TenantScope.org("production", organization), 5);

    assertThat(asA).hasSize(12).allMatch(label -> label.startsWith("a"));
    assertThat(asOrganization).hasSize(24).noneMatch(label -> label.startsWith("c"));
  }

  // Plano da consulta

  @Test
  void planOfADeepPageOverTenThousandRowsIsPrinted() throws Exception {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO paging_test.keyset_bait (id, created_at, external_reference)"
                    + " SELECT gen_random_uuid(), ?::timestamptz + make_interval(secs => n / 1000.0), 'r'"
                    + " FROM generate_series(1, 10000) AS n")) {
      statement.setObject(1, OffsetDateTime.ofInstant(BASE, ZoneOffset.UTC));
      statement.execute();
      admin.createStatement().execute("ANALYZE paging_test.keyset_bait");
    }
    String cursor = null;
    for (int page = 0; page < 99; page++) {
      PageRequest request =
          paging.read("limit=100" + (cursor == null ? "" : "&cursor=" + cursor), KEYSET, scope);
      cursor = request.page(query(request), Row::position).nextCursor();
    }
    PageRequest deep = paging.read("limit=100&cursor=" + cursor, KEYSET, scope);
    PageRequest first = paging.read("limit=100", KEYSET, scope);

    String deepPlan = explain(deep);
    System.out.println("Plano da página 100 de 100 (10.000 linhas):\n" + deepPlan);
    System.out.println("Plano da primeira página:\n" + explain(first));
    assertThat(query(deep)).hasSize(100);
    assertThat(deepPlan.toUpperCase(java.util.Locale.ROOT)).doesNotContain("OFFSET");
  }

  // Apoio

  private List<Row> traverse(int limit, @Nullable String reference) throws SQLException {
    // Trava proporcional à tabela: uma travessia que repete item para logo, em vez de andar até
    // milhares de páginas de uma linha.
    int ceiling = 2 * databaseOrder().size() + 2;
    List<Row> seen = new ArrayList<>();
    String cursor = null;
    do {
      String query =
          "limit="
              + limit
              + (reference == null ? "" : "&external_reference=" + reference)
              + (cursor == null ? "" : "&cursor=" + cursor);
      PageRequest request = paging.read(query, KEYSET, scope);
      Page<Row> page = request.page(query(request), Row::position);
      seen.addAll(page.data());
      cursor = page.nextCursor();
      assertThat(seen).as("travessia sem fim").hasSizeLessThanOrEqualTo(ceiling);
    } while (cursor != null);
    return seen;
  }

  private List<Row> query(PageRequest request) throws SQLException {
    PageSql sql =
        request.sql("created_at", "id", Map.of("external_reference", "external_reference"));
    try (Connection connection = database.connectAs("app_api")) {
      return jdbc(connection)
          .query(
              "SELECT id, created_at, external_reference FROM paging_test.keyset_bait WHERE "
                  + sql.where()
                  + " ORDER BY "
                  + sql.orderBy()
                  + " "
                  + sql.limit(),
              sql.parameters(),
              (rows, number) ->
                  new Row(
                      rows.getObject("id", UUID.class),
                      rows.getObject("created_at", OffsetDateTime.class).toInstant(),
                      rows.getString("external_reference")));
    }
  }

  private String explain(PageRequest request) throws SQLException {
    PageSql sql =
        request.sql("created_at", "id", Map.of("external_reference", "external_reference"));
    try (Connection connection = database.connectAs("app_api")) {
      return String.join(
          "\n",
          jdbc(connection)
              .queryForList(
                  "EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY OFF) SELECT id,"
                      + " created_at, external_reference FROM paging_test.keyset_bait WHERE "
                      + sql.where()
                      + " ORDER BY "
                      + sql.orderBy()
                      + " "
                      + sql.limit(),
                  sql.parameters(),
                  String.class));
    }
  }

  /** As linhas na ordem que o próprio banco dá, numa consulta só. */
  private List<Row> databaseOrder() throws SQLException {
    try (Connection connection = database.connectAs("app_api")) {
      return jdbc(connection)
          .query(
              "SELECT id, created_at, external_reference FROM paging_test.keyset_bait"
                  + " ORDER BY created_at DESC, id DESC",
              Map.of(),
              (rows, number) ->
                  new Row(
                      rows.getObject("id", UUID.class),
                      rows.getObject("created_at", OffsetDateTime.class).toInstant(),
                      rows.getString("external_reference")));
    }
  }

  private List<String> traverseTenant(TenantScope tenant, int limit) throws SQLException {
    List<String> labels = new ArrayList<>();
    String cursor = null;
    do {
      PageRequest request =
          paging.read(
              "limit=" + limit + (cursor == null ? "" : "&cursor=" + cursor), TENANT, tenant);
      PageSql sql = request.sql("created_at", "id", Map.of());
      List<Row> rows;
      try (Connection connection = database.connectAs("app_api")) {
        connection.setAutoCommit(false);
        openContext(connection, tenant);
        rows =
            jdbc(connection)
                .query(
                    "SELECT id, created_at, label FROM paging_test.tenant_page_bait WHERE "
                        + sql.where()
                        + " ORDER BY "
                        + sql.orderBy()
                        + " "
                        + sql.limit(),
                    sql.parameters(),
                    (result, number) ->
                        new Row(
                            result.getObject("id", UUID.class),
                            result.getObject("created_at", OffsetDateTime.class).toInstant(),
                            result.getString("label")));
        connection.rollback();
      }
      Page<Row> page = request.page(rows, Row::position);
      page.data().forEach(row -> labels.add(row.reference()));
      cursor = page.nextCursor();
    } while (cursor != null);
    return labels;
  }

  private static void openContext(Connection connection, TenantScope tenant) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT open_tenant_context(?, ?, ?, ?)")) {
      statement.setString(1, tenant.level() == TenantScope.Level.ORG ? "org" : "account");
      statement.setString(2, tenant.environment());
      statement.setObject(3, tenant.organizationId(), Types.OTHER);
      statement.setObject(4, tenant.accountId(), Types.OTHER);
      statement.execute();
    }
  }

  private static NamedParameterJdbcTemplate jdbc(Connection connection) {
    return new NamedParameterJdbcTemplate(new SingleConnectionDataSource(connection, true));
  }

  private static void insert(UUID id, Instant createdAt, String reference) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO paging_test.keyset_bait (id, created_at, external_reference)"
                    + " VALUES (?, ?, ?)")) {
      statement.setObject(1, id);
      statement.setObject(2, OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));
      statement.setString(3, reference);
      statement.executeUpdate();
    }
  }

  private static void insertTenant(UUID organization, UUID account, Instant createdAt, String label)
      throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO paging_test.tenant_page_bait"
                    + " (id, organization_id, account_id, environment, created_at, label)"
                    + " VALUES (?, ?, ?, 'production', ?, ?)")) {
      statement.setObject(1, UUID.randomUUID());
      statement.setObject(2, organization);
      statement.setObject(3, account);
      statement.setObject(4, OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));
      statement.setString(5, label);
      statement.executeUpdate();
    }
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  static String resource(String path) throws IOException {
    try (InputStream in = PagingKeysetIT.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("Recurso de teste ausente: " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
