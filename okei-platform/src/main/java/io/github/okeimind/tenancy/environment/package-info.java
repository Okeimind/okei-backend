/**
 * Acesso ao storage de objetos pelo ambiente do escopo de tenant. É o único caminho da aplicação
 * até a porta de storage: o ambiente vem sempre do {@code TenantScope} da execução, e a chave do
 * objeto precisa começar pelo mesmo ambiente.
 */
@NullMarked
package io.github.okeimind.tenancy.environment;

import org.jspecify.annotations.NullMarked;
