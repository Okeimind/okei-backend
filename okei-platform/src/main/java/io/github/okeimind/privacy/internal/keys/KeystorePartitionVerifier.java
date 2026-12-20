package io.github.okeimind.privacy.internal.keys;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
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
  public static final String PLAN_METRIC = "okei.keystore.app.plan.unprotected";
  public static final String PLAN_ALERT = "keystore_app_plan_unprotected";

  /** Rótulo do desvio que não é de partição: o ajuste de plano do {@code ks_app}. */
  public static final String APP = "ks_app";

  /** Rótulo dos desvios da tabela pai. */
  public static final String PARENT = "parent";

  /** Privilégios de tabela de quem não é dono, esperados na pai. Lista fixa. */
  static final Set<String> PARENT_GRANTS = Set.of("ks_app INSERT", "ks_app SELECT");

  /** Privilégios de tabela de quem não é dono, esperados em cada partição. Lista fixa. */
  static final Set<String> PARTITION_GRANTS = Set.of("ks_maintainer MAINTAIN");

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
    /**
     * O {@code ks_app} (ou {@code PUBLIC}) tem privilégio de tabela ou de coluna fora da matriz: na
     * partição, nenhum; na pai, só {@code SELECT} e {@code INSERT} de tabela.
     */
    APP_GRANTS("app_grants"),
    /** Outro papel tem privilégio de tabela ou de coluna fora da matriz. */
    EXTRA_GRANTS("extra_grants"),
    /** Índice de expressão ou parcial: as estatísticas dele guardam valores das colunas. */
    EXPRESSION_INDEX("expression_index"),
    /** Estatística estendida na tabela: os dados dela guardam valores das colunas. */
    EXTENDED_STATISTICS("extended_statistics"),
    /**
     * Partição que é ela mesma particionada: as folhas ficam fora da verificação e da reescrita.
     */
    SUBPARTITION("subpartition"),
    /** Visão sobre a tabela: com grant ao {@code ks_app}, ela lê ou apaga chave por fora. */
    DEPENDENT_VIEW("dependent_view"),
    /** Privilégio padrão de tabelas do {@code ks_migrator}: a tabela criada depois o herda. */
    DEFAULT_PRIVILEGES("default_privileges"),
    /**
     * Função {@code SECURITY DEFINER} que o {@code ks_app} executa, além da {@code
     * destroy_signer_key}: ela roda com o privilégio do dono e pode apagar chave sem lápide.
     */
    APP_FUNCTIONS("app_functions"),
    /** O {@code ks_maintainer} não tem {@code MAINTAIN}: a partição não é reescrita. */
    MAINTAIN("maintain"),
    /**
     * O {@code ks_app} perdeu o {@code plan_cache_mode = force_custom_plan} do papel: o plano
     * genérico volta a travar todas as partições, e a leitura espera a partição em reescrita.
     */
    PLAN_CACHE_MODE("plan_cache_mode");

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
  private final Duration lockTimeout;
  private final MeterRegistry registry;
  private final Map<String, AtomicInteger> gauges = new ConcurrentHashMap<>();
  private final AtomicInteger planGauge = new AtomicInteger();

  public KeystorePartitionVerifier(DataSource maintainer, MeterRegistry registry) {
    this(maintainer, registry, KeystoreRewrite.DEFAULT_LOCK_TIMEOUT);
  }

  public KeystorePartitionVerifier(
      DataSource maintainer, MeterRegistry registry, Duration lockTimeout) {
    this.maintainer = maintainer;
    this.lockTimeout = lockTimeout;
    this.registry = registry;
    for (int remainder = 0; remainder < SignerKeyPartition.MODULUS; remainder++) {
      gauge(Integer.toString(remainder));
    }
    Gauge.builder(PLAN_METRIC, planGauge, AtomicInteger::get)
        .strongReference(true)
        .register(registry);
  }

  /** Confere as partições, emite os alertas e devolve os desvios. */
  public List<Finding> verify() throws SQLException {
    List<Finding> findings = new ArrayList<>();
    boolean[] present = new boolean[SignerKeyPartition.MODULUS];
    try (Connection connection = KeystoreSessions.open(maintainer, lockTimeout)) {
      if (!appPlansWithItsValues(connection)) {
        findings.add(new Finding(APP, Item.PLAN_CACHE_MODE));
      }
      for (Row row : rows(connection)) {
        String label = row.parent() ? PARENT : row.partition().label();
        Set<Item> items = new LinkedHashSet<>();
        if (!row.parent()) {
          if (row.partition().expected()) {
            present[row.partition().remainder()] = true;
          } else {
            items.add(Item.BOUND);
          }
        }
        if (!row.secretColumnsWithoutStatistics()) {
          items.add(Item.STATISTICS);
        }
        if (!row.primaryKey()) {
          items.add(Item.PRIMARY_KEY);
        }
        if (!OWNER.equals(row.owner())) {
          items.add(Item.OWNER);
        }
        Set<String> expected = row.parent() ? PARENT_GRANTS : PARTITION_GRANTS;
        for (String grant : row.tableGrants()) {
          if (!expected.contains(grant)) {
            items.add(grantItem(grant));
          }
        }
        for (String grant : row.columnGrants()) {
          items.add(grantItem(grant));
        }
        if (row.appTablePrivilege() || row.appColumnPrivilege()) {
          items.add(Item.APP_GRANTS);
        }
        if (!row.parent() && !row.maintain()) {
          items.add(Item.MAINTAIN);
        }
        if (row.expressionIndex()) {
          items.add(Item.EXPRESSION_INDEX);
        }
        if (row.extendedStatistics()) {
          items.add(Item.EXTENDED_STATISTICS);
        }
        if (!row.parent() && row.subpartitioned()) {
          items.add(Item.SUBPARTITION);
        }
        if (row.dependentView()) {
          items.add(Item.DEPENDENT_VIEW);
        }
        if (row.defaultPrivileges()) {
          items.add(Item.DEFAULT_PRIVILEGES);
        }
        if (row.appFunctions()) {
          items.add(Item.APP_FUNCTIONS);
        }
        items.forEach(item -> findings.add(new Finding(label, item)));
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
    planGauge.set(0);
    for (Finding finding : findings) {
      if (finding.item() == Item.PLAN_CACHE_MODE) {
        planGauge.set(1);
        LOG.atError()
            .addKeyValue("alert", PLAN_ALERT)
            .log("{}: ks_app role lost plan_cache_mode = force_custom_plan", PLAN_ALERT);
        continue;
      }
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

  /**
   * O papel {@code ks_app} tem {@code plan_cache_mode = force_custom_plan} em {@code
   * pg_db_role_setting}, para o banco todo ou para este banco, e nenhum ajuste deste banco o troca.
   * A configuração de sessão ({@code SET}, {@code options} da conexão) não aparece no catálogo e
   * fica fora.
   */
  private static boolean appPlansWithItsValues(Connection connection) throws SQLException {
    try (PreparedStatement statement =
            connection.prepareStatement(
                "SELECT lower(coalesce((SELECT split_part(c, '=', 2)"
                    + " FROM pg_catalog.pg_db_role_setting s"
                    + " CROSS JOIN LATERAL unnest(s.setconfig) AS c"
                    + " WHERE s.setrole = (SELECT oid FROM pg_catalog.pg_roles"
                    + "   WHERE rolname = 'ks_app')"
                    + " AND s.setdatabase IN (0, (SELECT oid FROM pg_catalog.pg_database"
                    + "   WHERE datname = current_database()))"
                    + " AND split_part(c, '=', 1) = 'plan_cache_mode'"
                    + " ORDER BY s.setdatabase DESC LIMIT 1), '')) = 'force_custom_plan'");
        ResultSet result = statement.executeQuery()) {
      result.next();
      return result.getBoolean(1);
    }
  }

  /** O privilégio de quem é: do {@code ks_app} ou de {@code PUBLIC}, ou de outro papel. */
  private static Item grantItem(String grant) {
    return grant.startsWith("ks_app ") || grant.startsWith("public ")
        ? Item.APP_GRANTS
        : Item.EXTRA_GRANTS;
  }

  private record Row(
      boolean dependentView,
      boolean defaultPrivileges,
      boolean appFunctions,
      boolean parent,
      SignerKeyPartition partition,
      String owner,
      boolean secretColumnsWithoutStatistics,
      boolean primaryKey,
      List<String> tableGrants,
      List<String> columnGrants,
      boolean appTablePrivilege,
      boolean appColumnPrivilege,
      boolean maintain,
      boolean expressionIndex,
      boolean extendedStatistics,
      boolean subpartitioned) {}

  /**
   * A pai e cada partição, só pelo catálogo: o limite sai do texto de {@code relpartbound}, e
   * nenhuma consulta abre ou trava as tabelas. Os privilégios de tabela e de coluna saem de {@code
   * relacl} e {@code attacl} (sem o dono), e os efetivos do {@code ks_app}, que incluem os de
   * {@code PUBLIC} e os herdados de outro papel, de {@code has_table_privilege} e {@code
   * has_any_column_privilege}.
   */
  private static List<Row> rows(Connection connection) throws SQLException {
    List<Row> rows = new ArrayList<>();
    try (PreparedStatement statement =
        connection.prepareStatement(
            "WITH rel AS ("
                + " SELECT 'public.signer_key'::regclass::oid AS oid, true AS parent"
                + " UNION ALL SELECT i.inhrelid, false FROM pg_catalog.pg_inherits i"
                + " WHERE i.inhparent = 'public.signer_key'::regclass)"
                + " SELECT rel.parent, c.oid::pg_catalog.regclass::text, c.relpartbound::text,"
                + " pg_catalog.pg_get_userbyid(c.relowner),"
                + " (SELECT count(*) FROM pg_catalog.pg_attribute a"
                + "   WHERE a.attrelid = c.oid AND a.attname = ANY (?) AND NOT a.attisdropped"
                + "   AND a.attstattarget = 0) = cardinality(?::text[]),"
                + " EXISTS (SELECT 1 FROM pg_catalog.pg_index x"
                + "   JOIN pg_catalog.pg_attribute k ON k.attrelid = x.indrelid"
                + "     AND k.attnum = x.indkey[0]"
                + "   WHERE x.indrelid = c.oid AND x.indisprimary AND x.indisvalid"
                + "   AND x.indnkeyatts = 1 AND k.attname = 'key_ref'),"
                + " ARRAY(SELECT coalesce(r.rolname, 'public') || ' ' || g.privilege_type"
                + "   || CASE WHEN g.is_grantable THEN ' grantable' ELSE '' END"
                + "   FROM pg_catalog.aclexplode(c.relacl) g"
                + "   LEFT JOIN pg_catalog.pg_roles r ON r.oid = g.grantee"
                + "   WHERE g.grantee <> c.relowner ORDER BY 1),"
                + " ARRAY(SELECT coalesce(r.rolname, 'public') || ' ' || t.attname || ' '"
                + "   || g.privilege_type || CASE WHEN g.is_grantable THEN ' grantable' ELSE '' END"
                + "   FROM pg_catalog.pg_attribute t"
                + "   CROSS JOIN LATERAL pg_catalog.aclexplode(t.attacl) g"
                + "   LEFT JOIN pg_catalog.pg_roles r ON r.oid = g.grantee"
                + "   WHERE t.attrelid = c.oid AND t.attacl IS NOT NULL"
                + "   AND g.grantee <> c.relowner ORDER BY 1),"
                + " pg_catalog.has_table_privilege('ks_app', c.oid, CASE WHEN rel.parent"
                + "   THEN 'UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN'"
                + "   ELSE 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN'"
                + "   END),"
                + " pg_catalog.has_any_column_privilege('ks_app', c.oid, CASE WHEN rel.parent"
                + "   THEN 'UPDATE, REFERENCES' ELSE 'SELECT, INSERT, UPDATE, REFERENCES' END),"
                + " pg_catalog.has_table_privilege('ks_maintainer', c.oid, 'MAINTAIN'),"
                + " EXISTS (SELECT 1 FROM pg_catalog.pg_index x WHERE x.indrelid = c.oid"
                + "   AND (x.indexprs IS NOT NULL OR x.indpred IS NOT NULL)),"
                + " EXISTS (SELECT 1 FROM pg_catalog.pg_statistic_ext e WHERE e.stxrelid = c.oid),"
                + " c.relkind = 'p',"
                + " EXISTS (SELECT 1 FROM pg_catalog.pg_depend d"
                + "   JOIN pg_catalog.pg_rewrite w ON w.oid = d.objid"
                + "   WHERE d.classid = 'pg_catalog.pg_rewrite'::regclass AND d.refobjid = c.oid"
                + "   AND w.ev_class <> c.oid),"
                + " rel.parent AND EXISTS (SELECT 1 FROM pg_catalog.pg_default_acl a"
                + "   JOIN pg_catalog.pg_roles o ON o.oid = a.defaclrole"
                + "   WHERE o.rolname = 'ks_migrator' AND a.defaclobjtype IN ('r', 'S')),"
                + " rel.parent AND EXISTS (SELECT 1 FROM pg_catalog.pg_proc f"
                + "   JOIN pg_catalog.pg_namespace n ON n.oid = f.pronamespace"
                + "   WHERE f.prosecdef AND n.nspname NOT IN ('pg_catalog', 'information_schema')"
                + "   AND NOT (n.nspname = 'public' AND f.proname = 'destroy_signer_key'"
                + "     AND f.proargtypes = '2950 1184 25'::pg_catalog.oidvector)"
                + "   AND pg_catalog.has_function_privilege('ks_app', f.oid, 'EXECUTE'))"
                + " FROM rel JOIN pg_catalog.pg_class c ON c.oid = rel.oid")) {
      String[] columns = SECRET_COLUMNS.toArray(String[]::new);
      statement.setArray(1, connection.createArrayOf("text", columns));
      statement.setArray(2, connection.createArrayOf("text", columns));
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          rows.add(
              new Row(
                  result.getBoolean(15),
                  result.getBoolean(16),
                  result.getBoolean(17),
                  result.getBoolean(1),
                  SignerKeyPartition.of(result.getString(2), result.getString(3)),
                  result.getString(4),
                  result.getBoolean(5),
                  result.getBoolean(6),
                  strings(result.getArray(7)),
                  strings(result.getArray(8)),
                  result.getBoolean(9),
                  result.getBoolean(10),
                  result.getBoolean(11),
                  result.getBoolean(12),
                  result.getBoolean(13),
                  result.getBoolean(14)));
        }
      }
    }
    return rows;
  }

  private static List<String> strings(java.sql.@Nullable Array array) throws SQLException {
    if (array == null) {
      return List.of();
    }
    Object values = array.getArray();
    return values instanceof String[] texts ? List.of(texts) : List.of();
  }

  @Override
  public String toString() {
    return "KeystorePartitionVerifier";
  }
}
