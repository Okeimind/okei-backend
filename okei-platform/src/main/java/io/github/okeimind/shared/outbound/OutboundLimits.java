package io.github.okeimind.shared.outbound;

import java.time.Duration;

/**
 * Prazos, tamanho de resposta e recursos de um cliente.
 *
 * @param attempt prazo total da tentativa, da consulta de DNS ao fim da leitura
 * @param connect prazo de conexão com cada endereço
 * @param read prazo sem receber nenhum byte
 * @param maxBody quanto do corpo da resposta é lido, em bytes
 * @param maxLookups consultas de DNS simultâneas; as que excedem esperam no próprio prazo
 * @param maxConnections conexões abertas; cada destino usa no máximo a metade
 */
public record OutboundLimits(
    Duration attempt,
    Duration connect,
    Duration read,
    int maxBody,
    int maxLookups,
    int maxConnections) {}
