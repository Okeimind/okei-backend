package io.github.okeimind.privacy;

import io.github.okeimind.db.KeystorePostgres;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Apoio dos testes da {@code signer_key} particionada, pelo administrador do keystore: os nomes
 * fixos das 16 partições (lista fixa, nunca lida da migração), a partição de uma chave, o arquivo
 * de uma partição lido no contêiner, a busca de bytes nele e a trava de teste.
 *
 * <p>A trava de teste para o {@code VACUUM FULL} de uma partição logo depois de ele pegar a trava
 * dela: um índice de expressão, só nessa partição, cuja função espera um advisory lock que o teste
 * segura. A reescrita copia a partição, trava os índices e, ao reconstruir o índice de expressão,
 * espera o teste soltar. A espera é um laço com {@code pg_try_advisory_lock_shared}, que não é
 * espera de trava e não cai no {@code lock_timeout} da reescrita.
 */
public final class KeystorePartitions {

  /** Nomes das partições, do resto 0 ao 15. Lista fixa. */
  public static final List<String> NAMES = names();

  private static final long GATE_KEY = 515_100_301L;

  /** Código de saída da leitura de um arquivo que não existe. */
  static final int ABSENT = 44;

  private final KeystorePostgres keystore;

  public KeystorePartitions(KeystorePostgres keystore) {
    this.keystore = keystore;
  }

  private static List<String> names() {
    List<String> names = new ArrayList<>();
    for (int remainder = 0; remainder < 16; remainder++) {
      names.add(String.format("signer_key_p%02d", remainder));
    }
    return List.copyOf(names);
  }

  public static String name(int remainder) {
    return NAMES.get(remainder);
  }

  /** Nome da partição em que a linha da chave está. */
  public String partitionOf(UUID keyRef) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT tableoid::regclass::text FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next()) {
          throw new IllegalStateException("key not found");
        }
        return result.getString(1);
      }
    }
  }

  /** Resto da partição de um {@code key_ref}, calculado pelo servidor sem gravar nada. */
  public int remainderOf(UUID keyRef) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT r FROM generate_series(0, 15) r"
                    + " WHERE satisfies_hash_partition('public.signer_key'::regclass, 16, r, ?)")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getInt(1);
      }
    }
  }

  /** Um {@code key_ref} aleatório que cai no resto pedido. */
  public UUID keyRefIn(int remainder) throws SQLException {
    while (true) {
      UUID candidate = UUID.randomUUID();
      if (remainderOf(candidate) == remainder) {
        return candidate;
      }
    }
  }

  public long relfilenode(String relation) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT pg_relation_filenode(?::regclass)")) {
      statement.setString(1, relation);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  /** {@code relfilenode} de cada partição, pelo nome. */
  public Map<String, Long> relfilenodes() throws SQLException {
    Map<String, Long> nodes = new LinkedHashMap<>();
    for (String name : NAMES) {
      nodes.put(name, relfilenode(name));
    }
    return nodes;
  }

  public byte[] wrappedKey(UUID keyRef) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT wrapped_key FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next()) {
          throw new IllegalStateException("key not found");
        }
        return result.getBytes(1);
      }
    }
  }

  /** A chave de maior posição no último bloco da partição: a última tupla da página. */
  public UUID lastTupleOfThePage(String partition) throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT key_ref FROM "
                    + partition
                    + " ORDER BY (ctid::text::point)[0] DESC, (ctid::text::point)[1] DESC"
                    + " LIMIT 1")) {
      result.next();
      return result.getObject(1, UUID.class);
    }
  }

  /** Conteúdo do arquivo atual de uma relação, com {@code CHECKPOINT} antes. */
  public byte[] currentFile(String relation) throws Exception {
    keystore.executeAsAdmin("CHECKPOINT");
    return file(query("SELECT pg_relation_filepath('" + relation + "'::regclass)"));
  }

  /** Diz se o arquivo de um {@code relfilenode} antigo da relação já saiu do disco. */
  public boolean oldFileIsGone(String relation, long relfilenode) throws Exception {
    String current = query("SELECT pg_relation_filepath('" + relation + "'::regclass)");
    return read(current.substring(0, current.lastIndexOf('/') + 1) + relfilenode).isEmpty();
  }

  /** Partições cujo arquivo atual traz os bytes. */
  public List<String> partitionsContaining(byte[] needle) throws Exception {
    keystore.executeAsAdmin("CHECKPOINT");
    List<String> found = new ArrayList<>();
    for (String name : NAMES) {
      if (contains(file(query("SELECT pg_relation_filepath('" + name + "'::regclass)")), needle)) {
        found.add(name);
      }
    }
    return found;
  }

  /** Linhas de {@code pg_stats} da {@code wrapped_key}, na pai e nas partições, pela conexão. */
  public static int wrappedKeyStatistics(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT count(*) FROM pg_stats WHERE schemaname = 'public'"
                    + " AND tablename LIKE 'signer\\_key%' AND attname = 'wrapped_key'")) {
      result.next();
      return result.getInt(1);
    }
  }

  // Trava de teste

  /** Cria o índice de expressão da trava na partição. */
  public void installGate(String partition) {
    keystore.executeAsAdmin(
        "CREATE OR REPLACE FUNCTION public.okei_test_rewrite_gate(uuid) RETURNS uuid"
            + " LANGUAGE plpgsql IMMUTABLE AS $$ BEGIN"
            + " WHILE NOT pg_try_advisory_lock_shared("
            + GATE_KEY
            + ") LOOP PERFORM pg_sleep(0.01); END LOOP;"
            + " PERFORM pg_advisory_unlock_shared("
            + GATE_KEY
            + "); RETURN $1; END $$");
    keystore.executeAsAdmin(
        "CREATE INDEX okei_test_gate_"
            + partition
            + " ON "
            + partition
            + " (public.okei_test_rewrite_gate(key_ref))");
  }

  public void removeGate(String partition) {
    keystore.executeAsAdmin("DROP INDEX IF EXISTS okei_test_gate_" + partition);
  }

  /** Sessão que fecha a trava; a reescrita da partição para até ela fechar. */
  public Connection closeGate() throws SQLException {
    Connection holder = keystore.admin();
    try (Statement statement = holder.createStatement()) {
      statement.execute("SELECT pg_advisory_lock(" + GATE_KEY + ")");
    }
    return holder;
  }

  /** Espera a reescrita da partição pegar a trava exclusiva dela, olhando {@code pg_locks}. */
  public void awaitExclusiveLock(String partition) throws Exception {
    awaitExclusiveLocks(List.of(partition));
  }

  /**
   * Como {@link #awaitExclusiveLock}, e também as dos índices e do TOAST, que o {@code VACUUM FULL}
   * pega logo depois da trava da tabela.
   */
  public void awaitExclusiveLockWithIndexesAndToast(String partition) throws Exception {
    List<String> relations = new ArrayList<>(indexesAndToastOf(partition));
    relations.add(partition);
    awaitExclusiveLocks(relations);
  }

  private void awaitExclusiveLocks(List<String> relations) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < deadline) {
      if (exclusiveLocksOfTheMaintainer().containsAll(relations)) {
        return;
      }
      Thread.sleep(10);
    }
    throw new IllegalStateException("the rewrite never took the partition lock");
  }

  /** Relações em que o {@code ks_maintainer} segura {@code AccessExclusiveLock}, pelo nome. */
  public List<String> exclusiveLocksOfTheMaintainer() throws SQLException {
    List<String> relations = new ArrayList<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT c.oid::regclass::text FROM pg_locks l"
                    + " JOIN pg_stat_activity a ON a.pid = l.pid"
                    + " JOIN pg_class c ON c.oid = l.relation"
                    + " WHERE a.usename = 'ks_maintainer' AND l.locktype = 'relation'"
                    + " AND l.mode = 'AccessExclusiveLock' AND l.granted")) {
      while (result.next()) {
        relations.add(result.getString(1));
      }
    }
    return relations;
  }

  /** Índices e TOAST de uma partição, pelo nome que o {@code regclass} dá. */
  public List<String> indexesAndToastOf(String partition) throws SQLException {
    List<String> relations = new ArrayList<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT indexrelid::regclass::text FROM pg_index WHERE indrelid = '"
                    + partition
                    + "'::regclass"
                    + " UNION ALL SELECT reltoastrelid::regclass::text FROM pg_class"
                    + " WHERE oid = '"
                    + partition
                    + "'::regclass AND reltoastrelid <> 0"
                    + " UNION ALL SELECT i.indexrelid::regclass::text FROM pg_class c"
                    + " JOIN pg_index i ON i.indrelid = c.reltoastrelid"
                    + " WHERE c.oid = '"
                    + partition
                    + "'::regclass")) {
      while (result.next()) {
        relations.add(result.getString(1));
      }
    }
    return relations;
  }

  // Arquivos

  private String query(String sql) throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getString(1);
    }
  }

  /**
   * Conteúdo de um arquivo do banco, relativo ao diretório de dados. O arquivo que não existe é uma
   * falha: devolvê-lo vazio faria a busca dizer que os bytes não estão lá.
   */
  public byte[] file(String relative) throws Exception {
    return read(relative)
        .orElseThrow(() -> new IllegalStateException("database file does not exist: " + relative));
  }

  private Optional<byte[]> read(String relative) throws Exception {
    String path = query("SHOW data_directory") + "/" + relative;
    var result =
        keystore
            .container()
            .execInContainer(
                "sh",
                "-c",
                "test -f '" + path + "' || exit " + ABSENT + "; base64 < '" + path + "'");
    return content(result.getExitCode(), result.getStdout());
  }

  /** Vazio só para o arquivo que não existe; qualquer outra falha da leitura é um erro. */
  static Optional<byte[]> content(int exitCode, String encoded) {
    if (exitCode == ABSENT) {
      return Optional.empty();
    }
    if (exitCode != 0) {
      throw new IllegalStateException("database file could not be read: exit " + exitCode);
    }
    return Optional.of(
        Base64.getDecoder()
            .decode(encoded.replaceAll("\\s", "").getBytes(StandardCharsets.US_ASCII)));
  }

  /** Conclusão da busca de um segredo nos arquivos de uma tabela. */
  public enum Search {
    FOUND,
    NOT_FOUND,
    /** Não achou, e a tabela pode guardar o dado comprimido: a busca não prova a ausência. */
    INCONCLUSIVE;

    static Search of(boolean found, boolean compressible) {
      if (found) {
        return FOUND;
      }
      return compressible ? INCONCLUSIVE : NOT_FOUND;
    }
  }

  /**
   * Procura o segredo no arquivo de uma tabela e no do TOAST dela, com {@code CHECKPOINT} antes. A
   * busca é por metades, porque o TOAST corta o valor em pedaços. A coluna com armazenamento {@code
   * EXTENDED} ou {@code MAIN} pode ser comprimida, na própria linha ou no TOAST.
   */
  public Search searchWithToast(String table, byte[] secret) throws Exception {
    boolean found = WalPages.contains(currentFile(table), secret);
    String toast =
        query(
            "SELECT pg_relation_filepath(nullif(reltoastrelid, 0)) FROM pg_class WHERE oid = '"
                + table
                + "'::regclass");
    if (toast != null) {
      found |= WalPages.contains(file(toast), secret);
    }
    String compressible =
        query(
            "SELECT (count(*) > 0)::text FROM pg_attribute WHERE attrelid = '"
                + table
                + "'::regclass AND attnum > 0 AND attstorage IN ('x', 'm')");
    return Search.of(found, Boolean.parseBoolean(compressible));
  }

  public static boolean contains(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }
}
