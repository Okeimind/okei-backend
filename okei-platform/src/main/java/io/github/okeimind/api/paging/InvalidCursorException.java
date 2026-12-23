package io.github.okeimind.api.paging;

import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;

/**
 * Cursor recusado: adulterado, truncado, de formato ou versão desconhecida, longo demais, repetido
 * na consulta, de outro dono, de outra listagem, de outro filtro ou de outra direção. Todos saem
 * com o mesmo 400 {@code invalid_cursor}, o mesmo texto e nenhum campo, e nada diz qual foi o caso.
 * A exceção não guarda o cursor recebido.
 */
public final class InvalidCursorException extends DomainException {

  private static final long serialVersionUID = 1L;

  public static final String CODE = "invalid_cursor";

  static final String MESSAGE = "Cursor de paginação inválido.";

  InvalidCursorException() {
    super(ErrorStatus.BAD_REQUEST, CODE, MESSAGE);
  }

  /** Sem pilha: a recusa é do cliente e não vai ao log. */
  @Override
  public synchronized Throwable fillInStackTrace() {
    return this;
  }
}
