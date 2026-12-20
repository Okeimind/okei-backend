package io.github.okeimind.privacy.internal.keys;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Partição da {@code signer_key} como o catálogo a lista ({@code pg_inherits}), com o módulo e o
 * resto do hash. A lista nunca vem de constante: uma partição criada à mão também guarda chave e
 * também é reescrita.
 *
 * @param table nome da tabela da partição como o {@code regclass} o escreve: com aspas quando
 *     precisa e com o esquema quando ele não é o {@code public}
 * @param modulus módulo do hash, ou -1 se o limite não é de hash
 * @param remainder resto do hash, ou -1 se o limite não é de hash
 */
public record SignerKeyPartition(String table, int modulus, int remainder) {

  /** Número de partições da migração. Muda só por migração nova. */
  public static final int MODULUS = 16;

  /** Rótulo de partição fora do módulo e dos restos esperados. */
  public static final String OTHER = "other";

  /**
   * O limite como o catálogo o guarda ({@code relpartbound} em texto). Ler o texto não abre a
   * partição; o {@code pg_get_expr} abriria e esperaria a partição presa em {@code ACCESS
   * EXCLUSIVE} por outra sessão.
   */
  private static final Pattern HASH_BOUND =
      Pattern.compile(":strategy h .*:modulus (\\d+) :remainder (\\d+)");

  private static final Comparator<SignerKeyPartition> ORDER =
      Comparator.comparingInt(SignerKeyPartition::remainder)
          .thenComparingInt(SignerKeyPartition::modulus)
          .thenComparing(SignerKeyPartition::table);

  /** Partição da migração: módulo 16 e resto de 0 a 15. */
  public boolean expected() {
    return modulus == MODULUS && remainder >= 0 && remainder < MODULUS;
  }

  /** Rótulo {@code partition} das métricas: o resto (0 a 15), ou {@value #OTHER}. */
  public String label() {
    return expected() ? Integer.toString(remainder) : OTHER;
  }

  /**
   * Partições da {@code signer_key}, em ordem de resto, módulo e nome, só pelo catálogo: nenhuma
   * partição é aberta nem travada.
   */
  static List<SignerKeyPartition> list(Connection connection) throws SQLException {
    List<SignerKeyPartition> partitions = new ArrayList<>();
    try (PreparedStatement statement =
            connection.prepareStatement(
                "SELECT c.oid::pg_catalog.regclass::text, c.relpartbound::text"
                    + " FROM pg_catalog.pg_inherits i"
                    + " JOIN pg_catalog.pg_class c ON c.oid = i.inhrelid"
                    + " WHERE i.inhparent = 'public.signer_key'::regclass");
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        partitions.add(of(result.getString(1), result.getString(2)));
      }
    }
    partitions.sort(ORDER);
    return partitions;
  }

  static SignerKeyPartition of(String table, @Nullable String bound) {
    Matcher matcher = HASH_BOUND.matcher(bound == null ? "" : bound);
    if (!matcher.find()) {
      return new SignerKeyPartition(table, -1, -1);
    }
    return new SignerKeyPartition(
        table, Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)));
  }
}
