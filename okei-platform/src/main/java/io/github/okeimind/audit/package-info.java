/**
 * Módulo {@code audit}: a trilha encadeada. A interface pública fica neste pacote ({@link
 * io.github.okeimind.audit.AuditTrail}, o escopo, o ator e o contexto de ator); repositórios e o
 * cálculo do hash ficam em {@code internal} e cada adaptador em {@code adapters.<nome>}.
 */
@NullMarked
package io.github.okeimind.audit;

import org.jspecify.annotations.NullMarked;
