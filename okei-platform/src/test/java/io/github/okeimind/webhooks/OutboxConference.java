package io.github.okeimind.webhooks;

import java.sql.Array;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Conferência de teste entre a trilha e o outbox, pelo administrador, sobre os envelopes dados.
 * Devolve um texto por problema: evento de webhook sem linha de outbox, linha de outbox sem evento
 * de trilha ou com outro tipo, par {@code (envelope_id, sequence)} ou {@code event_id} repetido,
 * {@code seq} da trilha com buraco e {@code sequence} fora da ordem dos {@code event_id} no
 * envelope.
 */
final class OutboxConference {

  private OutboxConference() {}

  static List<String> check(Connection admin, List<UUID> envelopes, List<String> eligible)
      throws SQLException {
    Array ids = admin.createArrayOf("uuid", envelopes.toArray());
    Array types = admin.createArrayOf("text", eligible.toArray());
    List<String> problems = new ArrayList<>();
    problems.addAll(
        labeled(
            "webhook event without outbox",
            OutboxFixtures.rows(
                admin,
                "SELECT e.scope_id || ':' || e.seq FROM public.audit_event e"
                    + " WHERE e.scope_type = 'envelope' AND e.scope_id = ANY (?)"
                    + " AND e.event_type = ANY (?) AND (SELECT count(*) FROM public.outbox_event o"
                    + " WHERE o.envelope_id = e.scope_id AND o.sequence = e.seq"
                    + " AND o.type = e.event_type AND o.environment = e.environment) <> 1",
                ids,
                types)));
    problems.addAll(
        labeled(
            "outbox without trail",
            OutboxFixtures.rows(
                admin,
                "SELECT o.event_id FROM public.outbox_event o WHERE o.envelope_id = ANY (?)"
                    + " AND NOT EXISTS (SELECT 1 FROM public.audit_event e"
                    + " WHERE e.scope_type = 'envelope' AND e.scope_id = o.envelope_id"
                    + " AND e.seq = o.sequence AND e.event_type = o.type"
                    + " AND e.environment = o.environment)",
                ids)));
    problems.addAll(
        labeled(
            "not eligible in the outbox",
            OutboxFixtures.rows(
                admin,
                "SELECT o.event_id FROM public.outbox_event o WHERE o.envelope_id = ANY (?)"
                    + " AND NOT (o.type = ANY (?))",
                ids,
                types)));
    problems.addAll(
        labeled(
            "repeated sequence",
            OutboxFixtures.rows(
                admin,
                "SELECT envelope_id || ':' || sequence FROM public.outbox_event"
                    + " WHERE envelope_id = ANY (?) GROUP BY envelope_id, sequence"
                    + " HAVING count(*) > 1",
                ids)));
    problems.addAll(
        labeled(
            "repeated event id",
            OutboxFixtures.rows(
                admin,
                "SELECT event_id FROM public.outbox_event WHERE envelope_id = ANY (?)"
                    + " GROUP BY event_id HAVING count(*) > 1",
                ids)));
    problems.addAll(
        labeled(
            "trail with a hole",
            OutboxFixtures.rows(
                admin,
                "SELECT scope_id FROM public.audit_event WHERE scope_type = 'envelope'"
                    + " AND scope_id = ANY (?) GROUP BY scope_id"
                    + " HAVING max(seq) <> count(*) OR count(DISTINCT seq) <> count(*)",
                ids)));
    problems.addAll(
        labeled(
            "sequence out of order",
            OutboxFixtures.rows(
                admin,
                "SELECT envelope_id || ':' || sequence FROM (SELECT envelope_id, sequence,"
                    + " lag(sequence) OVER (PARTITION BY envelope_id ORDER BY event_id) AS before"
                    + " FROM public.outbox_event WHERE envelope_id = ANY (?)) s"
                    + " WHERE before IS NOT NULL AND sequence <= before",
                ids)));
    return problems;
  }

  /** Eventos de trilha e linhas de outbox do envelope. */
  static long[] counts(Connection admin, UUID envelope) throws SQLException {
    return new long[] {
      OutboxFixtures.count(
          admin,
          "SELECT count(*) FROM public.audit_event WHERE scope_type = 'envelope'"
              + " AND scope_id = ?",
          envelope),
      OutboxFixtures.count(
          admin, "SELECT count(*) FROM public.outbox_event WHERE envelope_id = ?", envelope)
    };
  }

  static long total(Connection admin, String table, List<UUID> envelopes) throws SQLException {
    String column = table.equals("audit_event") ? "scope_id" : "envelope_id";
    return OutboxFixtures.count(
        admin,
        "SELECT count(*) FROM public." + table + " WHERE " + column + " = ANY (?)",
        admin.createArrayOf("uuid", envelopes.toArray()));
  }

  private static List<String> labeled(String label, List<String> rows) {
    return rows.stream().map(row -> label + " " + row).toList();
  }
}
