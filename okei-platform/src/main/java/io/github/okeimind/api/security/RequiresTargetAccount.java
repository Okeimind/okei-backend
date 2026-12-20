package io.github.okeimind.api.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Operação de negócio, que roda sempre no escopo de uma conta: a credencial de organização precisa
 * indicar a conta-alvo no parâmetro {@code account_id}, e sem ele recebe 422 {@code
 * validation_failed} nomeando {@code account_id}, antes de qualquer acesso a dado. Corresponde ao
 * {@code x-target-account: required} da operação no contrato. Vale no método ou na classe do
 * controller.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface RequiresTargetAccount {}
