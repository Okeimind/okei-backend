package io.github.okeimind.idempotency;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Método de controller com {@code POST} sob {@code /v1/**} que não cria recurso nem tem efeito
 * colateral e por isso não declara {@link Idempotent}.
 *
 * <p>Todo {@code POST} sob {@code /v1/**} leva {@link Idempotent} ou esta anotação, e a regra de
 * build recusa o que não leva nenhuma das duas. O motivo é obrigatório e não pode ficar em branco;
 * cada método isento também entra na lista fixa do teste da regra, com o mesmo motivo. A anotação
 * não muda o comportamento da rota: o cabeçalho {@code Idempotency-Key} é ignorado nela.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface IdempotencyExempt {

  /** Por que o {@code POST} não tem efeito que a repetição possa duplicar. */
  String reason();
}
