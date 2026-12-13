package io.github.okeimind.idempotency;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Método de controller cujo {@code POST} aceita o cabeçalho {@code Idempotency-Key}.
 *
 * <p>Com a chave, o registro de idempotência e o efeito do método entram na mesma transação, com o
 * escopo de tenant do ator da requisição, e a repetição do mesmo pedido devolve o recurso lido de
 * novo pelo {@link ReplayReader} do {@link #resource()}. Sem a chave, o método roda como qualquer
 * outro. {@code GET}, {@code PUT} e {@code DELETE} ignoram o cabeçalho.
 *
 * <p>O método devolve {@code ResponseEntity<?>} com status 2xx e corpo {@link IdempotentResource}.
 * O trabalho de banco dele usa o {@code TenantContext} com o escopo do ator, que entra na transação
 * aberta aqui.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Idempotent {

  /** Tipo do recurso criado, em snake_case, gravado no registro e usado na repetição. */
  String resource();
}
