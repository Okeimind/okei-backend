# Saída HTTP

A plataforma abre conexão para endereços que ela não escolhe: a URL de webhook vem do integrador, e a da TSA, da configuração. Toda essa saída passa pelo pacote `shared.outbound`, com uma política de endereços, um leitor de URL e um cliente HTTP. O pacote evita que uma URL leve a aplicação à rede interna, ao serviço de metadados da nuvem ou ao próprio host (SSRF).

| Classe | Papel |
|---|---|
| `AddressPolicy` | Decide se um endereço IP pode receber conexão |
| `OutboundUrl` | Lê a URL sem rede e recusa as formas não aceitas |
| `HostRule` | Ponto de extensão para uma lista de nomes permitidos; o padrão permite todos |
| `OutboundClients` | Cria os clientes e confere um destino na subida (`check`) |
| `OutboundHttp` | O cliente: um `POST` por tentativa, com prazo total e tetos |

Uso:

```java
OutboundUrl url = clients.read(text);        // RefusedUrlException, com o motivo
int status = http.send(new OutboundPost(url, "application/json", headers, body));
```

`send` devolve só o código de status e descarta o corpo. `exchange` devolve o corpo da resposta 2xx, e é o que a TSA usa. As duas lançam `OutboundException`, com o motivo, sem causa e sem dado do destino; com o cliente já fechado, o motivo é `connect`. Quem recebe a exceção decide se tenta de novo.

## Política de endereços

A política é fixa no código, igual para webhooks e TSA.

Em IPv4 há uma lista de recusa: `0.0.0.0/8`, `10.0.0.0/8`, `100.64.0.0/10`, `127.0.0.0/8`, `169.254.0.0/16`, `172.16.0.0/12`, `192.0.0.0/24`, `192.0.2.0/24`, `192.88.99.0/24`, `192.168.0.0/16`, `198.18.0.0/15`, `198.51.100.0/24`, `203.0.113.0/24`, `224.0.0.0/4`, `240.0.0.0/4` e `168.63.129.16`, que é um serviço de plataforma de nuvem numa faixa pública. O resto é aceito.

Em IPv6 é aceito só o unicast global, `2000::/3`, menos estas faixas de dentro dele:

- `2001::/23`, atribuições de protocolo, com o Teredo (`2001::/32`);
- `2001:db8::/32` e `3fff::/20`, documentação;
- `2002::/16`, 6to4, com qualquer IPv4 embutido.

Tudo fora de `2000::/3` é recusado, sem precisar de lista. Ficam de fora:

- `::`, `::1`, `fc00::/7`, `fe80::/10`, `fec0::/10`, `ff00::/8`, `100::/64` e `5f00::/16`;
- as formas que embutem um IPv4, também quando ele é público: `::/96` (compatível), `::ffff:0:0/96` (mapeado), `::ffff:0:0:0/96` (SIIT), `64:ff9b::/96` (NAT64) e `64:ff9b:1::/48` (NAT64 de uso local);
- as faixas que ainda vierem a ser reservadas.

O Java converte o literal mapeado em IPv4, e nesse caso vale a lista de IPv4. Se um bloco global for alocado fora de `2000::/3`, é preciso mudar a lista no código. Numa rede só com IPv6 que dependa de NAT64, o destino que só tem IPv4 é recusado.

Os endereços de metadados `169.254.169.254`, `100.100.100.200`, `192.0.0.192` e `fd00:ec2::254` são recusados por essas regras, e o `AddressPolicyTest` confere cada um pelo valor.

Um NAT64 com prefixo próprio da rede não se reconhece pelo endereço. A barreira para ele é a política de egress da rede.

## Leitura da URL

O `OutboundUrl` não consulta DNS, e por isso serve também a quem não tem egress. Aceita `https://` com nome de domínio, na porta da lista, até `okei.outbound.max-url-length` caracteres. O nome é convertido para ASCII e para minúsculas, sem o ponto final. A recusa sai como `RefusedUrlException`, com um destes motivos e sem a URL:

| Motivo | Quando |
|---|---|
| `too_long` | Acima do comprimento máximo |
| `illegal_character` | Controle, espaço, caractere invisível, barra invertida ou caractere fora do ASCII depois do host |
| `malformed` | Sem `://`, ou com caminho que não é uma URI |
| `user_info` | Usuário ou senha na URL |
| `fragment` | `#` em qualquer posição |
| `scheme` | Outro esquema que não `https` |
| `ip_literal` | O host é um IP, em qualquer forma: decimal, hexadecimal, octal, abreviada ou IPv6; também quando seria público |
| `reserved_name` | `localhost` e os nomes terminados em `.localhost`, `.internal`, `.local`, `.test` e `.invalid` |
| `host` | Host vazio, de um rótulo só, acima de 253 caracteres, com caractere não aceito num nome ou com o último rótulo começado por dígito (`1.2.3.4a`), que o `URI` do Java não reconhece como host |
| `port` | Porta fora de `okei.outbound.ports`; na URL configurada da TSA, só porta inválida |

A URL aceita na leitura ainda passa pela política de endereços a cada conexão.

## Resolução e conexão

O cliente é o Apache HttpClient 5 clássico, em HTTP/1.1, com um `DnsResolver` próprio. A cada conexão nova:

1. a porta é conferida de novo contra a lista do cliente;
2. o nome passa pela `HostRule` e é resolvido uma vez;
3. se qualquer endereço da resposta é recusado, a tentativa inteira falha com `blocked_address`, mesmo que os outros sejam públicos;
4. a resposta com mais de 16 endereços também falha com `blocked_address`, sem conexão: o cliente tenta um endereço depois do outro, e uma lista longa faria a plataforma abrir centenas de conexões contra terceiros;
5. a conexão usa os endereços conferidos, sem outra consulta.

Um DNS que alterna entre um endereço público e um interno não leva a conexão ao interno. A conexão que volta ao pool continua no endereço em que abriu. O TLS, 1.2 ou 1.3, confere o certificado contra o nome da URL e a cadeia do sistema.

Redirecionamento nunca é seguido. A resposta 3xx é a falha `redirect`, com o código de status, e o `Location` não é lido.

O cliente ignora os proxies das propriedades da JVM, não guarda cookie, não repete pedido e não envia `Accept-Encoding`. O agente de usuário é `Okeimind/1.0`. O chamador não troca os cabeçalhos do transporte (`Host`, `Content-Length`, `User-Agent` e semelhantes).

## Prazo e tetos

| Propriedade | Padrão | Uso |
|---|---|---|
| `okei.outbound.attempt-timeout` | `10s` | Prazo total da tentativa: DNS, conexão, TLS, envio e leitura |
| `okei.outbound.connect-timeout` | `3s` | Prazo de conexão com cada endereço, dentro do total |
| `okei.outbound.max-lookups` | `32` | Consultas de DNS simultâneas dos webhooks |
| `okei.outbound.max-connections` | `128` | Conexões abertas dos webhooks; cada nome usa no máximo a metade |
| `okei.outbound.max-response-size` | `64KB` | Quanto do corpo é lido |
| `okei.outbound.max-header-size` | `16KB` | Soma dos nomes e valores dos cabeçalhos da resposta |
| `okei.outbound.max-headers` | `100` | Quantidade de cabeçalhos da resposta |
| `okei.outbound.max-url-length` | `2048` | Comprimento da URL |
| `okei.outbound.ports` | `443` | Portas aceitas nos webhooks, separadas por vírgula; não valem para a TSA |
| `okei.outbound.allow-loopback` | `false` | Só no modo local (abaixo) |

O prazo total é contado desde o começo da tentativa e não se renova a cada byte: um destino que manda um byte por vez é cortado. A consulta de DNS roda em outra thread, e a tentativa volta no prazo mesmo com a consulta travada. Vencido o prazo, nenhum outro endereço do nome é tentado.

No `send`, o corpo é lido até o teto e descartado; com o teto atingido, a conexão é fechada sem ler o resto. No `exchange`, o corpo acima do teto é a falha `response_too_large`, como o cabeçalho acima dos tetos nas duas formas. O corpo comprimido é lido como veio, sem descompressão.

## Uma instância por uso

A política de endereços, a leitura da URL e os tetos de cabeçalho são os mesmos para todos. Cada uso tem o próprio `OutboundHttp`, e nada do que se esgota é dividido:

| Recurso, por instância | Webhooks | TSA |
|---|---|---|
| Consultas de DNS simultâneas | `okei.outbound.max-lookups` | `okei.tsa.max-lookups` |
| Conexões abertas | `okei.outbound.max-connections` | `okei.tsa.max-connections` |
| Prazos e teto do corpo | `okei.outbound.*` | `okei.tsa.*`, em `docs/dev/tsa.md` |
| Portas | `okei.outbound.ports` | As das URLs configuradas da TSA |

Um integrador que prende as consultas de DNS ou responde em gotas esgota só a instância dos webhooks. Dentro dela, a entrega que não consegue vaga falha: com `timeout`, se faltou consulta de DNS, ou com `connect`, se faltou conexão. A consulta presa continua ocupando a vaga depois do fim da tentativa, porque a consulta do sistema não se interrompe.

Fora do modo local, a aplicação não sobe com um valor acima do teto, e a mensagem traz a propriedade e o teto:

| Propriedade | Padrão | Teto |
|---|---|---|
| `okei.outbound.attempt-timeout` | `10s` | `10s` |
| `okei.outbound.connect-timeout` | `3s` | `10s` |
| `okei.tsa.connect-timeout` | `5s` | `10s` |
| `okei.tsa.read-timeout` | `10s` | `30s` |
| `okei.outbound.max-lookups` e `okei.tsa.max-lookups` | `32` | `64` |
| `okei.outbound.max-connections` e `okei.tsa.max-connections` | `128` | `256` |

No modo local esses tetos não valem, mas nenhum dos quatro prazos passa de 1 dia: acima disso, a aplicação também não sobe.

A URL da TSA é lida com `readConfigured`, em qualquer porta válida, e o cliente dela sai de `onPortsOf`. Abrir a porta de uma TSA não abre a mesma porta para integrador. Um uso novo cria a própria instância com `OutboundClients.open`.

## Papéis

O cliente existe só nos perfis com egress: `worker`, para os webhooks e a TSA, e `seal`, para a TSA. Nos perfis `api` e `validator` não há bean de cliente nem de consulta de nomes, e o leitor de URL continua disponível como classe.

## Loopback no modo local

Com `okei.outbound.allow-loopback=true`, o cliente aceita `127.0.0.0/8` e `::1`, em qualquer porta, também por `http`. O host pode ser `localhost`, um `127.x.y.z` na forma comum ou `[::1]`. As outras faixas internas continuam recusadas.

A liberação só vale no modo local: perfil `local` ou `test` e `okei.environment` igual a `local` ou `test`, juntos. Fora dele, qualquer valor diferente de `false` impede a subida em todos os papéis, com uma mensagem que nomeia a propriedade e não traz o valor. Nenhum `application*.yml` do artefato define a propriedade; ela vai no comando de execução:

```sh
OKEI_ENVIRONMENT=local java -jar okei-platform/target/okei-platform-0.1.0-SNAPSHOT.jar \
  --spring.profiles.active=local,worker --okei.outbound.allow-loopback=true
```

Sem ela, os perfis `worker` e `seal` no modo local não sobem com a TSA do Compose, que fica no loopback.

## Regra de build

O `OutboundClientRuleTest` recusa a classe de produção que, fora do `shared.outbound`, usa um dos itens desta lista, e também a que chega a uma dessas por outras classes do projeto:

- **HttpClient 4 e 5**: os pacotes `org.apache.http`, `org.apache.hc.client5.http.impl`, `org.apache.hc.client5.http.fluent` e `org.apache.hc.core5.http.impl`;
- **JDK**: `java.net.http`, `URLConnection`, `Socket`, `SocketChannel`, `AsynchronousSocketChannel` e `SocketFactory`, com as subclasses, e os métodos `openConnection`, `openStream` e `getContent` de `URL`;
- **Spring**: `RestClient`, `RestTemplate`, `WebClient`, as interfaces de serviço HTTP, as fábricas de `org.springframework.http.client` e o `UrlResource`;
- **OkHttp**: o pacote `okhttp3`;
- **DSS**: os carregadores de `eu.europa.esig.dss.service.http`, o `NativeHTTPDataLoader` e os construtores que criam um carregador sozinhos: `CommonCertificateVerifier()`, `DefaultAIASource()`, `OnlineOCSPSource()`, `OnlineCRLSource()`, `OnlineTSPSource()` e `OnlineTSPSource(url)`;
- **SDK do storage**: `builder`, `crtBuilder`, `crtCreate` e os métodos `create...` dos clientes.

O DSS sem rede própria passa: as mesmas fontes com o `DataLoader` recebido no construtor, e o verificador com o literal `true`, `new CommonCertificateVerifier(true)`, que não cria a fonte de AIA. Com `false`, com uma variável ou por referência de construtor, o verificador é recusado.

Duas classes ficam na lista de exceções do teste, porque falam com um endpoint fixo de configuração, nunca com uma URL de integrador:

- `files.adapters.s3.S3StorageAdapter`, o adaptador S3 do storage;
- `shared.adapters.worm.S3WormClients`, os clientes da WORM.

Código novo que precise de HTTP usa o `OutboundHttp`. A regra só vê o que está na lista acima. Ficam com a revisão de código:

- reflexão, e o bean ou o construtor de cliente recebido por uma interface de biblioteca;
- o que uma biblioteca abre por dentro, como o `DefaultDocumentAnalyzer` do DSS, que cria um `NativeHTTPDataLoader` quando não recebe um `SignaturePolicyProvider`;
- as classes de conexão do HttpClient fora dos pacotes citados, como `DefaultClientTlsStrategy` e `PlainConnectionSocketFactory`, e o `SelectorProvider`;
- a leitura de um endereço por outra API: `DefaultResourceLoader`, `URLClassLoader`, `ImageIO.read(URL)`, XML, XSLT e JNDI;
- UDP, `ServerSocket` e processo externo, que não são cliente HTTP.

## Log e métrica

Nenhum log, métrica ou exceção traz a URL, o host, o endereço, o `Location`, cabeçalho ou corpo da resposta. A falha grava uma linha `WARN` com o cliente e o motivo. O `application.yml` mantém o log do HttpClient em `WARN`, porque em `DEBUG` ele registra o host, a URL e o conteúdo.

O contador `okei.outbound.failures` tem dois rótulos de lista fechada:

- `client`: `webhook` ou `tsa`;
- `reason`: `blocked_address`, `redirect`, `timeout`, `response_too_large`, `tls`, `connect` ou `port`.

Resposta 4xx e 5xx não conta como falha aqui: o cliente entrega o código a quem chamou.

## Testes

| Teste | O que confere |
|---|---|
| `AddressPolicyTest` | Cada faixa pelo primeiro e pelo último endereço, os vizinhos públicos, os endereços de metadados e o IPv4 embutido |
| `OutboundUrlTest` | Cada forma recusada, com o motivo, e as aceitas |
| `OutboundResolverTest` | Resposta mista, consulta única, pool, SNI e `Host`, redirecionamento |
| `OutboundLimitsTest` | Porta conferida na leitura e na conexão; cabeçalhos do chamador |
| `OutboundConfigTest` | Padrões, papéis e a liberação do loopback |
| `OutboundClientRuleTest` | Regra de build, com iscas em `archfixtures.outbound` |
| `SsrfGuardIT` | 1.000 tentativas com DNS alternado e redirecionamento para cinco destinos, pelo contador de conexões do receptor |
| `OutboundHttpIT` | Prazo total, DNS travado, resposta de 1 GiB, tetos de cabeçalho, bomba de descompressão com memória limitada, proxies da JVM e TLS antigo |
| `TsaEndpointTest`, `TsaOutboundIT` | A TSA pela mesma guarda, com as portas da URL dela |
| `TsaIsolationIT` | Com a instância dos webhooks esgotada, no DNS e nas conexões, a TSA carimba |

Os receptores rodam no loopback, com certificado gerado em memória. Nos testes, `127.0.0.1` faz o papel do endereço público e `::1` o do interno; nenhum teste sai para a internet.
