# Carimbo do tempo (TSA)

A `TimestampPort` do módulo `shared` pede carimbos do tempo RFC 3161 e confere tudo o que a TSA devolve antes de entregar o carimbo. O selo PAdES e a âncora da trilha usam a porta; nenhum outro código fala com a TSA.

## A porta

```java
TimestampResult timestamp(TimestampEnvironment environment, String digestAlgorithm, byte[] digest);
TSPSource tspSource(TimestampEnvironment environment);
```

- `environment` é `PRODUCTION` ou `SANDBOX`. Cada ambiente tem a própria TSA, as próprias âncoras de confiança e as próprias credenciais.
- `digestAlgorithm` é `SHA-256`, `SHA-384` ou `SHA-512`. Outro valor (SHA-1, MD5, vazio, nulo) e resumo de tamanho errado são recusados com `TimestampRejectedException` antes de abrir conexão.
- A porta recebe só o resumo, nunca o documento.
- O resultado traz o token DER, o `genTime`, o OID da política, o algoritmo, o resumo e o ambiente. O `toString` do resultado não mostra o token nem o resumo.
- `tspSource` devolve um `TSPSource` do DSS para o selo. Ele chama `timestamp`: o mesmo pedido, as mesmas conferências, as mesmas exceções e a mesma métrica.

O adaptador fica em `shared.adapters.tsa`. O pedido sai pelo `OnlineTSPSource` do DSS 6.5.1, com `certReq` ligado e um nonce de 128 bits do `SecureRandom` (o bit mais alto ligado), novo a cada chamada. Cada chamada cria o próprio `OnlineTSPSource`, e a porta é segura para uso concorrente. O `TimestampSourceRuleTest` recusa `new OnlineTSPSource` e classe que implemente `TSPSource` fora desse pacote; uma expressão lambda que implemente `TSPSource` não aparece como classe para o ArchUnit e fica com a revisão de código.

A porta só existe nos perfis `worker` e `seal`. Nos perfis `api` e `validator` não há bean da porta e as propriedades `okei.tsa.*` não são lidas. O `ArchitectureTest` recusa a `TimestampPort` e o pacote `shared.adapters.tsa` no alcance do `validator`.

## Conferências

Antes de devolver o carimbo, a porta confere, nesta ordem:

| Conferência | Motivo da recusa |
|---|---|
| Estado `granted` ou `grantedWithMods`, com exatamente um token legível | `no_token` (os outros estados estão em "Falhas") |
| Assinatura do token com a chave do certificado do signatário | `invalid_signature` |
| O certificado do signatário é o do atributo assinado `SigningCertificate` (v1 ou v2), tem só o uso estendido `timeStamping`, marcado crítico, e está dentro da validade no `genTime` | `invalid_tsa_certificate` |
| Cadeia do certificado da TSA até uma âncora do ambiente pedido, no `genTime`, com os certificados embutidos no token como intermediários | `untrusted_tsa` |
| Algoritmo e resumo do carimbo iguais aos pedidos | `message_imprint_mismatch` |
| Nonce do carimbo igual ao do pedido | `nonce_mismatch` |
| Política do carimbo igual à aceita, quando `accepted-policy` está configurada | `policy_mismatch` |
| `genTime` a até `okei.tsa.max-skew` do `Clock` da aplicação, nos dois sentidos | `skew_exceeded` |

A conferência usa o Bouncy Castle e o validador PKIX do JDK, com o instante de validação fixado no `genTime`; o desvio usa o `Clock` injetado. O `OnlineTSPSource` também confere nonce e resumo pelo Bouncy Castle, mas a porta não depende disso: ela guarda a resposta crua e a confere por conta própria. Se o DSS recusar uma resposta que passou na conferência da porta, o carimbo é recusado com `invalid_signature`.

A revogação do certificado da TSA não é conferida nesta versão. O risco de aceitar um certificado de TSA revogado e ainda vigente fica aceito até a conferência de revogação e o TrustStore de produção entrarem, o que acontece antes de qualquer chamada a uma TSA de produção.

## Falhas

Toda falha é uma subclasse de `TimestampException`, com `environment()`, `reason()` e `retryable()`. Nenhuma outra exceção sai da porta. A mensagem é fixa e nunca traz o resumo, o token, a URL, as credenciais nem o texto que a TSA devolveu; a exceção não carrega causa.

| Classe | Retry | Quando |
|---|---|---|
| `TimestampUnavailableException` | sim | Conexão recusada ou cortada, ou TLS que não confere com o nome (`connection_failed`), nome com algum endereço recusado pela guarda (`blocked_address`), prazo de conexão (`connect_timeout`), prazo de resposta (`read_timeout`), HTTP 5xx e 429 (`http_status`), redirecionamento (`redirect`), resposta acima do limite (`response_too_large`), resposta vazia, truncada ou que não é DER (`malformed_response`), estado `waiting` ou recusa com `systemFailure`, `timeNotAvailable` ou `systemUnavail` (`tsa_unavailable`) |
| `TimestampRejectedException` | não | Recusa da TSA com outro motivo, como `badAlg`, `badRequest`, `badDataFormat`, `unacceptedPolicy` ou `unacceptedExtension` (`rejected_by_tsa`); HTTP 4xx fora do 429 (`http_status`); algoritmo ou resumo inválido na chamada |
| `InvalidTimestampException` | não | Carimbo recusado pela conferência; a porta registra um alerta em `ERROR` |
| `TimestampNotConfiguredException` | não | Ambiente sem TSA configurada; a porta nunca usa a configuração do outro ambiente |
| `TimestampCalledInTransactionException` | não | Chamada com transação do banco ativa na thread (erro de programação) |

Com HTTP 429 ou 503, o `Retry-After` em segundos ou em data HTTP vai em `retryAfter()`, contado a partir do `Clock` e limitado a `okei.tsa.max-retry-after`. Valor inválido, vencido ou zero é ignorado.

A porta não repete pedido. Quem chama decide o retry, normalmente pela fila de jobs: o tratador deixa sair a `TimestampUnavailableException` e a fila reagenda o job com backoff; para as falhas não repetíveis, o tratador lança `PermanentJobFailureException` com a falha como causa, e o job vai a `failed` na hora, com a classe da causa.

### Sem transação do banco

A porta recusa a chamada quando há transação ativa na thread, antes de abrir conexão, para a espera pela TSA não prender uma conexão do banco. O tratador de job que pede carimbo implementa `PhasedJobHandler` e chama a porta em `call`, a segunda das três fases, que roda sem transação e sem conexão do pool. `prepare` lê e grava o que for do banco antes da chamada, e `apply` grava o carimbo depois dela, com o token de lease conferido. O guia do modo é `docs/dev/jobs.md`.

O `callDeadline()` desse tratador é a soma de `okei.tsa.connect-timeout` e `okei.tsa.read-timeout`, e `okei.jobs.lease` precisa ser maior que ela somada aos prazos das outras duas fases; com os valores padrão, 15 segundos de chamada contra 5 minutos de lease.

## Configuração

| Propriedade | Padrão | Uso |
|---|---|---|
| `okei.tsa.max-skew` | `5m` | Desvio aceito entre o `genTime` e o relógio da aplicação, nos dois sentidos |
| `okei.tsa.connect-timeout` | `5s` | Prazo para abrir a conexão com cada endereço, até `10s` fora do modo local |
| `okei.tsa.read-timeout` | `10s` | Prazo sem receber byte. A troca inteira, do DNS ao fim da resposta, tem o prazo dos dois somados, mesmo que a TSA mande um byte de cada vez. Até `30s` fora do modo local |
| `okei.tsa.max-lookups` | `32` | Consultas de DNS simultâneas |
| `okei.tsa.max-connections` | `128` | Conexões abertas; cada TSA usa no máximo a metade |
| `okei.tsa.max-response-size` | `256KB` | Acima disso a leitura é cortada, sem ler o resto, e a falha é `response_too_large` |
| `okei.tsa.max-retry-after` | `10m` | Teto do `Retry-After` repassado na exceção |
| `okei.tsa.<ambiente>.url` | | Endereço da TSA do ambiente (`production` ou `sandbox`) |
| `okei.tsa.<ambiente>.trust-anchors` | | Lista de certificados das âncoras, em PEM, por endereço de recurso do Spring (`classpath:`, `file:`); com o prefixo `optional:`, o arquivo que não existe é ignorado, e ao menos uma âncora precisa ser lida |
| `okei.tsa.<ambiente>.username` e `.password` | | HTTP Basic, opcional; os dois juntos |
| `okei.tsa.<ambiente>.accepted-policy` | | OID da política aceita no carimbo, opcional |

Regras da URL, conferidas na subida da aplicação:

- `https`, com nome de domínio no host, em qualquer porta, sem fragmento e sem usuário e senha na própria URL (`https://usuario:senha@...` é recusada; use `username` e `password`). Host que é um endereço IP, em qualquer forma, e nome reservado são recusados;
- fora do modo local, o nome precisa resolver, e nenhum endereço da resposta pode ser interno ou reservado. A lista de faixas é a de `docs/dev/outbound-http.md`, a mesma dos webhooks;
- as outras regras são as da saída HTTP: nome com ao menos dois rótulos, caminho em ASCII, até `okei.outbound.max-url-length` caracteres e, na resposta do DNS, até 16 endereços;
- no modo local, com `okei.outbound.allow-loopback=true`, a URL pode ser de loopback, em qualquer porta, também por `http` e, nesse caso, sem credencial. Sem a propriedade, a URL de loopback é recusada na subida. Modo local é o perfil `local` ou `test` ativo e, junto, `okei.environment` igual a `local` ou `test` (`LocalEnvironmentGuard.isLocalMode`); qualquer combinação parcial, como o perfil `worker` com `okei.environment=local` e sem o perfil `local`, é recusada na subida pelo `LocalEnvironmentGuard`, antes de a TSA ser lida;
- nos perfis `worker` e `seal`, fora dos ambientes local e de teste, a aplicação não sobe sem ao menos um ambiente configurado.

As mensagens de erro da configuração dizem a propriedade e nunca o valor.

A guarda também vale a cada conexão. A porta fala com a TSA pelo cliente HTTP único da plataforma (`docs/dev/outbound-http.md`), numa instância só dela, com executor de DNS, conexões, prazos e portas separados dos webhooks. As portas são as das URLs configuradas acima, e não as de `okei.outbound.ports`. O cliente resolve o nome no momento da conexão, confere todos os endereços da resposta e conecta só neles. Se qualquer endereço é recusado, a tentativa inteira falha com `blocked_address`, mesmo que a resposta traga também um endereço público. Não há segunda resolução entre a conferência e a conexão, e um DNS que alterna entre um IP público e um interno não leva a conexão ao interno. A verificação TLS continua contra o nome da URL. Uma conexão aberta volta ao pool e é reaproveitada presa ao endereço em que foi aberta. No modo local, a guarda da conexão aceita além do endereço público só o loopback, com a liberação ligada. A política de egress de cada papel continua como segunda barreira.

As credenciais vão só à URL do próprio ambiente e só por `https`, no cabeçalho `Authorization`. Redirecionamento (301, 302, 303, 307 e 308) nunca é seguido: vira `TimestampUnavailableException` com `redirect`, e o destino não recebe pedido nem credencial. Certificado de cliente (mTLS) não é suportado nesta versão.

### Apontar para uma TSA real

```yaml
okei:
  tsa:
    production:
      url: https://tsa.example.com/tsa
      trust-anchors:
        - classpath:tsa/anchors/production.pem
      username: ${OKEI_TSA_PRODUCTION_USERNAME}
      password: ${OKEI_TSA_PRODUCTION_PASSWORD}
      accepted-policy: 2.999.1.1
```

As âncoras são os certificados públicos da cadeia da TSA (a raiz ou a AC emissora). O usuário e a senha vêm de variável de ambiente ou de cofre, nunca do repositório. A TSA de produção, a escolha da prestadora e o TrustStore de produção ficam para uma etapa posterior; até lá, a configuração do repositório aponta só para a TSA de teste.

No perfil `local`, o `application-local.yml` aponta os dois ambientes para a TSA do Compose (`http://localhost:${OKEI_PORT_TSA:18318}/tsa`, a porta do `.okei-local/ports.env`), com a raiz da AC de teste em `.okei-local/pki/root.crt` como âncora.

## Métricas e log

| Métrica | Tipo | Rótulos |
|---|---|---|
| `okei.tsa.skew.seconds` | gauge, último valor | `environment`, `outcome` (`ok` ou `invalid`) |
| `okei.tsa.requests` | contador | `environment`, `outcome` (`ok`, `unavailable`, `rejected`, `invalid`, `not_configured`), `reason` (o motivo da recusa quando `outcome` é `invalid`, e `none` nos outros) |

O desvio é `genTime` menos o `Clock`, em segundos, publicado a cada carimbo cuja assinatura e cadeia conferem, inclusive o recusado por desvio. O carimbo que não é da TSA do ambiente não publica desvio, para um `genTime` forjado não chegar à métrica. Nenhum rótulo leva URL, resumo, credencial ou identificador de tenant. O alerta de desvio e o de TSA indisponível são configurados no monitoramento.

A porta grava uma linha por chamada, com ambiente, resultado, motivo e duração: `INFO` no sucesso, `WARN` em indisponibilidade e recusa e `ERROR` no carimbo inválido. O `OnlineTSPSource` grava em `INFO` o texto de estado devolvido pela TSA; o `application.yml` sobe o nível dele para `WARN`.

## Testes

| Teste | O que confere |
|---|---|
| `TimestampPortIT` | Carimbo da TSA do `okei-devtools` (`DevPkiHttpServer` com o `DevTsa`) no loopback, com relógio simulado, nos três algoritmos; `certReq` e nonce novo no pedido; recusa de algoritmo e de resumo inválidos antes da conexão; o `TSPSource` do DSS |
| `TimestampAttackIT` | Pela porta e pelo `TSPSource`: carimbo de outra AC, do certificado de selo, de TSA com `timeStamping` não crítico, de TSA vencida, do outro ambiente, com assinatura alterada e com a cadeia trocada; nonce de outro pedido, ausente, mais um e repetição de resposta; 10.000 pedidos sem nonce repetido; outro resumo, outro algoritmo e bit trocado; 50 chamadas simultâneas com duas respostas trocadas; política diferente, recusada com `accepted-policy` e aceita sem ela; isolamento entre ambientes; credencial só no `https` do ambiente; redirecionamento não seguido; DNS que alterna IP público e `127.0.0.1` nunca leva a conexão ao interno, resposta com um endereço aprovado e um interno recusada sem conexão, e o TLS confere o nome da URL |
| `TimestampFailureIT` | Conexão recusada, prazo de conexão, TSA muda, um byte de cada vez, 5xx, 429 e 503 com e sem `Retry-After`, resposta vazia, truncada e que não é DER, estados de indisponibilidade e de recusa, 4xx, resposta acima do limite (cortada sem ler o resto), ambiente sem configuração |
| `TimestampJobRetryIT` | Com o PostgreSQL do Testcontainers e a fila de jobs: TSA fora do ar reagendada até voltar e terminar em `done`; carimbo inválido em `failed` na primeira tentativa, só com a classe do erro; a única conexão do worker livre enquanto a TSA não responde; o lease maior que os prazos da TSA |
| `TimestampConfigTest` | Valores padrão, guarda de URL, credenciais, âncoras, política, bean só nos perfis `worker` e `seal` e a aplicação que não sobe sem a configuração |
| `TsaEndpointTest` | A URL da TSA pela leitura e pela guarda da saída, sem cópia no pacote do adaptador |
| `TsaOutboundIT` | A TSA do Compose pelo cliente único, no modo local |
| `TimestampTransactionGuardTest` | Recusa com transação ativa, antes da rede; passagem fora de transação e em `NOT_SUPPORTED` |
| `TimestampSkewMetricTest` | Desvio de 3 s, -5 s e de 6 min (recusado e publicado), tolerância configurável, contadores e rótulos fechados |
| `TimestampSourceRuleTest` | Regra do `OnlineTSPSource` e do `TSPSource` com iscas em `archfixtures.tsp` |
| `TimestampLogScanTest` | Canário na senha, na URL e no texto de erro da espiã fora do log e das mensagens de exceção, em todos os caminhos de falha |

A TSA-espiã dos testes (`SpyTsa` e `TokenMinter`) monta o CMS do carimbo à mão com os certificados do `okei-devtools`, para produzir carimbos que o gerador do Bouncy Castle recusaria. As chaves nascem em memória a cada execução; os PEM das âncoras vão para um diretório temporário, só com certificados públicos.
