# Limite de requisições

O pacote `api.ratelimit` limita as requisições da `/v1` por credencial e as das rotas públicas por endereço do cliente, com um balde de fichas do Bucket4j (8.23.0, `bucket4j_jdk17-postgresql`, Apache-2.0) e o estado na tabela `rate_limit_bucket` do PostgreSQL, compartilhada por todas as instâncias do papel `api`.

## Balde por credencial

Cada credencial tem um balde de 100 fichas, que se reabastece aos poucos a 600 por minuto: uma ficha a cada 100 ms, e o balde vazio volta cheio em 10 s. As 100 primeiras requisições passam de uma vez (a rajada); depois disso, passa uma a cada 100 ms.

- Toda requisição em `/v1/**` com credencial resolvida (segredo, prefixo e validade conferidos) consome uma ficha, inclusive a que termina em 4xx ou 5xx e a que tem a transação do negócio desfeita: o 403 de organização ou conta desativada, o 404 e o 422 de `account_id`, o 403 de escopo e o 404 de recurso.
- Com o balde esgotado, a resposta é o 429, no lugar do 403 de estado e do 404 e do 422 de `account_id`, e a conta-alvo não é consultada no banco.
- A requisição recusada com 429 não consome outra ficha.
- O 401 (credencial que não autentica) não consome ficha da credencial. Ele conta nos baldes das falhas de autenticação, abaixo.
- O balde é da credencial, separado por ambiente: outra credencial da mesma conta, da mesma organização ou de outra organização, e a chave `ak_test_` ao lado da `ak_live_`, têm cada uma o seu.
- O balde da credencial não depende do endereço. Trocar o endereço de origem ou o `X-Forwarded-For` não o muda.
- A credencial de organização tem um balde só, qualquer que seja a conta-alvo.

O limitador é consultado dentro da autenticação, pelo `CredentialCheckpoint` do `iam`: o filtro de chave da cadeia da `/v1/**` passa ao `ApiKeyAuthenticator` um ponto de controle que o autenticador chama logo depois de o segredo conferir e antes das checagens de organização, de conta e de conta-alvo. Os três cabeçalhos de limite restante entram na resposta assim que o limitador decide, antes de qualquer outra resposta da requisição. A ordem na requisição é `RequestIdValve`, `RequestIdFilter`, teto de corpo, cadeia de segurança (resolução da credencial e, logo depois, o limite), checagens de estado e de conta-alvo, e controller. A requisição limitada não chega ao controller, não abre transação de negócio e não grava registro de idempotência.

## Endereço do cliente

O `ClientIpResolver` dá o endereço que vale para os baldes por endereço. É o da conexão. Nenhum cabeçalho o muda, a não ser que a conexão venha de um proxy confiável, uma das faixas de `okei.ratelimit.trusted-proxies` (CIDRs, vazia por padrão).

Vindo de um proxy confiável, o `X-Forwarded-For` é lido da direita para a esquerda. As entradas que são proxies da lista são puladas, e a primeira fora dela é o cliente. Nada à esquerda dessa entrada é lido nem conta, porque quem chama escreve ali o que quiser. Se todas estiverem na lista, vale o endereço da conexão.

- O cabeçalho repetido é lido como um só, também a partir do fim.
- A entrada do cliente vale em IPv4 e em IPv6, com porta (`203.0.113.7:443`, `[2001:db8::7]:443`) e, no IPv6, com colchetes. A porta não muda o balde.
- Se a entrada do cliente não for legível (vazia, `unknown`, com zona de IPv6 ou IPv4 fora dos quatro números decimais), a requisição vai ao balde do endereço da conexão, o do proxy, e o contador `okei.ratelimit.invalid_forwarded_for`, sem rótulo, sobe. O mesmo vale com mais de 10 proxies da lista pulados. Quem escreve essa entrada é o proxy, e não o cliente: contador acima de zero é configuração errada do proxy, e enquanto ela durar os clientes dele dividem um balde.
- `Forwarded`, `X-Real-IP`, `True-Client-IP`, `CF-Connecting-IP` e `X-Client-IP` nunca são lidos, nem de um proxy confiável.
- `::ffff:a.b.c.d` é o IPv4 `a.b.c.d`.
- O IPv4 conta inteiro. O IPv6 conta pelos primeiros `okei.ratelimit.ipv6-prefix` bits (64 por padrão), porque quem recebe um bloco troca de endereço à vontade dentro dele.
- Nenhum texto é consultado no DNS.

`server.forward-headers-strategy` é `none`: em algumas plataformas o Spring Boot ligaria a válvula do Tomcat, que confia em toda rede privada e trocaria o endereço da conexão antes de a aplicação vê-lo. A lista de proxies tem de trazer só os proxies da infraestrutura. Com uma faixa larga demais, um cliente dentro dela escolhe o próprio endereço. Com um proxy de fora da lista, todos os clientes atrás dele dividem o mesmo balde.

Uma faixa malformada recusa a subida do papel `api`, sem mostrar o valor.

## Rotas públicas

As rotas públicas dinâmicas (a página de assinatura e o validador) não têm credencial de API e são limitadas por endereço. Cada uma pertence a uma classe (`shared.PublicRouteClass`), e cada classe tem um balde por endereço:

| Classe | Rotas | Por minuto | Propriedade |
|---|---|---|---|
| `TOKEN_AND_OTP` | Troca do token do link e conferência do código de uso único | 30 | `token-and-otp` |
| `SIGN` | Assinar | 30 | `sign` |
| `VALIDATE_BY_CODE` | Validador, consulta por código | 20 | `validate-by-code` |
| `VALIDATE_BY_FILE` | Validador, envio de arquivo | 5 | `validate-by-file` |

O balde tem o tamanho do valor por minuto e se reabastece aos poucos: na classe de 30 por minuto, uma ficha a cada 2 s. Sem ficha, a resposta é 429 `rate_limited` com `Retry-After` e sem os cabeçalhos `X-RateLimit-*`, que são da credencial.

Para ligar uma rota a uma classe, anote o método do controller:

```java
@PublicRouteLimit(PublicRouteClass.VALIDATE_BY_CODE)
@GetMapping("/validate/{code}")
```

A rota que não precisa do limite declara `@PublicRouteLimitExempt(reason = "...")`. Todo método de rota dos controllers de `signing.web` e de `validator.web` tem uma das duas anotações; sem ela, a `PublicRouteRateLimitRuleTest` recusa o build.

O `PublicRouteLimitFilter` procura a rota na tabela do Spring MVC antes do despacho e só consulta um balde quando ela tem classe. O recurso estático, servido pelo handler de recursos, a rota isenta e o caminho sem rota não consomem ficha. Ele é um filtro, e não um interceptor, porque o Spring MVC lê o formulário com arquivo antes de chamar os interceptores: a requisição recusada não chega a ter o corpo lido.

## Falhas de autenticação

Toda falha de autenticação na `/v1/**` consome uma ficha de dois baldes: o do endereço do cliente e o do `key_id` apresentado, exista a credencial ou não. Os dois são de 30 por minuto. Com um deles esgotado, a falha seguinte recebe 429 `rate_limited` com `Retry-After`, a maior das duas esperas, no lugar do 401. Esse 429 não traz `X-RateLimit-*` nem `WWW-Authenticate`.

- O balde do endereço contém quem testa muitas chaves; o do `key_id`, quem testa a mesma chave a partir de muitos endereços.
- Toda falha conta nos dois, também no segundo quando o primeiro já esgotou.
- O limite do `key_id` é aproximado no modo degradado: com K instâncias decidindo pelo balde local, ele pode chegar a (K + 1) × 30, ou 90 com duas (abaixo, em "Limite do modo degradado").
- A requisição sem uma chave no formato (cabeçalho ausente, malformado ou de outro esquema) não tem `key_id` e só conta no balde do endereço.
- O `key_id` que existe e o que não existe têm a mesma resposta, no 401 e no 429, salvo o request id.
- O 429 sai depois da comparação do segredo, que roda sempre, com o `key_id` que existe e com o que não existe (`docs/dev/credenciais-de-api.md`).
- A credencial correta nunca consulta esses baldes. Quem gasta os do endereço ou os do `key_id` de um cliente não tira a API dele.

O `KeyAuthenticator` informa a falha ao `CredentialCheckpoint` (`failed`), e o filtro de chave consulta o `AuthFailureLimiter`. Os dois consumos dividem o prazo de 200 ms.

### Teto de baldes por `key_id`

Quem chama inventa o `key_id`, e cada um novo criaria uma linha na tabela. O `BucketCeiling` limita as linhas da classe a `okei.ratelimit.auth-failures.per-key-id.max-buckets` (100.000). Os 4 primeiros bytes da chave dessas linhas são fixos, vindos do HMAC do nome da classe, e por isso a classe é uma faixa da chave primária e pode ser contada sem outra coluna.

- O `key_id` que já tem linha passa sempre e continua no seu balde.
- O novo passa enquanto houver lugar. Acima do teto, ele gasta de um balde de transbordo na tabela, um só, com a mesma política, e conta em `okei.ratelimit.decision` com `result=table_full`.
- O novo também tem teto por minuto: cada instância cria até `okei.ratelimit.auth-failures.per-key-id.max-new-buckets-per-minute` (1.000) linhas da classe nos últimos 60 segundos, com a mesma janela das classes por endereço. Acima disso, ele gasta do mesmo balde de transbordo, sem criar linha, e conta no mesmo `table_full`.
- No teto, até 1.000 linhas vencidas saem a cada contagem, antes de a nova ser recusada.
- A contagem vem do banco no máximo uma vez por segundo, e cada linha que a instância cria soma uma no meio-tempo. Se a contagem falhar, o teto vale como cheio até a seguinte.

Com várias instâncias, o teto é aproximado. Uma instância não vê o que as outras criaram desde a última contagem dela, e a janela do teto por minuto é móvel: as 1.000 linhas de uma instância podem sair todas no mesmo segundo. O excesso sobre os 100.000 é então de até 1.000 linhas por instância além da que conta, ou (K - 1) × 1.000 com K instâncias, e a contagem seguinte fecha a entrada. Com duas instâncias, a tabela chega a 101.000 linhas; com quatro, a 103.000.

A linha aceita e ainda não gravada na hora da contagem também fica fora dela. Isso soma, em qualquer número de instâncias, no máximo os outros comandos em voo da instância que conta: `okei.api.rate-limit.pool-size` menos 1, 3 no padrão.

## Teto de linhas novas por endereço

Quem tem uma faixa grande de IPv6 troca de rede de 64 bits a cada requisição, e cada rede nova criaria uma linha. Nas quatro classes de rota pública e na das falhas por endereço, o `NewKeyRateCeiling` limita as linhas que cada instância cria por classe nos últimos 60 segundos, com um teto para o IPv4, `max-new-buckets-per-minute.ipv4` (1.000), e outro para o IPv6, `max-new-buckets-per-minute.ipv6` (1.000). A janela anda com cada requisição: o lugar volta um minuto depois da criação que o ocupou, e não na virada do minuto do relógio.

- O endereço que já tem linha passa sempre, continua no seu balde e não conta. Saber disso custa uma consulta pela chave primária a cada comando dessas classes.
- Acima do teto, o endereço novo não cria linha. O IPv6 gasta de um balde local da rede, com a cota da classe, e do balde do bloco dele, descrito na seção seguinte. O IPv4 tem o destino da chave nova com o mapa local no teto: segue sem limite na troca do token e em assinar, e gasta do balde de transbordo da instância no validador e nas falhas de autenticação. A requisição do IPv4 conta em `okei.ratelimit.decision` com `result=local_full`.
- Os dois tetos têm contas separadas. Um ataque por muitas redes de IPv6 esgota só o do IPv6: o endereço IPv4 novo cria a sua linha e tem o seu balde, em todas as classes. `::ffff:a.b.c.d` conta como IPv4.
- A credencial correta continua sem passar por esses baldes.
- A conta fica na memória da instância. Um contador no banco seria uma linha que toda requisição de endereço novo atualiza, uma disputa que o atacante provoca quando quer. Com K instâncias, o ritmo máximo é K vezes o teto.

O teto do IPv4 não tem um segundo balde. Quem tem mais de 1.000 endereços IPv4 pode mantê-lo esgotado, e o IPv4 novo divide então o balde de transbordo com ele no validador e nas falhas de autenticação. Contra isso, a proteção é a de borda.

O teto segura o ritmo, e não o total. Ele não apaga nada: as linhas vencidas são apagadas por outro job, do papel `worker`, que ainda não existe.

## Balde por bloco `/48` do IPv6

Quem tem um bloco `/48` tem 65.536 redes de 64 bits, e cada uma teria a cota inteira da classe. Por isso toda requisição IPv6 precisa de duas fichas: a do balde da rede dela e a de um balde do bloco `/48` (`PrefixBuckets`), nas quatro classes de rota pública e na das falhas por endereço. Ela só passa com as duas. O balde do bloco fica na memória da instância, num mapa por classe, e não grava nada no banco.

- A rede sem linha, com o teto de linhas novas do IPv6 esgotado, gasta de um balde local da rede, com a cota da classe, além da ficha do bloco. Esse balde fica no mapa dos baldes locais da classe, descrito em "Disputa, indisponibilidade e balde local".
- No modo degradado, quando o balde local decide no lugar do banco, o balde do bloco vale do mesmo jeito.
- Todas as redes de um bloco, com linha ou sem linha, dividem a cota dele. Um endereço de outro `/48` tem o balde do bloco dele inteiro, e gastar o bloco numa classe não gasta o do mesmo bloco em outra.
- O IPv4, a credencial e o `key_id` não têm balde de bloco. O IPv4 novo cria a linha dele, e o que passa da cota da classe recebe 429 do próprio balde.

A ordem é esta: a requisição reserva uma ficha do bloco, consulta o balde da rede e, se ele aprova, gasta a reserva. A recusa de um balde não gasta a ficha do outro:

- Se o bloco recusa, o 429 sai sem consultar o banco, e a rede fica com as fichas que tinha.
- Se a rede recusa, a reserva volta inteira ao bloco. Quem insiste com uma rede esgotada não gasta o bloco das outras.
- Se o banco não responde no prazo, quem decide pela rede é o balde local, e a regra é a mesma: só a requisição que passa gasta do bloco. Numa exceção, a reserva também volta. Um banco lento não esvazia o bloco sozinho.

A ficha reservada não serve a outra requisição enquanto o banco não responde. Com o bloco quase vazio, uma requisição pode então receber um 429 a mais, com espera de uma ficha do bloco. O contrário não acontece: o bloco nunca aprova mais do que a cota.

O `Retry-After` é o do balde que recusou. Se o bloco recusa e a instância já sabe que o balde da rede também está vazio, vale a maior das duas esperas, com a da rede contada até o tempo de uma ficha dela. Quando quem recusa é o balde local da rede, a espera é a dele inteira, que chega a 60 segundos quando a rede gastou uma cota no balde local, com o banco fora do ar, e outra no banco.

O balde do bloco vale `okei.ratelimit.prefix-bucket-factor` (64) vezes a cota da classe, no tamanho e no ritmo:

| Classe | Por minuto de um endereço | Por minuto de um bloco |
|---|---|---|
| Troca do token e código de uso único | 30 | 1920 |
| Assinar | 30 | 1920 |
| Validador por código | 20 | 1280 |
| Validador por arquivo | 5 | 320 |
| Falha de autenticação por endereço | 30 | 1920 |

O produto do valor por minuto da classe pelo fator é conferido na subida: acima de 60 bilhões por minuto, uma ficha por nanossegundo, a aplicação não sobe.

O fator existe por causa da operadora móvel, que dá uma rede de 64 bits a cada aparelho: um `/48` pode ter milhares de pessoas, e todas dividem o balde dele. Quantas são, na prática, ainda falta medir, e as duas métricas abaixo servem para isso.

O bloco é sempre o `/48`, qualquer que seja o `okei.ratelimit.ipv6-prefix`. Com 48 ou menos nessa propriedade, a rede contém o bloco inteiro, e o balde dela, com uma cota da classe, recusa antes do balde do bloco.

Cada mapa tem um teto de blocos, `prefix-bucket-max-keys` (10.000 por classe e por instância). Um bloco ocupa um lugar, qualquer que seja o número de redes dele, e sai quando o balde enche de novo. Com o mapa no teto, o bloco novo não entra, e a rede com linha, ou que ainda pode criar uma, segue só com o balde dela.

A rede sem linha, acima do teto de linhas, depende de dois mapas, o dos baldes locais e o dos blocos. O balde que não tem lugar no mapa dele é trocado pelo destino da classe, e o outro continua tendo de aprovar. O destino é seguir sem limite na troca do token e em assinar, e gastar do balde de transbordo no validador e nas falhas de autenticação:

| Mapa no teto | Troca do token e assinar | Validador e falhas de autenticação |
|---|---|---|
| Nenhum | Rede e bloco | Rede e bloco |
| O dos blocos | Rede | Rede e transbordo |
| O dos baldes locais | Bloco | Transbordo e bloco |
| Os dois | Sem limite | Transbordo |

Sem lugar em nenhum dos dois, vale só o destino, gasto uma vez.

Um mapa cheio, com a contagem de redes descrita abaixo, ocupa 2 MB (196 bytes por bloco, medidos no JDK 25 com os ponteiros comprimidos), e os cinco, 9,8 MB por instância, que se somam à reserva dos baldes locais, abaixo. Quem aumentar um teto soma a diferença.

Em `okei.ratelimit.decision`, com o rótulo da classe:

- `result=prefix_refused`: o bloco recusou.
- `result=prefix_bucket`: a rede sem linha, acima do teto de linhas, passou com a ficha do bloco.
- `result=prefix_full`: o bloco não tinha lugar no mapa.
- `result=local_full`: a rede sem linha não tinha lugar no mapa dos baldes locais.

A métrica `okei.ratelimit.prefix_networks` conta blocos, conforme o número de redes diferentes que cada um mostrou no minuto: o rótulo `at_least` é 1, 4, 16, 64, 256, 1024 ou 2048, e um bloco conta uma vez em cada nível que alcança. Uma rede recusada também conta. O número é uma estimativa, com erro típico de 5% em 1.024 redes e de 8% em 2.048, e a instância acompanha os primeiros 1.000 blocos de cada minuto em cada classe. Nenhum log ou métrica traz o endereço, o bloco ou a rede.

### O que o balde do bloco não resolve

- Quem divide o `/48` com o atacante divide o balde com ele, e pode receber 429 durante o ataque, também em assinar e também com linha, depois de o bloco gastar 64 vezes a cota da classe. Com o fator padrão, 64 redes diferentes, cada uma com a cota da classe, bastam para esvaziar o bloco.
- Quem tem muitos `/48` tem um balde em cada um, e pode encher o mapa. A rede com linha fica então só com o balde dela, sem o limite do bloco. Para manter o mapa cheio é preciso gastar de 10.000 blocos mais depressa do que eles enchem: pela conta, cerca de 320 mil requisições por segundo em cada instância nas classes de 30 por minuto, 213 mil no validador por código e 53 mil no envio de arquivo. Esses números são contas com os valores padrão, e não medidas. O alerta sobre `result=prefix_full` fica com a operação.
- Quem tem muitas redes pode encher também o mapa dos baldes locais. Em assinar e na troca do token sobra então só o balde do bloco para a rede sem linha, e ela passa da cota da classe até a do bloco. Pela mesma conta, com 100.000 chaves por mapa, mantê-lo cheio só com redes sem linha pede cerca de 50.000 requisições aprovadas por segundo em cada instância em assinar, na troca do token e nas falhas de autenticação, 33.333 no validador por código e 8.333 no envio de arquivo. A métrica é `result=local_full`.
- Com várias instâncias e redes que já têm linha, encher esse mapa custa menos. A resposta do banco com saldo zero guarda a chave por até 60 segundos em cada instância que a recebe, e uma requisição recusada basta para isso. Pela conta, com 6 instâncias e 100.000 redes com linha, são cerca de 9.700 requisições por segundo em cada instância em assinar e 2.800 no envio de arquivo. O balde do bloco continua valendo para essas requisições.
- Cada instância tem os seus mapas. Com K instâncias, um bloco chega a K vezes a cota dele, e a rede sem linha, a K vezes a cota da classe.

Contra esse volume, muitos `/48` e com muitas instâncias, a proteção é a de borda.

## Ordem dos filtros

| Ordem | Etapa | Rotas |
|---|---|---|
| 1 | `RequestIdValve` e `RequestIdFilter`: request id | Todas |
| 2 | `RequestBodyLimitFilter`: teto do corpo | `/v1/**` |
| 3 | `PublicRouteLimitFilter`: limite por endereço | Públicas com classe |
| 4 | Cadeia do Spring Security: na `/v1/**`, a chave de API, os baldes das falhas quando ela não autentica, o limite por credencial e as checagens de estado e de conta-alvo | Todas |
| 5 | Despacho do Spring MVC, com os interceptores e o controller | Todas |

## Política

A `RateLimitPolicy` tem o limite por minuto e a rajada. O padrão é 600 por minuto com rajada de 100. Nenhuma política fica abaixo de 60 por minuto, a rajada fica entre 1 e o limite por minuto, e a construção recusa o resto.

O `RateLimitPolicyResolver` lê os valores de uma `RateLimitPolicySource`. Valor que a política recusa vira o padrão e incrementa o contador `okei.ratelimit.invalid_policy`, sem rótulo. Por ora a fonte devolve sempre o padrão; o valor por conta, gravado e editável, entra com a coluna em `account`. A política faz parte da chave do balde: uma política nova começa num balde cheio.

## Respostas e cabeçalhos

Toda resposta a requisição com credencial resolvida, de sucesso ou de erro, traz os três cabeçalhos do contrato, calculados depois do consumo e tirados do balde que decidiu (o global ou o local):

| Cabeçalho | Valor |
|---|---|
| `X-RateLimit-Limit` | Requisições por minuto da política (600) |
| `X-RateLimit-Remaining` | Fichas no balde depois desta requisição |
| `X-RateLimit-Reset` | Segundos, arredondados para cima, até o balde voltar a ter ficha; 0 quando ainda tem |

Sem ficha, a resposta é 429 no modelo de erro, com `request_id`, o código `rate_limited`, os três cabeçalhos e `Retry-After`: segundos inteiros, arredondados para cima, entre 1 e a janela completa do balde (o tempo para ele encher do zero, 10 s no padrão e nunca acima de 60 s). Valor absurdo vindo do armazenamento fica nesse teto. O 429 sai de três origens: o balde global, o balde local e o grupo cheio da chave (abaixo), este sempre com `Retry-After: 1` e `X-RateLimit-Remaining: 0`. Ele é montado por `AccessErrorResponses.domain`, o mesmo montador que o `ApiExceptionHandler` usa para toda `DomainException`, e os cabeçalhos saem só de `RateLimitHeaders`.

## Um comando por chave

Cada instância tem no máximo um comando ao banco em voo por chave de balde (`api.internal.ratelimit.KeyCoalescer`). A primeira requisição de uma chave sem comando em voo leva o comando; as que chegam com ele em voo esperam juntas, na própria thread, sem vaga do executor e sem conexão. Quando o comando volta, o seguinte decide o grupo inteiro de uma vez: consome até n fichas num comando só (`tryConsumeAsMuchAsPossible(n)` do Bucket4j) e aprova as k primeiras, na ordem de chegada; as outras recebem 429 sem consumir ficha. Quem vence o prazo sai do grupo: não ocupa lugar nele nem gasta ficha no comando seguinte. A entrada da chave sai do mapa quando não há mais grupo, também quando o comando termina com um `Error`, que conta como `unavailable`.

O grupo de espera de uma chave vai até a capacidade da política (100 no padrão). A requisição que seria a 101ª do grupo recebe 429 na hora, sem SQL, sem consumir ficha, e conta em `okei.ratelimit.decision` com `result=queue_full`. Um comando não aprova mais que a capacidade do balde, então nenhuma requisição além da 100ª do grupo passaria.

Assim, a fila na linha do banco tem no máximo um comando por instância, qualquer que seja o tamanho da rajada. O prazo de 200 ms conta da chegada de cada requisição, com a espera no grupo incluída.

## Pool e executor próprios

O limitador tem um pool Hikari próprio (`api.internal.ratelimit.LimiterDataSource`), com a URL, o usuário e a senha de `spring.datasource` (o papel `app_api`) e até `okei.api.rate-limit.pool-size` conexões (padrão 4). Parado, ele mantém `okei.api.rate-limit.pool-minimum-idle` (padrão 2); as outras abrem com o uso e fecham depois de 10 minutos ociosas. Cada conexão nasce com `lock_timeout = 100ms` e `statement_timeout = 150ms` na sessão, pelo parâmetro `options` do driver, e com o nome de aplicação `okei-ratelimit`, que a distingue no `pg_stat_activity`. O pool só serve ao limitador: nada do negócio herda os dois tempos, e o limitador não tira conexão do pool do negócio. A espera por conexão do pool é o piso do HikariCP 7.1.0, 250 ms, e a validação da conexão que estava parada soma até mais 250 ms. A requisição não espera por elas, porque o prazo de 200 ms corta antes. O `requestTimeout` do Bucket4j fica como teto de reserva entre os comandos. O limitador não muda configuração de sessão de outra conexão, e o `TenantContext` não entra nesse caminho.

As conexões paradas atendem a primeira rajada depois de um tempo sem uso, quando muitas chaves chegam juntas; uma chave só usa uma conexão. Em cinco rajadas de 228 requisições de 40 credenciais, com 1 ms de latência no banco, o balde local decidiu 380 vezes com 1 conexão parada, 59 com 2 e 48 com 4.

O executor tem no máximo P threads de plataforma (P = tamanho do pool), uma vaga por conexão, sem fila: o comando que não consegue vaga dentro do prazo termina em `saturated`. Uma credencial disputada ocupa no máximo 1 das P vagas por instância, e cada vaga fica presa no máximo o `statement_timeout` de cada comando ou, com o banco sem responder, os até 500 ms para obter a conexão mais o prazo do cliente (`okei.api.rate-limit.socket-timeout`, 1 s).

A vaga volta ao fim de cada comando. Se a chave tem um grupo à espera, a primeira requisição dele disputa a vaga de novo, na própria thread, atrás de quem já esperava (o semáforo é justo). Assim, P credenciais com tráfego contínuo atrasam as outras em um comando, sem ocupar todas as vagas. Quem disputa a vaga e vence o prazo sai em `saturated` e passa a vez à seguinte do grupo.

### Conexões por instância

Uma instância do papel `api` abre até 18 conexões, somando os três pools:

| Pool | Banco e papel | Máximo | Parado |
|---|---|---|---|
| Negócio (`spring.datasource`) | Principal, `app_api` | 10, o padrão do HikariCP | 10 |
| Limitador (`okei.api.rate-limit.pool-size`) | Principal, `app_api` | 4 | 2 |
| Keystore (`okei.keystore.datasource.maximum-pool-size`) | Keystore, `ks_app` | 4 | 4 |

O pool do limitador abre as paradas logo depois da subida, sem esperar consulta; os outros dois só abrem na primeira. "Parado" é o que cada um mantém depois de 10 minutos sem uso. No banco principal são até 14 por instância, e 12 com ela parada. O PostgreSQL vem com `max_connections = 100`, e 3 delas são só do superusuário. Seis instâncias no máximo do pool usam 84 das 97 restantes e deixam 13 para os outros papéis, as migrações e a administração. Quem aumenta um pool ou o número de instâncias refaz essa conta. Sem conexão livre no servidor, o negócio responde 503, e o limitador passa a decidir pelo balde local.

## Disputa, indisponibilidade e balde local

Cada consulta termina numa classe:

| Classe | Quando | Quem decide | Sinal |
|---|---|---|---|
| `ok` | O comando voltou | Balde global | Nenhum |
| `contended` | A trava da linha não veio no `lock_timeout` (SQLSTATE 55P03) | Balde local | Só a métrica |
| `unavailable` | Erro de conexão, tabela ou privilégio ausente, `statement_timeout`, outro erro de SQL ou o prazo de 200 ms vencido com o comando em voo | Balde local | Métrica e linha `ratelimit_store_unavailable` |
| `saturated` | Sem vaga no executor dentro do prazo | Balde local | Métrica e linha `ratelimit_store_unavailable` |

O balde local da instância (`api.internal.ratelimit.LocalBuckets`) usa a mesma política e o mesmo relógio injetado. Ele nasce com o último saldo que a instância viu dessa chave no balde global, ou cheio se ela não viu nenhum, e fica em memória até encher de novo (10 s no padrão, a partir do vazio). O 429 dele sai com `Retry-After`, e os cabeçalhos são os dele. O saldo visto de uma chave saudável também ocupa lugar no mapa, e o balde da rede IPv6 sem linha acima do teto de linhas novas também.

Cada classe de balde (`BucketClass`) tem o seu mapa, com o seu teto de chaves: encher o mapa de uma classe não muda a decisão das outras. As chaves que já encheram saem antes de uma chave nova entrar, por uma fila de vencimentos. Com o teto ocupado por baldes que ainda não encheram, a chave nova tem um de dois destinos, conforme a classe:

| Classe | Rótulo | Chave nova com o mapa no teto |
|---|---|---|
| Credencial | `credential` | Segue sem limite |
| Troca do token e código de uso único | `public_token_otp` | Segue sem limite |
| Assinar | `public_sign` | Segue sem limite |
| Validador por código | `public_validator_code` | Gasta do balde de transbordo |
| Validador por arquivo | `public_validator_file` | Gasta do balde de transbordo |
| Falha de autenticação por endereço | `auth_failure_ip` | Gasta do balde de transbordo |
| Falha de autenticação por `key_id` | `auth_failure_key_id` | Gasta do balde de transbordo |

O endereço IPv4 novo acima do teto de linhas novas por minuto tem o mesmo destino, e também o IPv6 nessa situação cujo bloco `/48` não tem lugar no mapa de blocos, depois de o balde local da rede aprovar.

O balde de transbordo é um por classe e por instância, com a política da classe. Ele fica fora do teto e nunca sai da memória. Todas as chaves novas o dividem, e, esgotado, a resposta é 429 com `Retry-After`. A credencial e a página de assinatura ficam sem ele porque um balde dividido recusaria quem é legítimo. Nos dois destinos a requisição conta em `okei.ratelimit.decision` com o rótulo da classe e `result=local_full`. A do IPv6 cujo bloco `/48` ficou sem lugar no mapa de blocos conta com `result=prefix_full`, e também com `local_full` se a rede sem linha não coube no mapa local. Com o banco fora do ar e o mapa local no teto, a rede que já tem linha tem o mesmo destino da chave nova, porque a instância não consegue consultar a linha; no IPv6, a ficha do bloco `/48` continua sendo exigida se o bloco tem lugar no mapa dele. Sem lugar também para o bloco, vale só o destino da classe. Não há linha de log por requisição.

Com os sete mapas cheios nos tetos padrão (700.000 chaves), os baldes locais ocupam 140 MB de memória na instância, 20 MB por mapa e cerca de 210 bytes por chave, medidos no JDK 25 com os ponteiros comprimidos. O heap do papel `api` reserva esses 140 MB por instância, mais 10 MB para os mapas de blocos `/48`. Quem aumentar um teto soma a diferença à reserva.

As fichas gastas no balde local não chegam ao banco. Quando o banco volta a decidir, o balde local passa a valer o saldo visto no global menos o que foi gasto só nele e que o tempo ainda não repôs; uma disputa seguinte não recomeça do saldo cheio. As requisições que o banco aprova nesse intervalo seguem o balde global, e o saldo local pode ficar negativo, até uma capacidade. Nesse caso a chave leva até o dobro da janela (20 s no padrão) para encher.

A métrica `okei.ratelimit.decision` leva `bucket` (o rótulo da classe) e `result`, que é uma lista fechada: `queue_full` (grupo da chave cheio), `table_full` (teto de baldes de `key_id` na tabela, ou linhas novas do minuto dessa classe esgotadas), `local_full` (mapa local no teto, ou linhas novas do minuto de uma classe por endereço esgotadas em IPv4), `prefix_bucket` (linhas novas esgotadas em IPv6, aprovação com a ficha do bloco `/48`), `prefix_refused` (recusa do balde do bloco) e `prefix_full` (mapa de blocos no teto).

A métrica `okei.ratelimit.store_failure` leva `bucket` (o rótulo da classe) e `result` (`contended`, `unavailable` ou `saturated`), sem identificador. A linha de log `ratelimit_store_unavailable bucket=<classe> result=<resultado>` sai para `unavailable` e `saturated`, sem exceção, identificador nem endereço, porque a mensagem de um erro do banco pode trazer o valor da chave. A `contended` fica só na métrica: quem a provoca é a rajada, e uma linha por requisição faria do log um amplificador. O alerta sobre o sinal fica com a operação.

### Limite do modo degradado

Quando o balde local decide, a conta deixa de ser uma só. Numa janela sem reposição, uma chave tem no máximo **(K + 1) × capacidade** aprovações, com K o número de instâncias que decidiram pelo balde local na janela. Cada balde local aprova até o último saldo que viu do global, no máximo a capacidade, e as fichas gastas nele não chegam ao banco. Quando o banco volta, o global ainda aprova a capacidade dele. Com a rajada de 100, são até 200 aprovações com uma instância e 300 com duas. Se a janela dura o bastante para repor fichas, o limite é (K + 1) × (capacidade + taxa × duração). Com o mapa local no teto, valem os destinos da tabela acima.

O erro também vai para o outro lado. Um saldo visto que ficou velho pode ser menor que o do global, e o balde local recusa uma requisição que o banco aprovaria. Essa recusa a mais é aceita. O 429 dela sai com o `Retry-After` do balde que decidiu.

Com o banco dentro do prazo, nada disso vale: a mesma credencial tem no máximo a capacidade, com qualquer número de instâncias, e nenhuma recusa a mais.

A razão de não falhar fechado continua: o estado fica no mesmo PostgreSQL do negócio, e nenhum segredo depende do limitador para resistir a força bruta. O limitador protege capacidade e custo.

### Na subida e no fim do prazo

Na montagem, o repositório roda uma vez em memória o comando de consumo do Bucket4j, para a carga das classes acontecer na subida e não pesar na primeira consulta.

Uma requisição que venceu o prazo à espera de um comando já enviado ao banco é decidida pelo balde local, e o comando, quando volta, ainda conta a ficha dela no balde global. Se o balde local a aprovou, ela conta nos dois. O erro vai para o lado de limitar mais.

## Estado e chave do balde

A `V21__rate_limit_bucket.sql` cria `public.rate_limit_bucket`:

| Coluna | Conteúdo |
|---|---|
| `key_hmac` | Chave do balde, 32 bytes, sem estatística do planejador |
| `state` | Estado serializado pelo Bucket4j; nulo entre a criação da linha e a primeira gravação |
| `expires_at` | Instante, pelo `Clock` da aplicação, em que o balde volta cheio; a linha vencida equivale a um balde novo |

A tabela não tem tenant nem RLS, e só o `app_api` tem `SELECT`, `INSERT`, `UPDATE` e `DELETE` nela; `app_worker`, `app_seal` e `app_validator` não têm acesso. A limpeza em lote das linhas vencidas fica para um job do worker. O repositório (`api.internal.ratelimit.BucketStateRepository`) está na lista de exceções da regra de repositórios sem tenant do `ArchitectureTest`.

A chave do balde é o HMAC-SHA256, com a chave de `okei.api.rate-limit.bucket-key`, da classe do balde, de quem é limitado (o ambiente e o identificador da credencial, o endereço ou o `key_id` apresentado) e da política. O identificador da credencial e o IP nunca vão em claro para a tabela: o espaço de IPv4 é pequeno, e um SHA-256 sem chave se inverte por varredura.

A propriedade segue as regras do `HmacKeys`, as mesmas da chave do cursor (`docs/dev/paginacao.md`):

| Situação | Subida |
|---|---|
| Texto com menos de 32 bytes em UTF-8 | Recusada |
| Ausente ou em branco, fora do modo local | Recusada |
| Igual à chave do cursor (`okei.api.paging.cursor-key`) | Recusada, nomeando as duas propriedades |
| Ausente, no modo local | Sobe com uma chave nova de `SecureRandom` a cada subida, independente da do cursor |

O valor vem do gerenciador de segredos, é o mesmo em todas as instâncias do `api` do ambiente e é gerado com pelo menos 256 bits aleatórios, por exemplo 32 bytes aleatórios em base64url (43 caracteres). Nenhuma mensagem de recusa traz o valor. Não há rotação com identificador: trocar a chave zera os baldes, o que só afrouxa o limite por uma janela. O `scripts/dev-credentials.sh` não gera a chave, porque o modo local a gera na subida. Nenhuma chave do `HmacKeys` vem do keystore nem do KMS.

## Relógio

O tempo do balde vem de um `TimeMeter` do Bucket4j sobre o `Clock` injetado, nunca do relógio do banco nem do sistema. O estado guarda o instante do último reabastecimento segundo o relógio da instância que gravou; com duas instâncias de relógios diferentes, o balde se reabastece pelo mais adiantado. O desvio aceitável entre instâncias é o do alerta de relógio, 1 s.

## Papel

O limitador, como toda a `/v1`, existe só no papel `api` (`RateLimitConfiguration` com `@Profile("api")`), e o teto de corpo da `/v1` também (`RequestBodyLimitConfiguration`). Os papéis `worker`, `seal` e `validator` não registram a cadeia da `/v1/**`, não leem a chave do balde e respondem 404 na `/v1` pela cadeia padrão. No ambiente local, a `/v1` é servida com `--spring.profiles.active=local,api`.

## Propriedades

| Propriedade | Padrão | Efeito |
|---|---|---|
| `okei.api.rate-limit.bucket-key` | | Chave do HMAC do balde; obrigatória no papel `api` fora do modo local |
| `okei.api.rate-limit.store-timeout` | `200ms` | Prazo de cada requisição no limitador, contado da chegada, com a espera no grupo; vencido, decide o balde local |
| `okei.api.rate-limit.pool-size` | `4` | Conexões do pool do limitador e vagas do executor dele, por instância |
| `okei.api.rate-limit.pool-minimum-idle` | `2` | Conexões que o pool do limitador mantém sem uso, por instância; menor que 1 recusa a subida |
| `okei.api.rate-limit.lock-timeout` | `100ms` | `lock_timeout` da sessão das conexões do limitador |
| `okei.api.rate-limit.statement-timeout` | `150ms` | `statement_timeout` da sessão das conexões do limitador |
| `okei.ratelimit.trusted-proxies` | vazia | Faixas, em CIDR, dos proxies cujo `X-Forwarded-For` vale |
| `okei.ratelimit.ipv6-prefix` | `64` | Bits do IPv6 que identificam o balde, de 1 a 128; não muda o bloco, que é sempre o `/48` |
| `okei.ratelimit.prefix-bucket-factor` | `64` | Quantas vezes a cota da classe vale o balde de um bloco `/48`; de 1 a 1000, e fora disso recusa a subida |
| `okei.ratelimit.public-routes.<classe>.per-minute` | 30, 30, 20 e 5 | Requisições por minuto de um endereço na classe, e tamanho do balde; vezes o `prefix-bucket-factor`, até 60 bilhões, e acima disso recusa a subida |
| `okei.ratelimit.public-routes.<classe>.local-max-keys` | `100000` | Teto de chaves do mapa de baldes locais da classe, por instância |
| `okei.ratelimit.public-routes.<classe>.max-new-buckets-per-minute.ipv4` | `1000` | Linhas novas de endereços IPv4 que a instância cria por minuto na classe; menor que 1 recusa a subida |
| `okei.ratelimit.public-routes.<classe>.max-new-buckets-per-minute.ipv6` | `1000` | O mesmo, para as redes IPv6, em conta separada |
| `okei.ratelimit.public-routes.<classe>.prefix-bucket-max-keys` | `10000` | Teto de blocos `/48` do mapa da classe, por instância; menor que 1 recusa a subida |
| `okei.ratelimit.auth-failures.per-ip.per-minute` | `30` | Falhas de autenticação por minuto de um endereço; vezes o `prefix-bucket-factor`, até 60 bilhões, e acima disso recusa a subida |
| `okei.ratelimit.auth-failures.per-ip.local-max-keys` | `100000` | Teto de chaves do mapa de baldes locais da classe, por instância |
| `okei.ratelimit.auth-failures.per-ip.max-new-buckets-per-minute.ipv4` | `1000` | Linhas novas de endereços IPv4 que a instância cria por minuto na classe; menor que 1 recusa a subida |
| `okei.ratelimit.auth-failures.per-ip.max-new-buckets-per-minute.ipv6` | `1000` | O mesmo, para as redes IPv6, em conta separada |
| `okei.ratelimit.auth-failures.per-ip.prefix-bucket-max-keys` | `10000` | Teto de blocos `/48` do mapa da classe, por instância; menor que 1 recusa a subida |
| `okei.ratelimit.auth-failures.per-key-id.per-minute` | `30` | Falhas de autenticação por minuto de um `key_id` apresentado |
| `okei.ratelimit.auth-failures.per-key-id.local-max-keys` | `100000` | Teto de chaves do mapa de baldes locais da classe, por instância |
| `okei.ratelimit.auth-failures.per-key-id.max-buckets` | `100000` | Teto de baldes da classe na tabela, aproximado entre instâncias |
| `okei.ratelimit.auth-failures.per-key-id.max-new-buckets-per-minute` | `1000` | Linhas novas da classe que a instância cria por minuto; menor que 1 recusa a subida |
| `okei.api.rate-limit.local-max-keys` | `100000` | Teto de chaves do mapa de baldes locais das credenciais, por instância |

## Testes

| Teste | O que confere |
|---|---|
| `RateLimitPolicyTest` | Padrão de 600 por minuto e rajada de 100; recusa abaixo de 60, rajada menor que 1 e maior que o limite; a fonte-isca que devolve 10 vira o padrão e conta, sem rótulo. |
| `ClientIpResolverTest` | O endereço da conexão com qualquer cabeçalho; de um proxy confiável, a entrada mais à direita fora da lista, com porta e com colchetes; nada à esquerda dela conta; a entrada do cliente ilegível e mais de 10 proxies pulados valem a conexão e contam na métrica; cabeçalho repetido; IPv4 mapeado, IPv4 inteiro, prefixo de IPv6 padrão e configurado; faixa malformada recusada sem o valor. |
| `AddressRateLimitPropertiesTest` | Valores padrão de cada classe de rota pública e as propriedades que os mudam; teto de linhas novas menor que 1 recusado. |
| `PublicRouteLimitFilterTest` | Sobre as rotas do Spring MVC: o valor por minuto e o `Retry-After` de cada classe, um balde por classe e por endereço, o envio de arquivo; recurso estático, rota isenta, sem declaração, inexistente e com método errado não consomem. |
| `PublicRouteRateLimitRuleTest` | Rota pública sem a classe, isenta sem motivo ou com as duas anotações recusa o build. |
| `RateLimitForwardedForIT` | Pelo servidor real: 1.000 requisições com `X-Forwarded-For` forjado ficam num balde só; o do proxy confiável escolhe a entrada mais à direita; o cliente esgotado que escreve qualquer coisa à esquerda continua no seu balde; 200 endereços da mesma rede de 64 bits dividem o balde; o recurso estático não consome; a chave gravada não traz o endereço. |
| `RemoteAddressConfigTest` | Nenhuma válvula nem filtro de cabeçalho de proxy no servidor, também na plataforma em que o Spring Boot os ligaria. |
| `RateLimitDecisionTest` | O grupo decidido num comando (saldo em ordem de chegada, 429 para as outras), o balde local, o grupo cheio, `X-RateLimit-Reset` e `Retry-After` arredondados para cima, mínimo 1 e teto na janela completa, em toda classe e em toda origem do 429, e a chave do balde separada por ambiente. |
| `KeyCoalescerTest` | Um comando em voo por chave; o grupo decidido de uma vez, aprovando as primeiras; a 101ª do grupo recusada sem SQL; chaves diferentes sem espera; executor sem passar das vagas e o resto em `saturated`; 55P03 como `contended`; a vaga devolvida entre um grupo e outro, e passada adiante por quem vence o prazo; quem venceu o prazo fora do grupo; um `Error` no comando não prende a chave. |
| `LocalBucketsTest` | A chave sai no instante em que o balde enche e abre lugar para a nova; o saldo visto no global não devolve ficha gasta só no local; quem segurava um balde removido gasta do novo; o saldo negativo é pago com o tempo; a ficha reservada não serve a outro, a devolvida não vira ficha a mais, e o balde com reserva não sai do mapa; saldo antigo gravado com atraso ignorado; um minuto de falha e `ok` alternados dentro da política. |
| `RateLimitSignalsTest` | A lista fechada dos resultados das duas métricas, e só a classe e o resultado como rótulos. |
| `RateLimitDocsTest` | Este guia declara os tetos da tabela, o que é aproximado entre instâncias, quem apaga as linhas vencidas e os resultados da métrica. |
| `LimiterDataSourceTest` | O pool do limitador parado abre só o mínimo dele, e o mínimo menor que 1 é recusado; com o pool ocupado, a espera por conexão termina em 250 ms. |
| `RateLimitPoolConfigTest` | O pool do limitador que a aplicação monta segue o tamanho e o mínimo das propriedades. |
| `RateLimitStoreFailureTest` | Gerenciador que lança, que devolve a tabela ausente, que devolve 55P03, que demora mais que o prazo e que segura a única vaga: o balde local decide (100 passam, a 101ª recebe 429); sinal só para `unavailable` e `saturated`; com o mapa da classe no teto, a chave nova segue sem limite na credencial e na página de assinatura e divide o balde de transbordo no validador e nas falhas, e o mesmo vale para a chave de endereço recusada pelo teto de linhas novas; encher uma classe não muda a decisão da credencial; o balde local nasce do último saldo visto. |
| `BucketCeilingTest` | O teto de linhas de uma classe: a chave nova para nele, também com chamadas simultâneas, e a conhecida segue; uma contagem por segundo; linhas vencidas saem no teto; contagem que falha vale como teto cheio; com uma, duas e três instâncias e a contagem quase vencida, o excesso é de um teto por minuto para cada instância além de uma. |
| `NewKeyRateCeilingTest` | O teto de linhas novas por minuto: a chave nova para nele, também com chamadas simultâneas; a conhecida passa e não conta; o lugar volta 60 segundos depois da criação, e a virada do minuto do relógio não o devolve. |
| `AuthFailureLimiterTest` | A 31ª falha do endereço e a do `key_id`; toda falha conta nos dois baldes; a maior espera; sem `key_id`, só o endereço; o balde de transbordo. |
| `ApiKeyAuthenticationFilterTest` | O 429 no lugar do 401 só depois da autenticação, com `Retry-After`; a credencial correta não consulta os baldes das falhas. |
| `AuthFailureThrottleIT` | Pela cadeia real: a 31ª falha do endereço e a do `key_id`, a mesma resposta para o que existe e o que não existe, todo tipo de falha conta e a credencial correta segue até o limite dela. |
| `AuthFailureCeilingIT` | Com o teto em 5: `key_id` inventados não passam dele e dividem o transbordo; quem já tinha balde fica no seu; as linhas vencidas abrem lugar. |
| `AddressLimiterTest` | Sem lugar para linha nova numa família de endereço, o endereço novo da outra tem o próprio balde, em toda classe por endereço. |
| `PrefixBucketTest` | Com os limitadores da configuração de produção e o teto baixado: as redes de um `/48`, com linha ou sem linha, dividem 64 vezes a cota da classe em cada minuto, também com o banco fora do ar e com o mapa local cheio; a recusa de um balde não gasta a ficha do outro, e a do bloco não chega ao banco; a rede sem linha tem a cota da classe; com os dois vazios, vale a maior espera, sem somar o que a rede gastou com o banco fora do ar; blocos vizinhos e classes diferentes têm baldes diferentes; o IPv4 acima da cota recebe 429 do próprio balde; o bloco não segue o `ipv6-prefix`. |
| `PrefixBucketRaceTest` | Os dois baldes com 16 linhas de execução: o bloco aprova exatamente a cota, as recusas da rede devolvem a ficha dele, e a rede que ele recusa não chega ao banco; a rede sem linha aprova exatamente a cota da classe. |
| `PrefixBucketReservationTest` | Com o banco sem responder no prazo, só a requisição que passa gasta a ficha do bloco; com uma exceção, a ficha volta. |
| `PrefixNetworksTest` | A contagem de redes por bloco: cada nível perto do número de redes, uma vez por minuto, com teto de blocos. |
| `PrefixBucketCeilingTest` | O mapa de blocos: um lugar por bloco, o teto que não passa, o balde da rede com linha para o bloco sem lugar, a rede sem linha com cada mapa cheio, com os dois e com nenhum, a recusa de um balde que não gasta o outro nem o transbordo, a rede com linha sem lugar no mapa local e com o banco fora do ar, a saída do bloco que encheu, um mapa por classe; teto, fator e produto do fator pela classe fora do limite recusam a subida sem mostrar o valor. |
| `PrefixBucketMemoryTest` | A memória de um mapa cheio com o teto padrão e com a contagem de redes, entre 1 e 4 MiB. |
| `PrefixBucketMetricsTest` | As decisões do bloco contadas uma vez cada, só com a classe e o resultado, os níveis da contagem de redes, e nenhum log, métrica ou texto de objeto com o endereço ou o bloco. |
| `PrefixBucketAttackIT` | Pelo servidor real e com o banco, mais de 1.100 redes de um `/48` em cada classe, com o fator padrão: o bloco recebe 429; a rede nova de outro bloco recebe a cota da classe e depois 429 com a espera de uma ficha; 300 endereços IPv4 novos, quem já tinha linha em outro bloco e a credencial correta são atendidos; um IPv4 acima da cota recebe 429 do próprio balde; o ataque a uma classe não fecha as outras; nenhuma linha de log nem resposta traz o endereço. |
| `PrefixBucketAggregateIT` | Com o fator padrão, 100 redes com linha num `/48` assinam, somadas, 1.920 vezes por minuto, e não 3.000, em dois minutos seguidos. |
| `PrefixBucketCarrierIT` | 300 aparelhos de um mesmo `/48`, uma rede cada, passam, e o bloco só recusa depois da cota dele, também com um ataque vindo do bloco vizinho, e não tiram nada dele. |
| `PrefixBucketRolesIT` | No papel `api`, só as cinco classes por endereço usam o balde do bloco, e o health segue UP. |
| `ProfilesHealthTest` | O limitador e os mapas dele existem só no papel `api`, e os quatro papéis sobem com o health UP. |
| `NewKeyRateCeilingIT` | Com o teto em 5 no IPv6 e em 4 no IPv4: centenas de redes de 64 bits criam 5 linhas por classe; em IPv4, assinar segue sem limite acima do teto, e o validador e as falhas dividem o transbordo; com o IPv6 esgotado, o IPv4 novo tem o seu balde em assinar, no validador e nas falhas, e o contrário também; `key_id` inventados criam 7 linhas, o teto deles no teste, e dividem o da tabela; duas instâncias com a contagem velha passam do teto da tabela por 5; quem já tem linha fica no seu balde; a credencial correta passa; o lugar volta um minuto depois. |
| `RateLimitKeyConfigTest` | No papel `api` fora do modo local, sem a chave, com 31 bytes ou igual à do cursor a aplicação não sobe e a mensagem não traz valor; com 32 bytes e diferente, sobe; no modo local, as duas chaves geradas são diferentes; o tempo máximo padrão é 200 ms. |
| `HmacKeysTest` | Lista literal de `HmacKeys.PROPERTIES`; propriedade fora da lista recusada; fora do modo local, sem a chave, recusa em qualquer perfil; chaves iguais recusadas. |
| `ApiRoleRegistrationTest` | Nos quatro papéis: a cadeia da `/v1/**`, o filtro de chave, o limitador, o teto de corpo, a conta-alvo, a paginação e as rotas da `/v1` só no `api`; nos outros, 404 no modelo de erro, também para um `POST` acima de 256 KiB, e nenhuma chave de HMAC. |
| `RateLimitIT` | Pela cadeia real, com o relógio simulado: 100 passam e a 101ª recebe 429; uma ficha em 100 ms; cheio em 10 s; consumo em 4xx, 5xx e transação desfeita; 404 de conta-alvo, 403 de conta desativada e 422 de `account_id` consomem e levam os cabeçalhos; com o balde esgotado, 429 sem consultar a conta-alvo; o 429 não consome; isolamento entre credenciais e ambientes; troca de endereço e de `X-Forwarded-For` sem efeito; sem privilégio na tabela, o balde local decide. |
| `RateLimitStoreIT` | Linha só com o resumo de 32 bytes, o estado e o vencimento pelo relógio; os outros papéis não leem a tabela; linha travada e tabela ausente decididas pelo balde local, com o último saldo visto; 50 requisições simultâneas com uma conexão no pool do negócio terminam no prazo de produção. |
| `RateLimitConcurrencyIT` | Com o prazo de produção e o banco atrasado pelo teste, uma credencial tem no máximo (K + 1) × 100 aprovadas, com uma e com duas instâncias, sem 500 e com `Retry-After` em todo 429; depois de uma pausa do banco, a rodada aprova até a rajada e nunca zero; tabela renomeada e privilégio retirado decididos pelo balde local, com o sinal; com o teto local de 5 chaves ocupado por credenciais já cheias, a sexta tem o seu balde. Com prazo folgado, 200 simultâneas dão exatamente 100 aprovadas, numa instância e divididas entre duas; com a linha travada, o balde local decide, nenhuma conexão do limitador passa do `lock_timeout` com folga, nenhuma conexão do negócio espera a linha e o executor fica em 4 threads; a vítima de outra credencial é decidida pelo balde global; a 101ª do grupo recebe 429 na hora; cinco travas com um `ok` entre elas gastam a rajada local uma vez só. |
| `RateLimitIdempotencyIT` | O `POST` com `Idempotency-Key` limitado não chama o serviço, não grava registro, não pega trava, não abre contexto de tenant e não manda comando ao pool do negócio. |
| `RateLimitLogScanIT` | Em 200, 401, 404, 422, 429 (da credencial, das falhas e da rota pública), 500 e com o armazenamento fora do ar, nenhuma linha de log nem resposta traz a credencial, o segredo, o canário, o `key_id` inventado, o endereço do cliente ou a chave do balde; métricas só com os rótulos do balde e do resultado. |

O teste que confere o saldo exato roda com prazo folgado, porque com o de produção (200 ms) a máquina cheia leva a decisão ao balde local. Cada classe declara o valor e o motivo. Com o prazo de produção, os testes conferem só o que vale com qualquer carga.
