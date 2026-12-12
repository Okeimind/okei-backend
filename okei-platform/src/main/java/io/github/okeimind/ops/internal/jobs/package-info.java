/**
 * Implementação da fila de jobs do módulo {@code ops}: tabela {@code job}, reivindicação pela
 * função de bootstrap {@code claim_jobs}, laço de execução com lease e backoff, e trava das tarefas
 * recorrentes pelo ShedLock na tabela {@code shedlock}.
 */
@NullMarked
package io.github.okeimind.ops.internal.jobs;

import org.jspecify.annotations.NullMarked;
