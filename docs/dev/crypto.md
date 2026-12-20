# HMAC da trilha e cifra de campo e de imagem

Este guia descreve os três serviços do pacote `privacy.crypto` que protegem o dado pessoal do signatário com as subchaves dele: `TrailHmac` (HMAC dos campos pessoais da trilha), `FieldCrypto` (cifra de campo no banco principal) e `ImageCrypto` (cifra das imagens de evidência antes do upload). A chave do signatário, o keystore e a destruição estão em `docs/dev/keystore.md`.

## Serviços, perfis e subchaves

Os três serviços existem só nos perfis `api`, `worker` e `seal`, sobre o `KeyService`. No perfil `validator` não há bean, e a regra transitiva do `ArchitectureTest` recusa qualquer caminho do `validator` até a `privacy`.

O pacote `privacy.crypto` é subpacote público da `privacy` na regra de fronteira do `ArchitectureTest` (só o pacote exato). Outro módulo usa `TrailHmac`, `FieldCrypto` e `ImageCrypto` injetados como beans montados pela `privacy`, os vínculos `FieldBinding` e `ImageBinding` e as exceções. `Aad`, `CiphertextV1`, `Purpose`, `StrictUtf8` e `SubkeyLease` ficam fechados no pacote. A regra "chave só na `privacy`" recusa, fora da `privacy`, depender de `SignerSubkeys`, `GeneratedDataKey`, `KmsPort` ou de `privacy.internal`, chamar `KeyService.subkeys` e construir os três serviços. `KeyService.create` continua livre, porque a criação do signatário cria a chave.

Cada serviço usa uma subchave, derivada da chave do signatário por HKDF-SHA256 com o rótulo como `info`:

| Serviço | Subchave | Uso na AAD |
|---|---|---|
| `TrailHmac` | `trail-hmac-v1` | sem AAD |
| `FieldCrypto` | `field-enc-v1` | `0x01` |
| `ImageCrypto` | `image-enc-v1` | `0x02` |

A subchave vem só do `KeyService`. A cada operação o serviço pede as subchaves, fica com a do uso, zera as outras na hora e zera a do uso quando a operação termina, com sucesso ou com falha. Não existe cache de subchave: o único cache é o da chave no `KeyService`, com validade de 60 s. Nenhum método público do pacote recebe ou devolve chave, subchave ou `byte[]` de chave; os únicos `byte[]` das assinaturas públicas são o texto cifrado e a imagem. O pacote chega às chaves só pela interface pública do `KeyService`, nunca pelo repositório do keystore nem pela `KmsPort` (`CryptoBoundaryTest`).

## HMAC da trilha

`hmac(key_ref, valor)` devolve o HMAC-SHA256 dos bytes UTF-8 do valor com a subchave `trail-hmac-v1`, em hexadecimal minúsculo de 64 caracteres. O primitivo é o `Mac` do JCE, conferido com os casos 1 a 4 da RFC 4231. O mesmo valor dá HMACs diferentes para dois signatários, da mesma conta ou de contas e ambientes diferentes, e quem tem o banco sem a chave do signatário não acha o valor por dicionário de CPF, e-mail ou telefone.

O serviço não normaliza: maiúscula, espaço, acento e a forma de composição do acento mudam o HMAC. Texto com UTF-16 malformado (surrogate sem par) é recusado com `CryptoInputRejectedException` (`INVALID_TEXT`) antes de buscar a chave: a conversão comum do Java troca o surrogate por `?`, e `ana\uD800` e `ana?` dariam o mesmo HMAC. A cifra de campo recusa o mesmo texto. A normalização de cada campo (e-mail em minúsculas, telefone em formato único, data em ISO-8601) é de quem chama e fica definida no catálogo de eventos da trilha.

`matches(key_ref, valor, recebido)` recalcula e compara em tempo constante, com `MessageDigest.isEqual`. O recebido fora do formato (64 caracteres `[0-9a-f]`) não confere. Entrada nula é recusada com `NullPointerException`.

## Formato v1 do texto cifrado

Campo e imagem usam o mesmo formato:

```
0x01 || nonce (12) || cifrado || tag (16)
```

A versão `0x01` é AES-256-GCM com nonce de 96 bits tirado do `SecureRandom` a cada operação e tag de 128 bits. O texto cifrado tem 29 bytes a mais que o texto claro, e a cifra não é determinística: o mesmo valor com a mesma chave dá outro texto cifrado a cada vez. Cada operação cria o próprio `Cipher` e o próprio `Mac`, porque as instâncias do JCE não são seguras entre threads.

O byte de versão existe porque o texto cifrado de campo fica anos numa tabela de negócio. Versão nova vem com outro byte e outro rótulo de HKDF, e a leitura da anterior continua até tudo ser cifrado de novo.

## AAD v1

A AAD é montada na hora e nunca gravada:

| Parte | Bytes |
|---|---|
| versão (`0x01`) | 1 |
| uso (`0x01` campo, `0x02` imagem) | 1 |
| ambiente (`0x01` `production`, `0x02` `sandbox`, o mesmo byte do embrulho da chave) | 1 |
| `organization_id` | 16 |
| `account_id` | 16 |
| `key_ref` | 16 |
| id da linha | 16 |
| tamanho do nome da tabela | 1 |
| tabela | 1 a 63 |
| tamanho do nome da coluna | 1 |
| coluna | 1 a 63 |

Os UUIDs entram com os 16 bytes na ordem do UUID. O tamanho na frente de cada nome tira a ambiguidade da concatenação (`signer` e `phone_enc` não equivalem a `signerphone` e `_enc`).

O vínculo de campo é o `FieldBinding`: ambiente, `organization_id`, `account_id`, `key_ref`, tabela, coluna e id da linha. A finalidade do campo é o par tabela e coluna, com os nomes físicos do banco, em ASCII `[a-z0-9_]`, de 1 a 63 bytes. Nome vazio, acima de 63 bytes ou com caractere fora do conjunto é recusado na criação do vínculo, antes de cifrar e de decifrar, com `InvalidBindingException` (parte e problema, sem o nome). O id da linha é o UUIDv7 que a aplicação gera antes do `INSERT`.

O `toString` dos dois vínculos mostra só a tabela e a coluna (`FieldBinding[signer.phone_enc]`): um log do vínculo não junta o `key_ref` ao nome do campo.

O serviço não confere o vínculo contra o dono da chave: o `KeyService` busca a chave só pelo `key_ref`, e a conta e o ambiente do vínculo não são comparados com os da linha do keystore. A AAD impede abrir o texto de outro tenant, mas um `key_ref` errado em quem chama prende o dado à chave de outro signatário, e a destruição da chave certa não o apaga. Quem chama lê o `key_ref` da mesma linha que grava.

O vínculo de imagem é o `ImageBinding`: ambiente, `organization_id`, `account_id`, `key_ref` e o id da evidência. Na AAD, a tabela é `evidence`, a coluna é `storage_key`, que aponta o objeto, e o uso é `0x02`.

O texto cifrado posto em outra coluna, linha, tabela, conta, organização ou ambiente, com o `key_ref` de outro signatário, ou aberto como imagem sendo campo (e o inverso) não abre.

Custo: renomear uma coluna cifrada, ou a tabela dela, muda a AAD. A migração que renomeia precisa cifrar de novo todos os valores da coluna, na mesma migração.

## Limites

| Serviço | Limite do texto claro | Propriedade |
|---|---|---|
| `FieldCrypto` | 64 KiB em UTF-8 | `okei.crypto.field.max-size` |
| `ImageCrypto` | 20 MiB | `okei.crypto.image.max-size` |

As propriedades aceitam tamanho do Spring (`64KB`, `20MB`), de 1 byte a 1 GiB, inclusive (`1GB` sobe; `1073741825B` não). Valor acima do limite, imagem vazia e texto com surrogate sem par saem com `CryptoInputRejectedException` antes de buscar a chave e de alocar o buffer de saída. O limite vale só para cifrar: baixar o limite depois não impede ler o que já foi gravado.

`ImageCrypto` recebe e devolve `byte[]`, com o arquivo inteiro em memória. O limite protege a memória da instância. Se o upload precisar de partes, a mudança fica com o fluxo do upload.

## Falhas

| Exceção | Quando |
|---|---|
| `CiphertextAuthenticationException` | bit trocado no nonce, no cifrado ou na tag; texto truncado em qualquer tamanho, estendido ou vazio; nonce de outro texto; outra chave ou outro vínculo |
| `CiphertextFormatException` | primeiro byte diferente de `0x01`, inclusive `0x00` e `0xFF`; um bit trocado no byte de versão cai aqui |
| `InvalidBindingException` | tabela ou coluna fora da regra do vínculo |
| `CryptoInputRejectedException` | acima do limite, imagem vazia, texto com surrogate sem par (no HMAC e na cifra de campo) |
| `SignerKeyUnavailableException` | chave destruída ou ausente (`DESTROYED_OR_ABSENT`), ou linha do keystore que não desembrulha, copiada para outro `key_ref`, conta ou ambiente (`DOES_NOT_UNWRAP`) |

Todas estendem `CryptoException`. A mensagem é fixa: nunca traz o valor em claro, o texto cifrado, o HMAC, a chave nem o `key_ref`, e a causa do JCE não é anexada. Nenhum byte de texto claro é devolvido numa falha. Os serviços não registram log nem métrica; quem chama registra no máximo o motivo da falha e a finalidade (tabela e coluna), nunca o valor, o HMAC nem o `key_ref` junto do nome do campo.

`KeystoreAccessException`, a falha do JDBC no keystore, passa sem troca: é falha de infraestrutura, e a operação pode ser repetida.

## Chave destruída

Depois da destruição da chave, `hmac`, `matches`, `encrypt` e `decrypt` saem com `SignerKeyUnavailableException`, sem resultado parcial. Na instância que destruiu, a falha é imediata. Outra instância que tinha a chave em cache ainda serve por até 60 s, contados da gravação no cache dela, e para em 60 s. Nada mais guarda a subchave.

Com o banco principal, o keystore inteiro e o KMS, quem calcula o HMAC de cada valor de um espaço pequeno (10 mil telefones, CPFs ou datas de nascimento) com cada chave que ainda desembrulha acha o valor verdadeiro antes da destruição e não acha nenhum depois (`BruteForceIT`). A janela em que a chave destruída ainda pode ser reconstruída a partir das cópias do keystore é a de `docs/dev/keystore.md`.

## Estatísticas do planejador

As colunas que guardam o texto cifrado ou o HMAC entram na regra de estatísticas de `docs/dev/tenant-isolation.md`: `SET STATISTICS 0` na migração que as cria. Hoje são `signer.name_enc`, `signer.email_enc`, `signer.phone_enc` e o `payload` da trilha, que leva os HMACs; o `StatisticsCatalogIT` confere a lista fixa e recusa coluna nova com `_enc` ou `hmac` no nome fora dela. O `key_ref` fica fora da regra: é uma referência opaca. Estes serviços não criam coluna.

## O que a cifra não faz

- Não busca por igualdade: a cifra não é determinística. Índice cego por HMAC fica para quando um fluxo precisar de busca por e-mail ou telefone.
- Não normaliza o valor antes do HMAC.
- Não calcula o SHA-256 da imagem em claro que a trilha guarda: quem chama calcula antes de cifrar.
- Não zera bytes de forma garantida. A subchave e o texto claro intermediário são zerados ao fim de cada operação, mas a JVM pode ter copiado os bytes antes: a `SecretKeySpec` guarda uma cópia que não se apaga, o `String` de entrada e de saída é imutável e o coletor de lixo move objetos. Zerar é higiene de melhor esforço.

## Testes

- `TrailHmacTest`, `FieldCryptoTest`, `ImageCryptoTest`, `CryptoConcurrencyTest`, `CryptoBoundaryTest` e `CryptoDocsTest`: unidade, sem banco, com o `KeyService` real sobre o keystore e o KMS em memória e chaves geradas por código. A AAD tem vetor literal no teste, e o formato e o HMAC são conferidos por fora dos serviços, com HKDF e JCE.
- `CryptoKeystoreIT` e `BruteForceIT`: o keystore e o banco principal reais em contêineres `postgres:18`, com os papéis de runtime; linha do keystore copiada, texto cifrado movido por SQL entre colunas e linhas, destruição com duas instâncias e relógio simulado, e a força bruta com controle positivo.
- `LocalEnvironmentIT`: o ciclo no ambiente do Compose, até a destruição.
