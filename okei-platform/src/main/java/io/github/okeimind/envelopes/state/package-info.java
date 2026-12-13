/**
 * Máquinas de estado do envelope, do documento, do signatário e do link de assinatura. Tipos puros:
 * só descrevem as transições, sem Spring, banco nem contexto de tenant. Quem grava o novo estado
 * consulta a máquina antes do {@code UPDATE}, e o banco repete a conferência por gatilho.
 */
@NullMarked
package io.github.okeimind.envelopes.state;

import org.jspecify.annotations.NullMarked;
