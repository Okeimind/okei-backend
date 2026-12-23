/**
 * Módulo {@code webhooks}. A interface pública fica neste pacote; repositórios e entidades ficam em
 * {@code internal} e cada adaptador em {@code adapters.<nome>}. O escritor do outbox é o {@link
 * io.github.okeimind.webhooks.OutboxWriter}.
 */
@NullMarked
package io.github.okeimind.webhooks;

import org.jspecify.annotations.NullMarked;
