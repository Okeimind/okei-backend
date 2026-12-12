package io.github.okeimind.db;

import static io.github.okeimind.db.EnvelopeFixtures.PRODUCTION;
import static io.github.okeimind.db.EnvelopeFixtures.openAccount;
import static io.github.okeimind.db.EnvelopeFixtures.strings;
import static io.github.okeimind.db.StatePaths.STATES;
import static io.github.okeimind.db.StatePaths.attempt;
import static io.github.okeimind.db.StatePaths.rowOf;
import static io.github.okeimind.db.StatePaths.walkTo;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.EnvelopeFixtures.Ids;
import io.github.okeimind.db.EnvelopeFixtures.Tenant;
import io.github.okeimind.envelopes.state.DocumentStatus;
import io.github.okeimind.envelopes.state.EnvelopeStatus;
import io.github.okeimind.envelopes.state.SignerStatus;
import io.github.okeimind.envelopes.state.SigningLinkStatus;
import io.github.okeimind.envelopes.state.StateMachine;
import io.github.okeimind.envelopes.state.StateMachines;
import io.github.okeimind.shared.UuidV7Generator;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A tabela de transições do Java e a do banco são a mesma: cada par de cada máquina recebe o mesmo
 * veredito pelo tipo Java e por {@code UPDATE} direto do {@code app_api}, e a função de tabela do
 * banco responde igual ao Java em todos os pares, inclusive o mesmo estado.
 */
@Testcontainers
class TransitionParityIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final Instant START = Instant.parse("2026-12-12T10:00:00.500Z");
  private static final UuidV7Generator IDS =
      new UuidV7Generator(Clock.fixed(START, ZoneOffset.UTC));
  private static final UUID ORG = IDS.next();
  private static final UUID ACCOUNT = IDS.next();
  private static final Tenant TENANT = new Tenant(ORG, ACCOUNT, PRODUCTION);

  private static final Map<String, Verdict> JAVA =
      Map.of(
          "envelope", verdict(StateMachines.ENVELOPE, EnvelopeStatus::fromValue),
          "document", verdict(StateMachines.DOCUMENT, DocumentStatus::fromValue),
          "signer", verdict(StateMachines.SIGNER, SignerStatus::fromValue),
          "signing_link", verdict(StateMachines.SIGNING_LINK, SigningLinkStatus::fromValue));

  private static MigratedPostgres database;
  private static UUID location;

  @FunctionalInterface
  interface Verdict {
    boolean allows(String from, String to);
  }

  private static <S extends Enum<S>> Verdict verdict(
      StateMachine<S> machine, Function<String, S> parse) {
    return (from, to) -> machine.allows(parse.apply(from), parse.apply(to));
  }

  @BeforeAll
  static void migrate() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, ORG, "org", START);
      TenantFixtures.createAccount(admin, ACCOUNT, ORG, PRODUCTION, "account", START);
      location = EnvelopeFixtures.storageLocation(admin, PRODUCTION);
    }
  }

  static Stream<Arguments> everyPair() {
    List<Arguments> pairs = new ArrayList<>();
    for (String machine : List.of("envelope", "document", "signer", "signing_link")) {
      for (String from : STATES.get(machine)) {
        for (String to : STATES.get(machine)) {
          pairs.add(Arguments.of(machine, from, to));
        }
      }
    }
    return pairs.stream();
  }

  @ParameterizedTest(name = "{0} {1} -> {2}")
  @MethodSource("everyPair")
  void javaAndDatabaseGiveTheSameVerdict(String machine, String from, String to)
      throws SQLException {
    boolean java = JAVA.get(machine).allows(from, to);
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openAccount(api, TENANT);
        assertThat(
                strings(
                    api,
                    "SELECT public.status_transition_allowed(?, ?, ?)::text",
                    machine,
                    from,
                    to))
            .as("função de tabela")
            .containsExactly(String.valueOf(java));
        if (from.equals(to)) {
          return;
        }
        Ids ids = EnvelopeFixtures.insertAll(api, IDS, location, TENANT, START);
        Instant at = walkTo(api, machine, ids, from, START).plusSeconds(1);
        String onDatabase = attempt(api, machine, rowOf(machine, ids), to, at);
        assertThat(onDatabase).as("UPDATE direto").isEqualTo(java ? "ok" : "EN001");
      } finally {
        api.rollback();
      }
    }
  }

  @Test
  void bothSidesHaveTheSameNumberOfTransitions() throws SQLException {
    long javaCount =
        everyPair()
            .map(Arguments::get)
            .filter(pair -> JAVA.get((String) pair[0]).allows((String) pair[1], (String) pair[2]))
            .count();
    try (Connection admin = database.admin()) {
      List<String> states = new ArrayList<>();
      everyPair()
          .map(Arguments::get)
          .forEach(pair -> states.add(pair[0] + "," + pair[1] + "," + pair[2]));
      long databaseCount = 0;
      for (String pair : states) {
        String[] parts = pair.split(",");
        if (strings(
                admin, "SELECT public.status_transition_allowed(?, ?, ?)::text", (Object[]) parts)
            .getFirst()
            .equals("true")) {
          databaseCount++;
        }
      }
      assertThat(databaseCount).isEqualTo(javaCount).isEqualTo(23);
    }
  }
}
