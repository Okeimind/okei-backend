package io.github.okeimind.tenancy;

import io.github.okeimind.shared.DisplayNames;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Escrita e leitura do estado da organização, sob a política de {@code organization}: só o escopo
 * {@code org} da própria organização vê e grava a linha. Usada pela ferramenta de operação; existe
 * só no perfil {@code ops}.
 *
 * <p>Todo método roda dentro de um {@code TenantContext.call} com o escopo {@code org} da
 * organização; sem ele, falha antes de qualquer SQL.
 */
public interface Organizations {

  /** Maior nome aceito, o mesmo limite da tabela. */
  int MAX_NAME_LENGTH = 200;

  /** Estado da organização: {@code active} ou {@code deactivated}. */
  enum Status {
    ACTIVE("active"),
    DEACTIVATED("deactivated");

    private final String value;

    Status(String value) {
      this.value = value;
    }

    /** Valor gravado no banco. */
    public String value() {
      return value;
    }

    static Optional<Status> of(String value) {
      for (Status status : values()) {
        if (status.value.equals(value)) {
          return Optional.of(status);
        }
      }
      return Optional.empty();
    }
  }

  /**
   * Grava a organização nova, ativa. A política aceita a linha só com {@code id} igual à
   * organização do escopo aberto.
   */
  void create(UUID id, String name, Instant createdAt);

  /**
   * Estado da organização, se o escopo aberto a enxerga, com a linha travada até o fim da
   * transação.
   */
  Optional<Status> status(UUID id);

  /** Muda o estado; devolve quantas linhas mudaram (zero fora do escopo da organização). */
  int changeStatus(UUID id, Status status);

  /** Se o nome é aceito: a regra de {@link DisplayNames}. */
  static boolean validName(@Nullable String name) {
    return DisplayNames.isValid(name);
  }

  /** Estado a partir do valor gravado, para a implementação. */
  static Optional<Status> statusOf(String value) {
    return Status.of(value);
  }
}
