package io.github.okeimind.shared.outbound;

import java.time.Duration;

/**
 * Prazos e tamanho de resposta de um cliente.
 *
 * @param attempt prazo total da tentativa, da consulta de DNS ao fim da leitura
 * @param connect prazo de conexão com cada endereço
 * @param read prazo sem receber nenhum byte
 * @param maxBody quanto do corpo da resposta é lido, em bytes
 */
public record OutboundLimits(Duration attempt, Duration connect, Duration read, int maxBody) {}
