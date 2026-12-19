package io.github.okeimind.privacy.internal.keys;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Verificação das partições da {@code signer_key}, sem tenant, pelo catálogo que o {@code
 * ks_maintainer} lê, contra a lista fixa daqui: exatamente as 16 partições de hash da migração
 * (módulo 16, restos 0 a 15), e em cada uma alvo de estatística 0 nas colunas secretas, a chave
 * primária em {@code key_ref}, o dono {@code ks_migrator}, nenhum privilégio do {@code ks_app} e o
 * {@code MAINTAIN} do {@code ks_maintainer}. Roda no começo de cada rodada da reescrita.
 *
 * <p>Cada desvio sai numa linha de log com o alerta {@value #ALERT}, o rótulo da partição e o item,
 * e soma na métrica {@value #METRIC}, que tem só o rótulo {@code partition} (o resto, de 0 a 15, ou
 * {@code other}) e conta os itens que falharam. A ausência de amostra em {@code pg_stats} não
 * entra: a visão esconde a coluna de quem não tem {@code SELECT} nela, e o {@code ks_maintainer}
 * veria sempre zero.
 */
public final class KeystorePartitionVerifier {

  public static final String METRIC = "okei.keystore.partition.unprotected";
  public static final String ALERT = "keystore_partition_unprotected";

  /** Colunas da {@code signer_key} fora das estatísticas do planejador. Lista fixa. */
  static final List<String> SECRET_COLUMNS = List.of("wrapped_key");

  static final String OWNER = "ks_migrator";

  private static final Logger LOG = LoggerFactory.getLogger(KeystorePartitionVerifier.class);

  /** Item que falhou. */
  public enum Item {
    /** Partição fora do módulo 16 ou com resto fora de 0 a 15. */
    BOUND("bound"),
    /** Resto de 0 a 15 sem partição: a inserção de chave desse resto falha. */
    MISSING("missing"),
    STATISTICS("statistics"),
    PRIMARY_KEY("primary_key"),
    OWNER("owner"),
    /** O {@code ks_app} tem algum privilégio na partição. */
    APP_GRANTS("app_grants"),
    /** O {@code ks_maintainer} não tem {@code MAINTAIN}: a partição não é reescrita. */
    MAINTAIN("maintain");

    private final String value;

    Item(String value) {
      this.value = value;
    }

    public String value() {
      return value;
    }
  }

  /** Um desvio, com o rótulo da partição e o item. */
  public record Finding(String partition, Item item) {}

  private final DataSource maintainer;
  private final MeterRegistry registry;
  private final Map<String, AtomicInteger> gauges = new ConcurrentHashMap<>();

  public KeystorePartitionVerifier(DataSource maintainer, MeterRegistry registry) {
    this.maintainer = maintainer;
    this.registry = registry;
    for (int remainder = 0; remainder < SignerKeyPartition.MODULUS; remainder++) {
      gauge(Integer.toString(remainder));
    }
  }

  /** Confere as partições, emite os alertas e devolve os desvios. */
  public List<Finding> verify() throws SQLException {
    List<Finding> findings = new ArrayList<>();
    boolean[] present = new boolean[SignerKeyPartition.MODULUS];
    try (Connection connection = maintainer.getConnection()) {
      for (Row row : rows(connection)) {
        String label = row.partition().label();
        if (row.partition().expected()) {
          present[row.partition().remainder()] = true;
        } else {
          findings.add(new Finding(label, Item.BOUND));
        }
        if (!row.secretColumnsWithoutStatistics()) {
          findings.add(new Finding(label, Item.STATISTICS));
        }
        if (!row.primaryKey()) {
          findings.add(new Finding(label, Item.PRIMARY_KEY));
        }
        if (!OWNER.equals(row.owner())) {
          findings.add(new Finding(label, Item.OWNER));
        }
        if (row.appPrivilege()) {
          findings.add(new Finding(label, Item.APP_GRANTS));
        }
        if (!row.maintain()) {
          findings.add(new Finding(label, Item.MAINTAIN));
        }
      }
    }
    for (int remainder = 0; remainder < SignerKeyPartition.MODULUS; remainder++) {
      if (!present[remainder]) {
        findings.add(new Finding(Integer.toString(remainder), Item.MISSING));
      }
    }
    publish(findings);
    return findings;
  }

  private void publish(List<Finding> findings) {
    Map<String, Integer> counts = new TreeMap<>();
    gauges.keySet().forEach(label -> counts.put(label, 0));
    for (Finding finding : findings) {
      counts.merge(finding.partition(), 1, Integer::sum);
      LOG.atError()
          .addKeyValue("alert", ALERT)
          .addKeyValue("partition", finding.partition())
          .addKeyValue("item", finding.item().value())
          .log(
              "{}: signer_key partition {} fails {}",
              ALERT,
              finding.partition(),
              finding.item().value());
    }
    counts.forEach((label, count) -> gauge(label).set(count));
  }

  private AtomicInteger gauge(String label) {
    return gauges.computeIfAbsent(
        label,
        key -> {
          AtomicInteger value = new AtomicInteger();
          Gauge.builder(METRIC, value, AtomicInteger::get)
              .tags(Tags.of("partition", key))
              .strongReference(true)
              .register(registry);
          return value;
        });
  }

  private record Row(
      SignerKeyPartition partition,
      String owner,
      boolean secretColumnsWithoutStatistics,
      boolean primaryKey,
      boolean appPrivilege,
      boolean maintain) {}

  private static List<Row> rows(Connection connection) throws SQLException {
    List<Row> rows = new ArrayList<>();
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT c.oid::pg_catalog.regclass::text,"
                + " pg_catalog.pg_get_expr(c.relpartbound, c.oid),"
                + " pg_catalog.pg_get_userbyid(c.relowner),"
                + " (SELECT count(*) FROM pg_catalog.pg_attribute a"
                + "   WHERE a.attrelid = c.oid AND a.attname = ANY (?) AND NOT a.attisdropped"
                + "   AND a.attstattarget = 0) = cardinality(?::text[]),"
                + " EXISTS (SELECT 1 FROM pg_catalog.pg_index x"
                + "   JOIN pg_catalog.pg_attribute k ON k.attrelid = x.indrelid"
                + "     AND k.attnum = x.indkey[0]"
                + "   WHERE x.indrelid = c.oid AND x.indisprimary AND x.indisvalid"
                + "   AND x.indnkeyatts = 1 AND k.attname = 'key_ref'),"
                + " pg_catalog.has_table_privilege('ks_app', c.oid,"
                + "   'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN'),"
                + " pg_catalog.has_table_privilege('ks_maintainer', c.oid, 'MAINTAIN')"
                + " FROM pg_catalog.pg_inherits i"
                + " JOIN pg_catalog.pg_class c ON c.oid = i.inhrelid"
                + " WHERE i.inhparent = 'public.signer_key'::regclass")) {
      String[] columns = SECRET_COLUMNS.toArray(String[]::new);
      statement.setArray(1, connection.createArrayOf("text", columns));
      statement.setArray(2, connection.createArrayOf("text", columns));
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          rows.add(
              new Row(
                  SignerKeyPartition.of(result.getString(1), result.getString(2)),
                  result.getString(3),
                  result.getBoolean(4),
                  result.getBoolean(5),
                  result.getBoolean(6),
                  result.getBoolean(7)));
        }
      }
    }
    return rows;
  }

  @Override
  public String toString() {
    return "KeystorePartitionVerifier";
  }
}
