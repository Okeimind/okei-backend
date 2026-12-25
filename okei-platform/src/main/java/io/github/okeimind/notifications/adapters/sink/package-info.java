/**
 * Sinks de e-mail e SMS: entregam a mensagem numa caixa de teste por SMTP e nunca chamam um
 * provedor real. O do ambiente local só existe no modo local; o do ambiente de integração, só com a
 * propriedade ligada e {@code okei.environment} igual a {@code integration}.
 */
@NullMarked
package io.github.okeimind.notifications.adapters.sink;

import org.jspecify.annotations.NullMarked;
