/**
 * Âncora da trilha: o job de checkpoint por ambiente. Encadeia os checkpoints, pede o carimbo do
 * tempo sobre o cabeçalho, grava o objeto na WORM antes do banco, lê o anterior da WORM e para de
 * forma persistente diante de qualquer divergência, até a operação reconhecer a parada.
 *
 * <p>Usa a {@link io.github.okeimind.shared.TimestampPort} e a {@link
 * io.github.okeimind.shared.WormPort} só pelas interfaces da raiz de {@code shared}, monta só as
 * chaves de {@code checkpoints/{ambiente}/} e existe só no perfil {@code worker}.
 */
@NullMarked
package io.github.okeimind.audit.anchor;

import org.jspecify.annotations.NullMarked;
