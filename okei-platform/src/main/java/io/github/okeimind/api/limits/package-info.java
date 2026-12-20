/**
 * Teto de corpo da {@code /v1}: o filtro que recusa com 413 o corpo acima do teto antes da
 * autenticação, pelo {@code Content-Length} ou contando o corpo sem ele.
 */
@NullMarked
package io.github.okeimind.api.limits;

import org.jspecify.annotations.NullMarked;
