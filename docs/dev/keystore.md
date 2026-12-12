# Keystore, KMS local e WORM

Este guia descreve o material de chave que protege o dado pessoal do signatário: o keystore separado, a `KmsPort`, o `KeyService`, a `WormPort` e o que cada adaptador local prova e não prova. A destruição de chave e as lápides chegam depois e completam este guia.

## Keystore

O keystore é uma segunda instância PostgreSQL, com credenciais próprias e migrações Flyway em `okei-platform/src/main/resources/db/keystore/`. O histórico do Flyway fica no próprio banco do keystore, separado do principal, e as versões do keystore não disputam a numeração de `db/migration`. As migrações rodam com o administrador da instância, porque a V1 cria os papéis.

| Tabela | Colunas |
|---|---|
| `kek` | `version` (chave primária, a partir de 1), `wrapped_data_key`, `created_at`, `retired_at` |
| `signer_key` | `key_ref` (UUID aleatório, chave primária), `account_id`, `environment` (`production` ou `sandbox`), `wrapped_key` (60 bytes), `kek_version`, `created_at` |
| `tombstone_log` | `key_ref`, `destroyed_at`, `reason` |

Nenhuma tabela tem dado pessoal. Os instantes vêm do `Clock` da aplicação.

| Papel | Uso | Grants |
|---|---|---|
| `ks_migrator` | Dono das tabelas; nunca usado em runtime | Dono |
| `ks_app` | Runtime dos perfis `api`, `worker` e `seal` | `SELECT` e `INSERT` em `kek` e `tombstone_log`; `SELECT`, `INSERT` e `DELETE` em `signer_key`; nenhum `UPDATE` |

Os dois papéis são `LOGIN`, sem `SUPERUSER`, `BYPASSRLS`, `CREATEROLE`, `CREATEDB` nem `REPLICATION`, e a migração não define senha: o ambiente cria e injeta as duas. Só os dois papéis e o administrador abrem conexão com o banco do keystore (`CONNECT` revogado de `PUBLIC`). Os papéis `app_*` não existem no keystore, os `ks_*` não existem no principal, e nenhuma tabela de um banco aparece no outro. Um gatilho recusa `UPDATE`, `DELETE` e `TRUNCATE` em `tombstone_log` de qualquer papel, inclusive do dono e do administrador. O dono e o administrador ainda conseguem desligar o gatilho (`ALTER TABLE ... DISABLE TRIGGER`, `session_replication_role`); o gatilho protege do uso comum, e as outras duas fontes de lápide cobrem o resto.

O `KeystoreMigrationIT` confere, com listas fixas no teste, as colunas e os tipos, a matriz de grants, os atributos dos papéis, a separação entre os dois bancos e o gatilho do `tombstone_log`.

## Modo local

Os adaptadores locais deste guia (KMS e WORM) só existem no modo local: perfil `local` ou `test` ativo e, junto, `okei.environment` igual a `local` ou `test` (`LocalEnvironmentGuard.isLocalMode`). Os dois são `@LocalAdapter` e `@Profile({"local", "test"})` e não repetem a regra. O `LocalEnvironmentGuard` recusa a subida em toda combinação parcial; a lista está em `docs/dev/ambiente-local.md`.

## KMS

A `KmsPort` fica em `privacy`, com duas operações: `generateDataKey(contexto)` gera a KEK de dados (32 bytes) e devolve a forma em claro e a embrulhada pela chave mestra; `unwrapDataKey(embrulho, contexto)` desembrulha. O contexto é a AAD do embrulho e liga a KEK à versão dela. A chave mestra fica dentro do KMS: nenhum método a devolve, e o `toString` e as exceções (`KmsException`) não mostram bytes. Perfil `api`, `worker` ou `seal` sem nenhum `KmsPort` não sobe. O adaptador do provedor chega com a configuração de produção.

### KMS local e chave mestra

O `LocalKmsAdapter`, em `privacy.adapters.kms`, embrulha com AES-256-GCM a chave mestra de desenvolvimento, que o `scripts/dev-credentials.sh` gera em `.okei-local/kms/master.key` (32 bytes aleatórios, diretório 700, arquivo 600, nunca refeita). Ela não entra em nenhum `compose/<serviço>.env`, porque nenhum contêiner a usa. O caminho vem de `okei.kms.local.master-key-file`, uma lista separada por vírgula em que vale o primeiro arquivo que existe; o perfil `local` aponta a raiz do repositório e o diretório do módulo. O adaptador recusa subir quando o arquivo:

- está fora de `.okei-local/kms/master.key`;
- falta ou é link simbólico;
- não tem exatamente 32 bytes;
- ou o diretório `kms` dá permissão a grupo ou a outros, onde o sistema de arquivos é POSIX.

O bean existe só no modo local e só nos perfis `api`, `worker` e `seal`. Nos testes, a chave mestra nasce em código a cada execução num diretório temporário, e o `.okei-local/` do repositório nunca é lido.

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
