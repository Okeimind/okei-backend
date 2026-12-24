/**
 * Ferramenta de operação em linha de comando, o perfil {@code ops}: cadastro de operadores,
 * provisionamento da organização e da credencial de organização e mudança do estado da organização.
 * Fala com {@code tenancy}, {@code iam} e {@code audit} só pelas interfaces públicas, e nenhum
 * módulo depende deste pacote. Guia em {@code docs/dev/operador.md}.
 */
@NullMarked
package io.github.okeimind.ops.cli;

import org.jspecify.annotations.NullMarked;
