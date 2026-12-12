# Keystore, KMS local e WORM

Este guia descreve o material de chave que protege o dado pessoal do signatário: o keystore separado, a `KmsPort`, o `KeyService`, a `WormPort` e o que cada adaptador local prova e não prova. A destruição de chave e as lápides chegam depois e completam este guia.

## Modo local

Os adaptadores locais deste guia (KMS e WORM) só existem no modo local: perfil `local` ou `test` ativo e, junto, `okei.environment` igual a `local` ou `test` (`LocalEnvironmentGuard.isLocalMode`). Os dois são `@LocalAdapter` e `@Profile({"local", "test"})` e não repetem a regra. O `LocalEnvironmentGuard` recusa a subida em toda combinação parcial; a lista está em `docs/dev/ambiente-local.md`.

## WORM

A `WormPort` fica na raiz de `shared` e o adaptador local em `shared.adapters.worm`. A porta tem:

| Operação | O que faz |
|---|---|
| `putIfAbsent(chave, conteúdo)` | Grava só se a chave não existir e devolve o identificador da versão. A segunda gravação sai com `WormObjectExistsException`, e o primeiro conteúdo fica. |
| `read(chave, versão)` | Conteúdo de uma versão; vazio se a chave ou a versão não existe. |
| `list(prefixo)` | Chaves que começam pelo prefixo, em ordem, sem temporários. |
| `versions(chave)` | Versões da chave, da mais antiga para a mais nova. |
| `requireValidKey(chave)` | Recusa a chave fora da regra com `InvalidWormKeyException`. |

A chave tem segmentos separados por `/`, cada um com letras minúsculas, dígitos, `.`, `_` e `-`, começando por letra ou dígito, até 512 caracteres. Barra no início ou no fim, segmento vazio, `..` e maiúsculas são recusados. A porta não tem método de apagar, de mudar retenção nem de configurar o bucket; o `WormPortContractTest` confere a assinatura pública da interface e do adaptador local contra uma lista fixa.

Quem lê a WORM para provar algo usa a versão mais antiga de cada chave e trata mais de uma versão como adulteração. Cada módulo monta só as chaves do próprio prefixo: `tombstones/{ambiente}/{key_ref}` na `privacy` e `checkpoints/` na `audit`.

### Adaptador local

O `LocalWormAdapter` grava num diretório: escreve um arquivo temporário em `.incoming` e cria a chave com um link físico, que falha se a chave existe. Uma queda no meio não deixa objeto parcial na chave, outra instância sobre o mesmo diretório vê os objetos e também recusa a sobrescrita, e o arquivo gravado fica só para leitura. Cada chave tem uma versão, `1`. O diretório vem de `okei.worm.local.directory`: `.okei-local/worm` no perfil `local`, relativo ao diretório de trabalho e criado na primeira gravação; nos testes, um diretório temporário.

O mesmo teste de contrato roda contra o adaptador local e contra um duplo de teste, só em `src/test`, que acrescenta versões a uma chave como uma gravação sem condição num bucket versionado.

O adaptador local não prova:

- imutabilidade diante de quem tem acesso ao sistema de arquivos, que apaga ou troca os arquivos;
- Object Lock em modo compliance e a retenção de cada versão;
- escrita condicional do provedor, nem a versão nova criada por gravação sem condição;
- separação por identidade, em que cada módulo só grava no próprio prefixo.

Esses pontos são conferidos no provedor real.
