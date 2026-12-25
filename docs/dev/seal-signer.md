# Processo seal-signer

O `seal-signer` guarda a chave do certificado de selo e assina digests para o papel `seal`. Ele roda separado do `okei-platform`, um processo por ambiente de tenant (`production` e `sandbox`), porque o `seal` abre PDF de terceiros e não pode ter a chave na memória. O código está em `okei-seal-signer`, e o contrato entre os dois lados, em `okei-signer-protocol`.

Hoje o processo só sobe no modo local. Os adaptadores de KMS e de registro que usam o provedor ainda não existem, e fora do modo local a subida é recusada com o nome da propriedade que falta.

## Pedido e resposta

Cada conexão leva um pedido, sempre de 67 bytes. Os números são big-endian.

| Posição | Bytes | Campo | Valores aceitos |
|---|---|---|---|
| 0 | 1 | Versão | `1` |
| 1 | 1 | Algoritmo | `1`: RSA PKCS#1 v1.5 com SHA-256 |
| 2 | 1 | Ambiente | `0`: `sandbox`; `1`: `production` |
| 3 | 16 | `document_id` | UUID |
| 19 | 16 | `job_id` | UUID |
| 35 | 32 | Digest | SHA-256 |

O servidor lê no máximo 68 bytes. O último serve só para recusar o pedido maior: depois dos 67, ele espera 50 ms por mais um byte. O que chegar depois disso não é lido.

A resposta começa com um byte de resultado:

| Resultado | Significado | O que vem depois |
|---|---|---|
| `1` | Assinado | Tamanho da assinatura em 2 bytes, de 1 a 1024, e a assinatura |
| `2` | Pedido recusado: tamanho, versão, algoritmo ou ambiente | Nada |
| `3` | Indisponível: o registro ou a assinatura falhou; o pedido pode ser refeito | Nada |

Conexão recusada no TLS, fora do prazo ou acima do limite de conexões termina sem resposta.

## O que atravessa a fronteira

Passam o pedido e a resposta das tabelas acima, e mais nada.

## O que nunca atravessa

- PDF ou qualquer parte dele. O contrato não tem campo para isso, e o processo não tem parser de PDF no classpath.
- Nome de documento ou de pessoa e qualquer outro dado pessoal.
- Identificador de tenant.
- A chave de selo, o PKCS#12 e a senha dele.
- Texto livre, mensagem de exceção ou eco do pedido na resposta.

## Autenticação dos dois lados

O canal é TLS 1.2 ou 1.3 com certificado de cliente. Cada ambiente tem a própria AC do canal, que não tem relação com a cadeia do certificado de selo.

| Lado | SAN URI do certificado |
|---|---|
| Cliente | `urn:okei:role:seal:{ambiente}` |
| Servidor | `urn:okei:role:seal-signer:{ambiente}` |

O servidor aceita só o cliente com cadeia válida até a AC do canal do ambiente dele e com esse SAN URI, exato e único. O nome do titular não é lido. São recusados, por exemplo, o `worker`, a `api`, o `validator` e o `seal` do outro ambiente.

O certificado do cliente precisa ter chave RSA de pelo menos 2048 bits, e nenhum certificado da cadeia dele pode ser assinado com SHA-1. A validade da AC do canal é conferida na subida: vencida ou ainda não válida, o processo não sobe.

O campo de ambiente do pedido é a segunda conferência: um pedido `sandbox` que chega à instância `production` é recusado antes do registro e da assinatura, e o inverso também.

Não há retomada de sessão. O certificado é conferido em toda conexão, na hora do relógio do processo, sem consulta de revogação.

## Quem pode ocupar o processo

A rede só abre a porta do `seal-signer` para o `seal`. Essa regra é a primeira barreira e fica fora deste código. As que seguem valem para quando ela falhar.

Uma conexão começa numa vaga de handshake e só passa para uma vaga de pedido depois que o certificado do cliente é aceito. Conexões mudas ou recusadas nunca tomam as vagas de pedido.

As vagas de handshake são 32 no total. Oito delas ficam reservadas aos blocos de endereço do `seal`, em `okei.signer.seal-networks`. Cada endereço de origem ocupa no máximo 4 vagas, ou 8 se estiver nesses blocos. Em IPv6 o limite é de cada `/64`, porque uma máquina sozinha costuma ter o `/64` inteiro. O endereço decide só a vaga. Quem é atendido continua sendo decidido pelo certificado.

Uma instância do `seal` pede uma assinatura por vez, então implante no máximo 8 instâncias do `seal` por endereço de saída, ou por `/64` em IPv6. As que saem pelo mesmo NAT contam juntas. Com mais do que isso, parte dos handshakes é recusada sem ataque nenhum.

Fora de `local` e `test`, a subida é recusada sem os blocos. O tamanho deles tem limite em todo ambiente, para que a reserva não acabe valendo para qualquer origem: cada bloco vai no máximo a `/16` em IPv4 e `/48` em IPv6, e a soma de cada família não passa de quatro blocos desse tamanho. Blocos repetidos ou dentro de outro contam uma vez. Um IPv4 mapeado em IPv6 (`::ffff:10.20.0.0/112`) é lido como o IPv4 (`10.20.0.0/16`).

O teste desse limite mantém por 60 s conexões mudas de 10 endereços, cada um no limite dele, e exige que pelo menos 99% dos pedidos do `seal` sejam atendidos. Os endereços de origem do teste são fictícios.

As conexões recusadas antes da autenticação saem no log agregadas, só com a contagem e sem o endereço: no máximo uma linha por motivo a cada 60 s, e na parada o que faltava contar. Os mesmos motivos têm um contador no JMX, em `io.github.okeimind.sealing.signer:type=RefusedHandshakes`. Nada ainda leva esses contadores para fora do processo.

| Motivo | O que aconteceu |
|---|---|
| `TLS_REFUSED` | Certificado, identidade ou versão do TLS |
| `HANDSHAKE_TIMEOUT` | Prazo do handshake esgotado |
| `HANDSHAKE_LIMIT` | Sem vaga de handshake para a origem |
| `ADDRESS_LIMIT` | O endereço, ou o `/64` em IPv6, já estava no limite dele |
| `CONNECTION_LOST` | A conexão caiu durante o handshake |
| `NOT_ATTENDED` | O processo não conseguiu atender, por exemplo por falta de threads |

## Onde a chave fica

Em repouso, a chave fica num pacote cifrado. O PKCS#12 e a senha vão juntos, com AES-256-GCM e uma chave de dados nova por pacote, e a chave de dados vai embrulhada pelo KMS:

```
versão (1) | tamanho da chave embrulhada (2) | chave embrulhada | nonce (12) | cifrado | tag (16)
```

Os dados adicionais do GCM são o ambiente e o serial do certificado, como `production:0a1b2c`. Eles não estão no pacote: vêm da configuração, então um pacote de outro ambiente ou de outro certificado não abre.

O pacote é aberto uma vez, na subida, por quem tem acesso à chave do KMS que embrulha a chave de dados. Depois da abertura, os arrays com a chave de dados, o PKCS#12 e a senha são zerados e só a chave privada continua na memória. Se o KMS cair depois da subida, as assinaturas continuam; se cair antes, o processo não sobe.

A chave não é gravada em disco nem em log. O `KeyCustodyScanIT` procura a chave, o PKCS#12, a senha e a chave de dados nos arquivos e nas saídas do processo. As cópias que a biblioteca de criptografia do JDK faz por dentro não são zeradas por este código; elas ficam na memória do processo, como a chave privada. Impedir dump de memória e depurador conectado cabe a quem implanta.

## Ordem de cada pedido

1. Conferir o canal, o tamanho e os campos do pedido.
2. Registrar o pedido.
3. Assinar e responder.

Se o registro falhar ou passar do prazo, não há assinatura. Se a assinatura falhar depois do registro, o objeto fica. Um registro sem assinatura correspondente é, portanto, possível.

Refazer um pedido é normal, por exemplo quando o `seal` cai antes de guardar a resposta. Cada pedido tem o próprio objeto, e o segundo também é assinado.

Num SIGTERM, o processo para de aceitar conexões, espera até 5 s pelos pedidos em curso e termina. As assinaturas feitas nessa espera e o evento `signer_stopped` ainda saem no log do processo.

## Objeto do registro

A chave do objeto é `signer/{ambiente}/{AAAA-MM-DD}/{id}`, com a data em UTC e um UUIDv7 gerado pelo processo. A gravação só cria: uma chave que já existe é recusada.

O conteúdo é JSON canônico (RFC 8785), só com campos de texto:

| Campo | Conteúdo |
|---|---|
| `algorithm` | `RSA_PKCS1_SHA256` |
| `certificate_serial` | Serial do certificado de selo, em hexadecimal |
| `certificate_sha256` | SHA-256 do certificado de selo |
| `digest` | Digest recebido, em hexadecimal |
| `document_id`, `job_id` | Ids enviados pelo `seal` |
| `environment` | Ambiente da instância |
| `received_at` | Hora do pedido em UTC |
| `request_id` | O mesmo id da chave do objeto |
| `version` | `1` |

O `document_id` e o `job_id` são gravados como vieram e não decidem nada. Quem controla o `seal` consegue pedir a assinatura de um digest qualquer; o registro existe para que esse uso possa ser encontrado depois.

## Certificado de teste e de produção

A cadeia do certificado de selo precisa chegar a uma âncora da lista do ambiente. Além disso, todo certificado das ACs de teste leva uma extensão não crítica com o OID `2.25.129685407192893312866876761888538411758` e a origem em `UTF8String`. A origem aceita depende do `okei.environment`:

| `okei.environment` | Instância `production` | Instância `sandbox` |
|---|---|---|
| `local`, `test` | `okei-devtools` | `okei-devtools` |
| `integration` | `okei-integration` | `okei-integration` |
| Outro | Nenhum certificado com a extensão | `okei-sandbox` |

A conferência vale para todos os certificados da cadeia, inclusive a âncora, mesmo que ela esteja na lista. Onde a tabela pede uma origem, certificado sem a extensão, com valor malformado ou com outra origem é recusado.

Quando uma âncora é renovada, a vencida pode ficar na lista ao lado da nova. O processo sobe se algum caminho até uma âncora da lista cumprir tudo, e o resultado é o mesmo a cada subida.

A subida também é recusada quando a lista do ambiente está vazia ou quando as duas listas têm uma âncora com a mesma chave pública. Fora de `local`, `test` e `integration`, as duas listas são obrigatórias.

Quais âncoras valem em produção é uma decisão externa ao código. O repositório não traz nenhuma, nem certificado ou PKCS#12: os testes geram os deles a cada execução.

O certificado de selo também precisa cumprir estes requisitos, na montagem do pacote e na subida:

| Requisito | Instância `production` | `sandbox` e `integration` |
|---|---|---|
| Certificado de selo com chave RSA | Sim | Sim |
| Nenhuma chave RSA abaixo da âncora com menos de 2048 bits | Sim | Sim |
| Nenhum certificado abaixo da âncora assinado com SHA-1 | Sim | Sim |
| `keyUsage` presente, com `digitalSignature` | Sim | Sim |
| O certificado de selo não é uma AC | Sim | Não |
| Âncora e certificados dentro da validade | Sim | Só os certificados abaixo da âncora, e só na subida |

Uma AC intermediária pode ter chave de curva; o certificado de selo não, porque o processo só assina com RSA. A lista segue o perfil de selo eletrônico do DOC-ICP-04, versão 8.3, Anexo I, item 2. O `nonRepudiation` é permitido e não é exigido. A montagem do pacote não conhece a âncora do ambiente e usa a raiz que estiver no PKCS#12.

Os certificados aceitos e recusados estão numa tabela só, em `SealCertificateCases`, no `okei-devtools`. Quem mais precisar conferir o certificado de selo usa a mesma tabela no teste.

A validade do certificado de selo é conferida na subida. Um processo que já está no ar não a confere de novo.

## Configuração

Cada propriedade é lida da propriedade do sistema e, na falta dela, da variável de ambiente em maiúsculas com `_` no lugar de `.` e `-` (`OKEI_SIGNER_PORT`).

| Propriedade | Conteúdo |
|---|---|
| `okei.environment` | Onde o processo roda. Obrigatória |
| `okei.signer.profiles` | Perfis, separados por vírgula ou espaço |
| `okei.signer.environment` | `production` ou `sandbox` |
| `okei.signer.bind-address`, `okei.signer.port` | Endereço IP (padrão `127.0.0.1`) e porta |
| `okei.signer.seal-networks` | Blocos de endereço do `seal`, como `10.20.0.0/24`, separados por vírgula ou espaço |
| `okei.signer.pfx-package-file`, `okei.signer.certificate-serial` | Pacote do PFX e serial do certificado, em hexadecimal minúsculo |
| `okei.signer.channel.key-store-file`, `okei.signer.channel.key-store-password-file` | PKCS#12 do servidor no canal e arquivo com a senha dele |
| `okei.signer.channel.ca-file` | A AC do canal, um certificado em PEM |
| `okei.signer.anchors.production-file`, `okei.signer.anchors.sandbox-file` | Âncoras aceitas de cada ambiente, em PEM |
| `okei.signer.kms.adapter`, `okei.signer.log.adapter` | `local`, o único valor que existe |
| `okei.signer.kms.local.master-key-file` | Chave mestra local de 32 bytes, em `.okei-local/signer-kms/master.key`, só do dono |
| `okei.signer.log.local.directory` | Diretório do registro local |

O modo local exige as duas coisas juntas: perfil `local` ou `test` e `okei.environment` `local` ou `test`. Uma sem a outra recusa a subida, e os adaptadores locais só funcionam nesse modo. A chave mestra local é separada da do keystore. Ainda não há comando que crie a chave mestra e o pacote de desenvolvimento.

Estes valores têm teto, conferido na subida fora do modo local:

| Propriedade | Padrão | Teto |
|---|---|---|
| `okei.signer.handshake-timeout-ms` | 2000 | 5000 |
| `okei.signer.max-handshakes` | 32 | 256 |
| `okei.signer.max-handshakes-per-address` | 4 | 32 |
| `okei.signer.max-handshakes-per-seal-address` | 8 | 32 |
| `okei.signer.reserved-handshakes` | 8 | 64 |
| `okei.signer.read-timeout-ms` | 5000 | 30000 |
| `okei.signer.log-timeout-ms` | 5000 | 30000 |
| `okei.signer.max-connections` | 16 | 256 |

A reserva precisa ser menor que o total, e o limite por endereço do `seal` não pode passar da reserva. Fora disso a subida é recusada.

O handshake e a leitura do pedido têm prazos separados. Mandar um byte de cada vez não renova nenhum dos dois.

Esses limites decidem quantas threads o processo pede ao sistema. Com os padrões, são até 64 além das que ele já usa parado: 32 dos handshakes, 16 das conexões autenticadas e 16 da gravação do registro. Num contêiner Linux com a JRE 25, ele usava 15 threads parado. O limite de threads ou de processos de onde ele roda precisa cobrir a soma.

Cada conexão também ocupa um descritor de arquivo, e o adaptador local do registro abre mais um por gravação. Com os padrões, são até 64 além dos que o processo já usa parado: 32 dos handshakes, 16 das conexões autenticadas e 16 das gravações.

Quando o sistema nega uma thread ou um descritor, a conexão é fechada sem resposta e o processo segue atendendo.

Antes de abrir a porta, a subida faz um ensaio: um servidor igual ao de verdade assina para si mesmo em loopback, com chave, certificados e registro descartáveis. A chave de selo e o registro do ambiente não são usados. O ensaio carrega as classes do caminho inteiro, porque a JVM não tenta de novo uma carga que falhou por falta de descritores. No fim, o servidor do ensaio é fechado, e a subida é recusada se ele perdeu uma classe, mesmo durante o fechamento, ou se não terminou em 5 s.

O processo sai com código 1, para que a política de reinício o suba de novo, em três casos: a subida foi recusada, ele deixou de aceitar conexões sem ter sido parado (`accept_loop_ended` no log) ou uma classe não carregou durante o atendimento (`class_loading_failed`).

As mensagens de recusa nomeiam a propriedade e nunca trazem o valor.

## O que a simulação local não prova

- Que só a identidade do `seal-signer` consegue decifrar a chave de dados. No KMS local, quem lê o arquivo da chave mestra decifra.
- Que só o `seal-signer` escreve no prefixo `signer/`, e que o objeto não pode ser apagado. O adaptador local grava num diretório comum e recusa a segunda escrita na mesma chave, só isso.

As duas dependem das permissões do provedor e precisam de teste próprio lá.

## Testes

```bash
./mvnw -B -pl okei-signer-protocol,okei-seal-signer -am verify \
  -Dit.test='SealSignerServerIT,SealSignerMtlsIT,SignatureLogIT,KeyCustodyScanIT,SealSignerAnchorIT,SignerStopLogIT,SignerAcceptLoopIT,SignerHandshakeBudgetIT' \
  -Dfailsafe.failIfNoSpecifiedTests=false
```

Nenhum deles precisa de Docker. O servidor sobe em loopback, com material gerado na hora.

| Teste | O que confere |
|---|---|
| `SealSignerServerIT` | Pedidos fora do contrato, prazo, limite de conexões autenticadas e thread de plataforma |
| `SealSignerMtlsIT` | Certificados de cliente aceitos e recusados e versões do TLS |
| `SignatureLogIT` | Registro antes da assinatura, falha, prazo e repetição |
| `SealSignerAnchorIT` | Âncoras e a tabela de origem das ACs de teste |
| `KeyCustodyScanIT` | Varredura de arquivos e saídas do processo |
| `SignerStopLogIT` | Parada do processo real: código de saída e o que fica no log |
| `SignerAcceptLoopIT` | Falhas de atendimento que não param o processo, falta de descritores antes do primeiro pedido e a saída quando ele não tem mais como atender |
| `SignerHandshakeBudgetIT` | Vagas e prazo do handshake, e o `seal` atendido durante um ataque de 60 s |
