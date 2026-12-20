/**
 * Verificador da trilha, no modo só com o banco: recalcula a cadeia de cada escopo, confere a
 * cadeia de checkpoints de cada ambiente, a árvore de Merkle, as folhas contra as cabeças
 * recalculadas e o {@code genTime} de cada carimbo, e monta o relatório com ids opacos, {@code
 * seq}, motivos e contagens. Lê só pela conexão de quem chama, em páginas, sem rede.
 */
@NullMarked
package io.github.okeimind.audit.verify;

import org.jspecify.annotations.NullMarked;
