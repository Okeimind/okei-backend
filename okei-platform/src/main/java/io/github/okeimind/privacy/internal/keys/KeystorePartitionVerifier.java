package io.github.okeimind.privacy.internal.keys;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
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
 * <p>Fora das partições, a mesma verificação confere os gatilhos da pai, das partições, da {@code
 * kek}, da {@code tombstone_log}, da {@code maintenance_run} e da {@code signer_key_rewrite} contra
 * a lista fixa {@link #TRIGGERS}, as funções {@code SECURITY DEFINER} que o {@code ks_app} executa
 * em qualquer esquema (menos as do sistema, pelo {@code oid}) e o corpo, o {@code search_path}, o
 * dono e o {@code SECURITY DEFINER} da {@code destroy_signer_key}, e o mesmo da função do gatilho
 * da {@code maintenance_run}, que não é {@code SECURITY DEFINER}. Um gatilho dispara com o
 * privilégio do dono da função dele sem que o {@code EXECUTE} seja conferido, e uma função trocada
 * apaga chave sem lápide pelo único caminho que o {@code ks_app} tem.
 *
 * <p>Cada desvio sai numa linha de log com o alerta {@value #ALERT}, o rótulo da partição e o item,
 * e soma na métrica {@value #METRIC}, que tem só o rótulo {@code partition} (o resto, de 0 a 15,
 * {@code other} ou a tabela: {@code parent}, {@code kek}, {@code tombstone_log}, {@code
 * maintenance_run} ou {@code signer_key_rewrite}) e conta os itens que falharam. A ausência de
 * amostra em {@code pg_stats} não entra: a visão esconde a coluna de quem não tem {@code SELECT}
 * nela, e o {@code ks_maintainer} veria sempre zero.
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

  /** Rótulos dos gatilhos das tabelas que não são a {@code signer_key}. */
  public static final String KEK = "kek";

  public static final String TOMBSTONE_LOG = "tombstone_log";
  public static final String MAINTENANCE_RUN = "maintenance_run";
  public static final String SIGNER_KEY_REWRITE = "signer_key_rewrite";

  /**
   * Gatilhos esperados nas tabelas lidas, fora os internos do sistema (os das chaves estrangeiras).
   * Lista fixa, todos habilitados ({@code O}): os dois da {@code tombstone_log} e o da {@code
   * maintenance_run}, que grava os instantes do ciclo de WAL com o relógio do banco.
   */
  static final Set<Trigger> TRIGGERS =
      Set.of(
          new Trigger(
              MAINTENANCE_RUN,
              "maintenance_run_database_time",
              "BEFORE ROW INSERT UPDATE",
              "public.maintenance_run_database_time()",
              "O"),
          new Trigger(
              TOMBSTONE_LOG,
              "tombstone_log_append_only",
              "BEFORE ROW DELETE UPDATE",
              "public.tombstone_log_append_only()",
              "O"),
          new Trigger(
              TOMBSTONE_LOG,
              "tombstone_log_no_truncate",
              "BEFORE STATEMENT TRUNCATE",
              "public.tombstone_log_append_only()",
              "O"));

  /**
   * Regras esperadas nas mesmas tabelas dos gatilhos, como {@code rótulo nome}. Lista fixa e vazia:
   * nenhuma migração cria regra nelas.
   */
  static final Set<String> RULES = Set.of();

  /**
   * Funções {@code SECURITY DEFINER} que o {@code ks_maintainer} executa por migração, como {@code
   * esquema.nome(oids dos tipos)}: as duas {@code secret_column_statistics}, sem argumento e com
   * {@code regclass}. Lista fixa.
   */
  static final Set<String> MAINTAINER_FUNCTIONS =
      Set.of("public.secret_column_statistics()", "public.secret_column_statistics(2205)");

  /** SHA-256 do texto do corpo ({@code prosrc}, em UTF-8) da {@code destroy_signer_key}. */
  static final String DESTROY_BODY_SHA256 =
      "adc4d93d3813e17482ad41df07ee4b1db2b3b83a937663b265df576247c72d24";

  /** SHA-256 do texto do corpo da {@code maintenance_run_database_time}. */
  static final String DATABASE_TIME_BODY_SHA256 =
      "b4ca906c4f24b2d77d3d90d74701566502bff3b4743f7cab75d058c99a45a3e9";

  /** Ajustes das duas funções conferidas ({@code proconfig}), como o catálogo os guarda. */
  static final List<String> FUNCTION_CONFIG = List.of("search_path=pg_catalog, pg_temp");

  /** Primeiro {@code oid} de objeto criado depois do {@code initdb}: abaixo dele, só o sistema. */
  static final int FIRST_NORMAL_OID = 16384;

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
    PLAN_CACHE_MODE("plan_cache_mode"),
    /**
     * Gatilho fora da lista fixa {@link #TRIGGERS}, ou um dos esperados com outra função, outro
     * momento, outro evento, desabilitado ou ausente. A função do gatilho roda com o privilégio do
     * dono dela, e o {@code EXECUTE} não é conferido para função de gatilho.
     */
    TRIGGER("trigger"),
    /**
     * A {@code destroy_signer_key(uuid, timestamptz, text)} ausente, com outro corpo, outro {@code
     * search_path}, outro dono ou sem {@code SECURITY DEFINER}.
     */
    DESTROY_FUNCTION("destroy_function"),
    /**
     * A função do gatilho da {@code maintenance_run} ausente, com outro corpo, outro {@code
     * search_path}, outro dono ou com {@code SECURITY DEFINER}: trocada, ela aceita um instante
     * escolhido por quem grava, e um ciclo de WAL parado parece concluído.
     */
    DATABASE_TIME_FUNCTION("database_time_function"),
    /**
     * Regra ({@code CREATE RULE}) na pai, numa partição, na {@code kek}, na {@code tombstone_log},
     * na {@code maintenance_run} ou na {@code signer_key_rewrite}: a ação dela roda com o
     * privilégio do dono da tabela, junto com o comando de quem grava.
     */
    RULE("rule"),
    /**
     * Função {@code SECURITY DEFINER} que o {@code ks_maintainer} executa, além das duas {@code
     * secret_column_statistics}: uma restrição ou expressão que a chame roda com o privilégio do
     * dono na gravação de estado da rodada.
     */
    MAINTAINER_FUNCTIONS("maintainer_functions");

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

  /**
   * Um gatilho como a verificação o compara: o rótulo da tabela, o nome, o disparo (momento, nível
   * e eventos, com {@code WHEN}, colunas ou argumentos quando houver), a função com o esquema e o
   * estado ({@code tgenabled}).
   */
  record Trigger(String label, String name, String firing, String function, String enabled) {}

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
      Set<String> triggerLabels = new LinkedHashSet<>();
      Set<Trigger> triggers = triggers(connection);
      for (Trigger trigger : triggers) {
        if (!TRIGGERS.contains(trigger)) {
          triggerLabels.add(trigger.label());
        }
      }
      for (Trigger expected : TRIGGERS) {
        if (!triggers.contains(expected)) {
          triggerLabels.add(expected.label());
        }
      }
      triggerLabels.forEach(label -> findings.add(new Finding(label, Item.TRIGGER)));
      Set<String> ruleLabels = new LinkedHashSet<>();
      for (String rule : rules(connection)) {
        if (!RULES.contains(rule)) {
          ruleLabels.add(rule.substring(0, rule.indexOf(' ')));
        }
      }
      ruleLabels.forEach(label -> findings.add(new Finding(label, Item.RULE)));
      if (!MAINTAINER_FUNCTIONS.containsAll(maintainerFunctions(connection))) {
        findings.add(new Finding(PARENT, Item.MAINTAINER_FUNCTIONS));
      }
      if (!destroyFunctionAsMigrated(connection)) {
        findings.add(new Finding(PARENT, Item.DESTROY_FUNCTION));
      }
      if (!databaseTimeFunctionAsMigrated(connection)) {
        findings.add(new Finding(MAINTENANCE_RUN, Item.DATABASE_TIME_FUNCTION));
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

  /**
   * Gatilhos que não são internos do sistema na pai, em cada partição que o catálogo lista, na
   * {@code kek}, na {@code tombstone_log}, na {@code maintenance_run} e na {@code
   * signer_key_rewrite}, só pelo catálogo. O gatilho de linha da pai é clonado em cada partição, e
   * aparece em todas.
   */
  private static Set<Trigger> triggers(Connection connection) throws SQLException {
    Set<Trigger> triggers = new LinkedHashSet<>();
    try (PreparedStatement statement =
            connection.prepareStatement(
                TABLES
                    + " SELECT rel.label, c.oid::pg_catalog.regclass::text, c.relpartbound::text,"
                    + " t.tgname, t.tgtype, t.tgenabled::text,"
                    + " t.tgqual IS NULL AND t.tgnargs = 0"
                    + "   AND cardinality(t.tgattr::pg_catalog.int2[]) = 0,"
                    + " n.nspname || '.' || p.proname || '('"
                    + "   || pg_catalog.pg_get_function_identity_arguments(p.oid) || ')'"
                    + " FROM rel JOIN pg_catalog.pg_class c ON c.oid = rel.oid"
                    + " JOIN pg_catalog.pg_trigger t ON t.tgrelid = rel.oid AND NOT t.tgisinternal"
                    + " JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid"
                    + " JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace");
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        String label = result.getString(1);
        if (label == null) {
          label = SignerKeyPartition.of(result.getString(2), result.getString(3)).label();
        }
        triggers.add(
            new Trigger(
                label,
                result.getString(4),
                firing(result.getInt(5), result.getBoolean(7)),
                result.getString(8),
                result.getString(6)));
      }
    }
    return triggers;
  }

  /** As tabelas lidas por gatilho e por regra, com o rótulo; {@code NULL} nas partições. */
  private static final String TABLES =
      "WITH rel AS ("
          + " SELECT 'public.signer_key'::regclass::oid AS oid, '"
          + PARENT
          + "' AS label"
          + " UNION ALL SELECT i.inhrelid, NULL FROM pg_catalog.pg_inherits i"
          + " WHERE i.inhparent = 'public.signer_key'::regclass"
          + " UNION ALL SELECT 'public.kek'::regclass::oid, '"
          + KEK
          + "' UNION ALL SELECT 'public.tombstone_log'::regclass::oid, '"
          + TOMBSTONE_LOG
          + "' UNION ALL SELECT 'public.maintenance_run'::regclass::oid, '"
          + MAINTENANCE_RUN
          + "' UNION ALL SELECT 'public.signer_key_rewrite'::regclass::oid, '"
          + SIGNER_KEY_REWRITE
          + "')";

  /**
   * Regras das mesmas tabelas dos gatilhos, como {@code rótulo nome}, só pelo catálogo ({@code
   * pg_rewrite}). A regra de outra tabela que cita a pai ou uma partição fica com o {@code
   * dependent_view}.
   */
  private static Set<String> rules(Connection connection) throws SQLException {
    Set<String> rules = new LinkedHashSet<>();
    try (PreparedStatement statement =
            connection.prepareStatement(
                TABLES
                    + " SELECT rel.label, c.oid::pg_catalog.regclass::text, c.relpartbound::text,"
                    + " w.rulename"
                    + " FROM rel JOIN pg_catalog.pg_class c ON c.oid = rel.oid"
                    + " JOIN pg_catalog.pg_rewrite w ON w.ev_class = rel.oid");
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        String label = result.getString(1);
        if (label == null) {
          label = SignerKeyPartition.of(result.getString(2), result.getString(3)).label();
        }
        rules.add(label + " " + result.getString(4));
      }
    }
    return rules;
  }

  /**
   * Funções {@code SECURITY DEFINER} criadas depois do {@code initdb} que o {@code ks_maintainer}
   * executa (direto, por {@code PUBLIC} ou por papel herdado), como {@code esquema.nome(oids)}.
   */
  private static Set<String> maintainerFunctions(Connection connection) throws SQLException {
    Set<String> functions = new LinkedHashSet<>();
    try (PreparedStatement statement =
            connection.prepareStatement(
                "SELECT n.nspname::text || '.' || f.proname::text || '('"
                    + " || pg_catalog.array_to_string(f.proargtypes::pg_catalog.oid[], ',')"
                    + " || ')' AS maintainer_functions"
                    + " FROM pg_catalog.pg_proc f"
                    + " JOIN pg_catalog.pg_namespace n ON n.oid = f.pronamespace"
                    + " WHERE f.prosecdef AND f.oid >= "
                    + FIRST_NORMAL_OID
                    + " AND pg_catalog.has_function_privilege('ks_maintainer', f.oid, 'EXECUTE')");
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        functions.add(result.getString(1));
      }
    }
    return functions;
  }

  /** Momento, nível e eventos do {@code tgtype}, na ordem dos bits. */
  private static String firing(int type, boolean plain) {
    StringBuilder text = new StringBuilder();
    text.append((type & 2) != 0 ? "BEFORE" : (type & 64) != 0 ? "INSTEAD OF" : "AFTER");
    text.append((type & 1) != 0 ? " ROW" : " STATEMENT");
    if ((type & 4) != 0) {
      text.append(" INSERT");
    }
    if ((type & 8) != 0) {
      text.append(" DELETE");
    }
    if ((type & 16) != 0) {
      text.append(" UPDATE");
    }
    if ((type & 32) != 0) {
      text.append(" TRUNCATE");
    }
    if (!plain) {
      text.append(" CONDITIONAL");
    }
    return text.toString();
  }

  /**
   * A {@code destroy_signer_key(uuid, timestamptz, text)} de {@code public} existe com o corpo da
   * migração (pelo SHA-256 do texto), o {@code search_path} fixo, o dono {@value #OWNER} e {@code
   * SECURITY DEFINER}. O {@code EXECUTE} dela fica fora: só o CI o confere.
   */
  private static boolean destroyFunctionAsMigrated(Connection connection) throws SQLException {
    return functionAsMigrated(
        connection, "destroy_signer_key", "2950 1184 25", DESTROY_BODY_SHA256, true);
  }

  /**
   * A função do gatilho da {@code maintenance_run} existe com o corpo da migração, o {@code
   * search_path} fixo, o dono {@value #OWNER} e sem {@code SECURITY DEFINER}.
   */
  private static boolean databaseTimeFunctionAsMigrated(Connection connection) throws SQLException {
    return functionAsMigrated(
        connection, "maintenance_run_database_time", "", DATABASE_TIME_BODY_SHA256, false);
  }

  private static boolean functionAsMigrated(
      Connection connection, String name, String argumentTypes, String body, boolean definer)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT f.prosrc, f.prosecdef, f.proconfig,"
                + " pg_catalog.pg_get_userbyid(f.proowner)"
                + " FROM pg_catalog.pg_proc f"
                + " JOIN pg_catalog.pg_namespace n ON n.oid = f.pronamespace"
                + " WHERE n.nspname = 'public' AND f.proname = ?"
                + " AND f.proargtypes = ?::pg_catalog.oidvector")) {
      statement.setString(1, name);
      statement.setString(2, argumentTypes);
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next()) {
          return false;
        }
        String source = result.getString(1);
        return source != null
            && body.equals(sha256(source))
            && result.getBoolean(2) == definer
            && FUNCTION_CONFIG.equals(strings(result.getArray(3)))
            && OWNER.equals(result.getString(4));
      }
    }
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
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
   * has_any_column_privilege}. As funções {@code SECURITY DEFINER} são as de qualquer esquema
   * criadas depois do {@code initdb} ({@code oid} a partir de {@value #FIRST_NORMAL_OID}): o
   * administrador cria função também em {@code pg_catalog} e {@code information_schema}.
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
                + "   WHERE f.prosecdef AND f.oid >= "
                + FIRST_NORMAL_OID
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
