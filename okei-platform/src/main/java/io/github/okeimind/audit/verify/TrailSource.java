package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * O que o verificador lê, sempre por ambiente e em páginas. Toda leitura de lista tem chave de
 * paginação e limite: nenhuma devolve a cadeia inteira de uma vez. A implementação sobre o banco é
 * a {@link JdbcTrailSource}, com a conexão de quem chama.
 */
public interface TrailSource {

  /** Escopos com cabeça no ambiente, em ordem de escopo opaco, depois de {@code after}. */
  List<AuditScope> headScopes(String environment, @Nullable AuditScope after, int limit);

  /** Escopos com algum evento no ambiente, em ordem de escopo opaco, depois de {@code after}. */
  List<AuditScope> eventScopes(String environment, @Nullable AuditScope after, int limit);

  /** Escopos com alguma folha nos checkpoints do ambiente, em ordem, depois de {@code after}. */
  List<AuditScope> leafScopes(String environment, @Nullable AuditScope after, int limit);

  /** Cabeça do escopo no ambiente, se existe. */
  Optional<Head> head(String environment, AuditScope scope);

  /** Eventos do escopo com {@code seq > afterSeq}, em ordem de {@code seq}. */
  List<Event> events(String environment, AuditScope scope, long afterSeq, int limit);

  /** Hash gravado do evento do escopo no {@code seq}, ou nulo. */
  @Nullable String eventHash(String environment, AuditScope scope, long seq);

  /** Checkpoints do ambiente com {@code id > afterId}, em ordem de id. */
  List<Checkpoint> checkpoints(String environment, long afterId, int limit);

  /** Folhas do checkpoint depois de {@code after}, em ordem de índice e escopo. */
  List<Leaf> checkpointLeaves(
      String environment, long checkpointId, @Nullable Leaf after, int limit);

  /**
   * Folhas do escopo nos checkpoints do ambiente, depois de {@code after}, em ordem de seq e id.
   */
  List<Leaf> scopeLeaves(String environment, AuditScope scope, @Nullable Leaf after, int limit);

  /** Cabeça gravada da cadeia de um escopo. */
  record Head(long lastSeq, @Nullable String lastHash) {}

  /**
   * Evento como gravado. O {@code payload} é o texto do {@code jsonb}, que só o recálculo do hash
   * lê; nenhum relatório nem log o recebe.
   */
  record Event(
      long seq,
      UUID organizationId,
      @Nullable UUID accountId,
      @Nullable String prevHash,
      String hash,
      String type,
      Instant occurredAt,
      String actorType,
      String actorId,
      @Nullable UUID onBehalfOf,
      String payload) {

    @Override
    public String toString() {
      return "Event[seq=" + seq + "]";
    }
  }

  /** Checkpoint como gravado. */
  record Checkpoint(
      long id,
      Instant createdAt,
      int leafCount,
      String merkleRoot,
      @Nullable String prevCheckpointHash,
      String checkpointHash,
      byte[] tsaToken,
      Instant tsaGenTime) {

    @Override
    public String toString() {
      return "Checkpoint[id=" + id + "]";
    }
  }

  /**
   * Folha como gravada.
   *
   * @param proof hashes irmãos em hexadecimal, da folha para a raiz
   */
  record Leaf(
      long checkpointId,
      int index,
      AuditScope scope,
      long seq,
      String headHash,
      List<String> proof) {

    public Leaf {
      proof = List.copyOf(proof);
    }
  }
}
