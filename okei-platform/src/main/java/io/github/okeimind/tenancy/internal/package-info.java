/**
 * Implementação interna do módulo {@code tenancy}: o escopo declarado da execução, a abertura do
 * contexto no banco, a marca da transação física e o interceptor dos repositórios de tenant. É o
 * único pacote que abre o contexto de tenant.
 */
@NullMarked
package io.github.okeimind.tenancy.internal;

import org.jspecify.annotations.NullMarked;
