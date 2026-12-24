package io.github.okeimind.api;

/**
 * Corpo binário de uma operação da {@code /v1}, a única forma de um método de controller receber um
 * corpo que não é um DTO em JSON. Só vale em rota da lista de operações binárias ({@code
 * api.limits}); fora dela, a regra de build reprova o parâmetro e o papel {@code api} não sobe.
 *
 * <p>O tipo ainda não tem comportamento nem quem o resolva: nenhuma operação do contrato recebe
 * corpo binário. É uma interface para que o Spring MVC não consiga montar um vazio a partir dos
 * parâmetros da requisição, como faria com uma classe.
 */
public interface BinaryBody {}
