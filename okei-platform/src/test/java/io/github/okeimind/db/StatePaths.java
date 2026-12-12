package io.github.okeimind.db;

import io.github.okeimind.db.EnvelopeFixtures.Ids;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Leva uma linha de cada máquina a um estado pelas transições permitidas e aplica uma mudança de
 * estado por {@code UPDATE} direto, com os instantes coerentes com o destino: o estado novo grava o
 * próprio instante, igual a {@code status_changed_at} no envelope, e os anteriores ficam. Assim, a
 * recusa de um par vem só da tabela de transições.
 */
final class StatePaths {

  /** Tabela de cada máquina. */
  static final Map<String, String> TABLE_OF =
      Map.of(
          "envelope", "envelope",
          "document", "document",
          "signer", "signer",
          "signing_link", "signing_link");

  /** Estados de cada máquina, na ordem da enumeração. */
  static final Map<String, List<String>> STATES =
      Map.of(
          "envelope",
          List.of("in_progress", "concluding", "completed", "refused", "expired", "canceled"),
          "document",
          List.of("pending", "sealing", "completed", "no_final"),
          "signer",
          List.of("pending", "viewed", "signed", "refused", "canceled"),
          "signing_link",
          List.of("active", "blocked", "replaced", "read_only", "inactive"));

  /** Caminho do estado inicial até cada estado, pelas transições permitidas. */
  private static final Map<String, Map<String, List<String>>> PATHS =
      Map.of(
          "envelope",
          Map.of(
              "in_progress", List.of(),
              "concluding", List.of("concluding"),
              "completed", List.of("concluding", "completed"),
              "refused", List.of("refused"),
              "expired", List.of("expired"),
              "canceled", List.of("canceled")),
          "document",
          Map.of(
              "pending", List.of(),
              "sealing", List.of("sealing"),
              "completed", List.of("sealing", "completed"),
              "no_final", List.of("no_final")),
          "signer",
          Map.of(
              "pending", List.of(),
              "viewed", List.of("viewed"),
              "signed", List.of("signed"),
              "refused", List.of("refused"),
              "canceled", List.of("canceled")),
          "signing_link",
          Map.of(
              "active", List.of(),
              "blocked", List.of("blocked"),
              "replaced", List.of("replaced"),
              "read_only", List.of("read_only"),
              "inactive", List.of("inactive")));

  private StatePaths() {}

  static UUID rowOf(String machine, Ids ids) {
    return switch (machine) {
      case "envelope" -> ids.envelope();
      case "document" -> ids.document();
      case "signer" -> ids.signer();
      case "signing_link" -> ids.link();
      default -> throw new IllegalArgumentException(machine);
    };
  }

  /** Leva a linha da máquina ao estado, um passo por segundo depois de {@code start}. */
  static Instant walkTo(Connection connection, String machine, Ids ids, String state, Instant start)
      throws SQLException {
    Instant at = start;
    for (String step : PATHS.get(machine).get(state)) {
      at = at.plusSeconds(1);
      if (change(connection, machine, rowOf(machine, ids), step, at) != 1) {
        throw new IllegalStateException("path step not applied: " + machine + " " + step);
      }
    }
    return at;
  }

  /** {@code UPDATE} direto para o estado {@code to}, com o instante coerente com o destino. */
  static int change(Connection connection, String machine, UUID id, String to, Instant at)
      throws SQLException {
    return switch (machine) {
      case "envelope" -> {
        String column = envelopeInstant(to);
        yield EnvelopeFixtures.update(
            connection,
            "UPDATE public.envelope SET status = ?, status_changed_at = ?"
                + (column == null ? "" : ", " + column + " = ?")
                + " WHERE id = ?",
            column == null ? new Object[] {to, at, id} : new Object[] {to, at, at, id});
      }
      case "signer" -> {
        String column = signerInstant(to);
        yield EnvelopeFixtures.update(
            connection,
            "UPDATE public.signer SET status = ?"
                + (column == null ? "" : ", " + column + " = ?")
                + " WHERE id = ?",
            column == null ? new Object[] {to, id} : new Object[] {to, at, id});
      }
      case "document", "signing_link" ->
          EnvelopeFixtures.update(
              connection, "UPDATE public." + machine + " SET status = ? WHERE id = ?", to, id);
      default -> throw new IllegalArgumentException(machine);
    };
  }

  static @Nullable String envelopeInstant(String status) {
    return switch (status) {
      case "concluding" -> "concluding_at";
      case "completed" -> "concluded_at";
      case "refused" -> "refused_at";
      case "expired" -> "expired_at";
      case "canceled" -> "canceled_at";
      default -> null;
    };
  }

  static @Nullable String signerInstant(String status) {
    return switch (status) {
      case "viewed" -> "viewed_at";
      case "signed" -> "signed_at";
      case "refused" -> "refused_at";
      case "canceled" -> "canceled_at";
      default -> null;
    };
  }

  /** SQLSTATE da mudança, ou {@code ok}; a falha é desfeita até um savepoint. */
  static String attempt(Connection connection, String machine, UUID id, String to, Instant at)
      throws SQLException {
    var savepoint = connection.setSavepoint();
    try {
      int changed = change(connection, machine, id, to, at);
      return changed == 1 ? "ok" : "rows " + changed;
    } catch (SQLException e) {
      connection.rollback(savepoint);
      return e.getSQLState();
    }
  }

  /** Estado e instantes da linha, como texto, para conferir que nada mudou. */
  static String snapshot(Connection connection, String machine, UUID id) throws SQLException {
    String columns =
        switch (machine) {
          case "envelope" ->
              "status, status_changed_at, concluding_at, concluded_at, refused_at, expired_at,"
                  + " canceled_at, version";
          case "signer" -> "status, viewed_at, signed_at, refused_at, canceled_at";
          default -> "status";
        };
    return EnvelopeFixtures.strings(
            connection,
            "SELECT ROW(" + columns + ")::text FROM public." + machine + " WHERE id = ?",
            id)
        .getFirst();
  }
}
