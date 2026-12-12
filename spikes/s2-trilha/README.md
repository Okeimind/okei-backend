# Spike S2: trilha, âncora, keystore e crypto-shredding

Prova, com código e testes, o desenho da trilha de auditoria antes do código de produção:

1. o hash de cada evento é o SHA-256 da forma canônica JCS (RFC 8785) do evento sem o campo `hash`;
2. o append trava a cabeça da cadeia do escopo com `SELECT ... FOR UPDATE`, grava `seq = último + 1` e `prev_hash = último hash` e atualiza a cabeça, na transação de negócio, com o papel `app_api` e a RLS de tenant;
3. o checkpoint monta uma árvore de Merkle (RFC 9162) com as cabeças `(escopo, seq, hash)` que avançaram, pede o carimbo RFC 3161 à TSA local pelo `OnlineTSPSource` e grava checkpoint, folhas, provas e carimbo; desde a parte 2b, o carimbo é do cabeçalho encadeado ao checkpoint anterior, o objeto vai primeiro à WORM do spike e há um checkpoint de batimento por hora;
4. a verificação recalcula a cadeia, confere cada checkpoint (raiz, carimbo contra o TrustStore de teste, prova de inclusão) e compara a cabeça recalculada no `seq` ancorado com a folha, o que pega a reescrita completa e consistente da cadeia; desde a parte 2b, a verificação completa parte da WORM do spike e compara cada linha com o objeto gravado antes.

A parte 2a prova o keystore e a destruição de chaves:

5. o keystore roda numa segunda instância PostgreSQL, com credenciais próprias; a chave de cada signatário é embrulhada com AES-256-GCM por uma KEK de dados, com AAD `key_ref || account_id`, e a KEK de dados é embrulhada por um KMS em processo, só em memória; as subchaves saem por HKDF-SHA256;
6. a destruição grava a lápide no WORM, depois no banco principal e, por último, apaga a chave e grava o `tombstone_log` numa transação do keystore; uma queda entre os passos nunca deixa chave apagada sem a lápide no WORM;
7. depois da destruição, a força bruta sobre 10 mil telefones não acha o HMAC; uma restauração por PITR do principal não traz a chave; uma restauração combinada dos dois bancos traz a chave, e a união das lápides das três fontes a apaga de novo.

As respostas do spike estão em [RESULTADO.md](RESULTADO.md).

## Forma do módulo

- Módulo Maven fora do reactor: o `pom.xml` da raiz não o lista em `<modules>`, e `./mvnw verify` na raiz não o compila.
- Herda o pom pai por `relativePath` (`../../pom.xml`), com o enforcer (JDK 25, Maven do wrapper, dependências banidas por licença), o Spotless, o JaCoCo e o perfil `license-check`.
- Põe `okei.devtools-ban.skip` em `false`: a regra do enforcer recusa o `okei-devtools` em escopo `compile` e `runtime`. O `okei-devtools` entra só em `test`.
- O pom pai define `okei.root` por `maven.multiModuleProjectDirectory`. Com `-f spikes/s2-trilha/pom.xml` a partir da raiz, o Maven acha o `.mvn/` da raiz e a propriedade aponta para a raiz do repositório. A checagem de licença lê `build/license-policy.xml` por ela.

## Como rodar

O spike resolve o `okei-devtools` pelo repositório Maven local. Antes de cada execução, instale o `okei-devtools` atual, para não usar um jar antigo:

```bash
./mvnw -B -pl okei-devtools -am install -DskipTests
./mvnw -B -f spikes/s2-trilha/pom.xml verify
./mvnw -B -f spikes/s2-trilha/pom.xml -Plicense-check verify
```

Todos os comandos rodam na raiz do repositório, no JDK 25. Os testes `*IT` sobem PostgreSQL 18 (`postgres:18`, a imagem do Compose) pelo Testcontainers e precisam do Docker: uma instância para o banco principal, outra para o keystore e, no `RestoreIT`, um par novo com arquivamento de WAL por teste. Nenhum teste acessa rede externa.

## Banco

- A V1 (`okei-platform/src/main/resources/db/migration/V1__baseline_roles.sql`) é lida da árvore do repositório, sem cópia. O Failsafe recebe o caminho em `okei.v1.migration`, montado a partir de `okei.root`. O superusuário da imagem aplica a V1, como no guia `docs/dev/tenant-isolation.md`.
- Em seguida o mesmo administrador aplica `src/main/resources/s2/trail-schema.sql` e `src/main/resources/s2/anchor-schema.sql`, o esquema do spike, que troca para o `app_migrator` e cria as tabelas no padrão do guia. Não é migração do `okei-platform` e não usa número de versão.
- O contêiner sobe uma vez por execução, com `max_connections=200` para os 50 escritores simultâneos com folga. Os testes da âncora criam um banco novo no mesmo cluster para cada teste, porque os checkpoints não têm tenant; a V1 roda em mais de um banco do mesmo cluster.

## Keystore

- Segunda instância `postgres:18`, com administrador próprio e os papéis `ks_migrator` (dono) e `ks_app` (runtime), que não existem no cluster do banco principal. O esquema é `src/main/resources/s2/keystore/keystore-schema.sql`, aplicado pelo administrador do keystore; as senhas são geradas a cada execução.
- O banco principal ganha `src/main/resources/s2/signer-schema.sql`: a tabela `signer`, com os campos pessoais cifrados e a RLS de tenant, e `signer_key_tombstone`.
- O "KMS" é uma chave mestra AES-256 gerada em memória a cada execução, sem forma de sair do objeto.
- O WORM do spike é um diretório em `target/s2-worm/`, com a regra de gravar uma vez no código de `WormStore`. Os testes da âncora usam a mesma classe, com um diretório por teste, para os objetos de checkpoint.
- Restauração: `Pitr` (teste) tira o backup-base com `pg_basebackup`, marca um ponto com `pg_create_restore_point`, arquiva o WAL e sobe, no mesmo contêiner, um segundo servidor restaurado até o ponto.

## AC e TSA de teste

A AC de teste é gerada a cada execução pelo `okei-devtools`, em memória, com a LCR e a TSA (`DevTsa`) servidas em portas livres do loopback e um relógio simulado. Nenhuma chave nem `.p12` é gravado. Uma segunda AC, com TSA própria, faz o papel de TSA fora do TrustStore.

## Código

| Arquivo | Conteúdo |
|---|---|
| `src/main/java/.../s2/jcs/Jcs.java` | Canonicalização JCS sobre valores Java. Números no formato do ECMAScript a partir do `Double.toString` do JDK. |
| `src/main/java/.../s2/jcs/JsonText.java` | Leitura de texto JSON (Jackson) para os valores da `Jcs`, com todo número tratado como double. |
| `src/main/java/.../s2/trail/AuditEvent.java` | O evento, sua forma sem o hash e o cálculo do hash. |
| `src/main/java/.../s2/trail/AuditTrail.java` | Contexto de tenant, criação da cabeça do escopo, append encadeado e leitura do escopo. |
| `src/main/java/.../s2/anchor/Merkle.java` | Árvore de Merkle da RFC 9162: hash de folha e de nó, raiz, prova de inclusão e verificação. |
| `src/main/java/.../s2/anchor/AnchorLeaf.java` | Folha do checkpoint: JCS de `(escopo, seq, hash)`. |
| `src/main/java/.../s2/anchor/Checkpoint.java` | Checkpoint gravado: cabeçalho encadeado, `checkpoint_hash`, carimbo, folhas e a chave e a versão na WORM. |
| `src/main/java/.../s2/anchor/Checkpointer.java` | Job do checkpoint, com o papel `app_worker`: confere o último do banco com a WORM, regrava da WORM o último que falta e confere as folhas dele, monta o cabeçalho, carimba o `checkpoint_hash`, grava na WORM e depois no banco; batimento de 1 h. |
| `src/main/java/.../s2/anchor/CheckpointWorm.java` | Objeto do checkpoint na WORM, em `checkpoints/{ambiente}/{id com 20 dígitos}`: forma JCS, leitura e comparação com a linha. |
| `src/main/java/.../s2/anchor/TspRootStamper.java` | Carimbo pelo `OnlineTSPSource` (na parte 1, da raiz; na parte 2b, do `checkpoint_hash`). |
| `src/main/java/.../s2/anchor/CheckpointStore.java` | Leitura e gravação das linhas de checkpoint. |
| `src/main/java/.../s2/verify/TrailVerifier.java` | Verificação da cadeia e contra os checkpoints, com a situação de cada evento. Dois modos: a verificação completa, que parte da listagem da WORM e exige igualdade nos dois sentidos, e o modo só com o banco, que declara o que não cobre. |
| `src/main/java/.../s2/verify/Gap.java` | Lacuna entre os `genTime` de checkpoints consecutivos, que entra no relatório sem reprovar. |
| `src/main/java/.../s2/verify/DssRootTimestampValidator.java` | Validação do carimbo da raiz pelo DSS contra o TrustStore. |
| `src/main/resources/s2/trail-schema.sql` | Tabelas `audit_chain` e `audit_event` com RLS forçada e a política `tenant_isolation` do guia. |
| `src/test/java/.../s2/jcs/JcsTest.java` | Vetores da RFC 8785 e conferência diferencial dos números contra outra implementação. |
| `src/test/java/.../s2/anchor/MerkleTest.java` | Vetores de raiz do Certificate Transparency e provas de inclusão. |
| `src/main/resources/s2/anchor-schema.sql` | Tabelas de checkpoint sem tenant e as funções `list_advanced_heads()` e `event_hash_at(scope, seq)` com dono `app_bootstrap`. |
| `src/test/java/.../s2/anchor/AnchorIT.java` | Checkpoint, eventos sem âncora, ataques à cadeia e ao checkpoint, controles negativos. |
| `src/test/java/.../s2/anchor/AnchorFixture.java` | Montagem dos testes da âncora: banco novo, trilha, WORM, checkpointer, verificadores e atacante. |
| `src/test/java/.../s2/anchor/AnchorAttackIT.java` | Ataques à âncora: carimbo novo da mesma TSA (três dias e 4 minutos), último checkpoint apagado e cauda apagada e reancorada pelo job, com o modo só com o banco como controle negativo. |
| `src/test/java/.../s2/anchor/GenTimePrecisionIT.java` | Relógio com fração de segundo: cadeia intacta passa com o `genTime` truncado no segundo; `genTime` mais de 5 minutos antes do instante do checkpoint reprova. |
| `src/test/java/.../s2/anchor/GenTimeSignalIT.java` | Sinal do `genTime` no modo só com o banco, com batimento: fora de ordem reprova, lacuna sem reprovar, tolerância configurável. |
| `src/test/java/.../s2/anchor/WormVerificationIT.java` | Verificação completa: linha que falta no banco, linha sem chave na WORM, chaves fora de sequência, segunda versão. |
| `src/test/java/.../s2/anchor/ChainedCheckpointIT.java` | Encadeamento, objeto na WORM antes da linha, batimento e o job diante da WORM (queda, cauda apagada, último diferente, só o último apagado). |
| `src/test/java/.../s2/DatabaseAttacker.java` | Modelo do atacante com escrita no banco: apagar, alterar, inserir, reordenar, reescrever, refazer checkpoints com carimbo novo e apagar checkpoints. Não escreve na WORM. |
| `src/test/java/.../s2/trail/TrailAppendIT.java` | RLS, 50 apêndices concorrentes, rollback, escopos independentes e relógio injetado. |
| `src/test/java/.../s2/trail/AppendLatencyIT.java` | Medição da latência do append, sem limite de aprovação. |
| `src/main/java/.../s2/keystore/Keystore.java` | Criação, embrulho e desembrulho das chaves de signatário, com os caches de 60 s. |
| `src/main/java/.../s2/keystore/InMemoryKms.java` | KMS do spike: chave mestra só em memória que embrulha a KEK de dados. |
| `src/main/java/.../s2/keystore/Aead.java`, `Hkdf.java`, `SignerSubkeys.java`, `TtlCache.java` | AES-256-GCM, HKDF-SHA256, subchaves por rótulo e cache com validade pelo relógio. |
| `src/main/java/.../s2/worm/WormStore.java` | Estrutura WORM em diretório: grava uma vez, só se a chave não existir, recusa sobrescrita e remoção, lista as versões de uma chave; caminho só de teste que acrescenta versão. |
| `src/main/java/.../s2/signer/` | Signatário com campos cifrados pela subchave de campo e HMAC do telefone na trilha. |
| `src/main/java/.../s2/shred/KeyShredder.java` | Destruição em três passos, na ordem WORM, principal e keystore. |
| `src/main/java/.../s2/shred/TombstoneUnion.java` | União das lápides das três fontes, verificação de invariante e reaplicação no keystore. |
| `src/main/resources/s2/keystore/keystore-schema.sql` | Tabelas `kek`, `signer_key` e `tombstone_log` do keystore. |
| `src/main/resources/s2/signer-schema.sql` | Tabelas `signer` e `signer_key_tombstone` do banco principal. |
| `src/test/java/.../s2/KeystoreDatabase.java`, `Pitr.java` | Instância do keystore e restauração por backup-base e WAL. |
| `src/test/java/.../s2/keystore/` | `KeyMaterialTest`, `TtlCacheTest`, `KeystoreIT` e `UnwrapLatencyIT`. |
| `src/test/java/.../s2/worm/WormStoreTest.java` | Regras da estrutura WORM, escrita condicional e versões. |
| `src/test/java/.../s2/shred/` | `ShreddingIT` (destruição e força bruta), `ShredCrashIT` (queda em cada passo) e `RestoreIT` (restaurações). |

## Material gerado

Os testes gravam em `target/s2-output/`:

- `latency.md`: a tabela da medição de latência e a descrição do ambiente;
- `event-sample.json` e `event-sample.sha256`: um evento de amostra com as chaves fora de ordem e o hash calculado pelo spike, para a conferência com outra implementação de JCS;
- `checkpoint-hash.bin`, `checkpoint-token.der`, `ca-root.pem` e `ca-intermediate.pem`: o `checkpoint_hash` de um checkpoint, o carimbo dele e os certificados públicos da AC de teste, para conferir o carimbo com `openssl ts -verify` (na parte 1, o arquivo era a raiz, `checkpoint-root.bin`).
- `unwrap-latency.md`: a tabela da medição de latência de unwrap e o tamanho da tabela de chaves;
- `shred-crash.md`: o estado que fica depois de uma queda em cada passo da destruição.

Nenhum desses arquivos tem chave privada. O `RESULTADO.md` descreve as duas conferências.

## Dependências

- Jackson 3 (`jackson-databind`), na versão do BOM do Spring Boot 4.2.0, para ler JSON.
- Driver JDBC do PostgreSQL, em `runtime`, na versão do BOM.
- DSS 6.5.1: `dss-service` (`OnlineTSPSource` e LCR por HTTP), `dss-validation`, `dss-policy-jaxb`, `dss-crl-parser-x509crl` e `dss-utils-apache-commons` (validação do carimbo).
- Em teste: `okei-devtools` (AC, LCR e TSA de teste).
- Em teste: Testcontainers 2.0.5 (`testcontainers-postgresql` e `testcontainers-junit-jupiter`).
- Em teste: `java-json-canonicalization` 1.1 (Apache-2.0), a implementação Java citada no Apêndice G da RFC 8785, usada só como oráculo na conferência dos números.
