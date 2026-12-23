/**
 * Paginação por cursor e parâmetros de consulta estritos das listagens da {@code /v1}.
 *
 * <p>A interface pública é este pacote: a declaração da listagem ({@link
 * io.github.okeimind.api.paging.Listing}), o pedido já validado ({@link
 * io.github.okeimind.api.paging.PageRequest}), o SQL da página ({@link
 * io.github.okeimind.api.paging.PageSql}) e a resposta ({@link
 * io.github.okeimind.api.paging.Page}). A leitura da query string e o cursor autenticado ficam em
 * classes do pacote, sem acesso de fora. O guia está em {@code docs/dev/paginacao.md}.
 */
@NullMarked
package io.github.okeimind.api.paging;

import org.jspecify.annotations.NullMarked;
