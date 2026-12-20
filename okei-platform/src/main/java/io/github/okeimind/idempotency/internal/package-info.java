/**
 * Implementação do módulo {@code idempotency}: o interceptor dos métodos {@code Idempotent}, a
 * captura do corpo, o hash do pedido, a trava consultiva, o repositório do registro e a execução na
 * transação do negócio.
 */
@NullMarked
package io.github.okeimind.idempotency.internal;

import org.jspecify.annotations.NullMarked;
