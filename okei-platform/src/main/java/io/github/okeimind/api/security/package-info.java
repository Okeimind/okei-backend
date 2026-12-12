/**
 * Cadeias do Spring Security do módulo {@code api}: a da API em {@code /v1/**}, com o filtro de
 * chave de API, e a cadeia padrão, que libera só a saúde do actuator e o despacho de erro do
 * contêiner e responde 404 ao resto. O formato, o comparador e o cache da chave ficam no {@code
 * iam}.
 */
@NullMarked
package io.github.okeimind.api.security;

import org.jspecify.annotations.NullMarked;
