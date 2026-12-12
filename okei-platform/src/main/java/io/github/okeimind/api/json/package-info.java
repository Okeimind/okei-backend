/**
 * Leitura estrita do corpo JSON das requisições HTTP: campo desconhecido, nome repetido no mesmo
 * objeto, caixa diferente e tipo errado são recusados. Vale só para o conversor de mensagens das
 * requisições; os outros {@code JsonMapper} da aplicação não mudam.
 */
@NullMarked
package io.github.okeimind.api.json;

import org.jspecify.annotations.NullMarked;
