# Spike S2, parte 1: trilha concorrente, JCS e âncora carimbada

Prova, com código e testes, o desenho da trilha de auditoria antes do código de produção:

1. o hash de cada evento é o SHA-256 da forma canônica JCS (RFC 8785) do evento sem o campo `hash`;
2. o append trava a cabeça da cadeia do escopo com `SELECT ... FOR UPDATE`, grava `seq = último + 1` e `prev_hash = último hash` e atualiza a cabeça, na transação de negócio, com o papel `app_api` e a RLS de tenant;
3. o checkpoint monta uma árvore de Merkle (RFC 9162) com as cabeças `(escopo, seq, hash)` que avançaram, pede o carimbo RFC 3161 da raiz à TSA local pelo `OnlineTSPSource` e grava checkpoint, folhas, provas e carimbo;
4. a verificação recalcula a cadeia, confere cada checkpoint (raiz, carimbo contra o TrustStore de teste, prova de inclusão) e compara a cabeça recalculada no `seq` ancorado com a folha, o que pega a reescrita completa e consistente da cadeia.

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

Todos os comandos rodam na raiz do repositório, no JDK 25. Os testes `*IT` sobem um PostgreSQL 18 (`postgres:18`, a imagem do Compose) pelo Testcontainers e precisam do Docker. Nenhum teste acessa rede externa.

## Banco

- A V1 (`okei-platform/src/main/resources/db/migration/V1__baseline_roles.sql`) é lida da árvore do repositório, sem cópia. O Failsafe recebe o caminho em `okei.v1.migration`, montado a partir de `okei.root`. O superusuário da imagem aplica a V1, como no guia `docs/dev/tenant-isolation.md`.
- Em seguida o mesmo administrador aplica `src/main/resources/s2/trail-schema.sql` e `src/main/resources/s2/anchor-schema.sql`, o esquema do spike, que troca para o `app_migrator` e cria as tabelas no padrão do guia. Não é migração do `okei-platform` e não usa número de versão.
- O contêiner sobe uma vez por execução, com `max_connections=200` para os 50 escritores simultâneos com folga. Os testes da âncora criam um banco novo no mesmo cluster para cada teste, porque os checkpoints não têm tenant; a V1 roda em mais de um banco do mesmo cluster.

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
| `src/main/java/.../s2/anchor/Checkpointer.java` | Checkpoint: cabeças por `list_advanced_heads()`, árvore, carimbo e gravação, com o papel `app_worker`. |
| `src/main/java/.../s2/anchor/TspRootStamper.java` | Carimbo da raiz pelo `OnlineTSPSource`. |
| `src/main/java/.../s2/anchor/CheckpointStore.java` | Leitura dos checkpoints gravados. |
| `src/main/java/.../s2/verify/TrailVerifier.java` | Verificação da cadeia e contra os checkpoints, com a situação de cada evento. |
| `src/main/java/.../s2/verify/DssRootTimestampValidator.java` | Validação do carimbo da raiz pelo DSS contra o TrustStore. |
| `src/main/resources/s2/trail-schema.sql` | Tabelas `audit_chain` e `audit_event` com RLS forçada e a política `tenant_isolation` do guia. |
| `src/test/java/.../s2/jcs/JcsTest.java` | Vetores da RFC 8785 e conferência diferencial dos números contra outra implementação. |
| `src/test/java/.../s2/anchor/MerkleTest.java` | Vetores de raiz do Certificate Transparency e provas de inclusão. |
| `src/main/resources/s2/anchor-schema.sql` | Tabelas de checkpoint sem tenant e a função `list_advanced_heads()` com dono `app_bootstrap`. |
| `src/test/java/.../s2/anchor/AnchorIT.java` | Checkpoint, eventos sem âncora, ataques à cadeia e ao checkpoint, controles negativos. |
| `src/test/java/.../s2/DatabaseAttacker.java` | Modelo do atacante com escrita no banco: apagar, alterar, inserir, reordenar, reescrever e falsificar checkpoint. |
| `src/test/java/.../s2/trail/TrailAppendIT.java` | RLS, 50 apêndices concorrentes, rollback, escopos independentes e relógio injetado. |
| `src/test/java/.../s2/trail/AppendLatencyIT.java` | Medição da latência do append, sem limite de aprovação. |

## Material gerado

Os testes gravam em `target/s2-output/`:

- `latency.md`: a tabela da medição de latência e a descrição do ambiente;
- `event-sample.json` e `event-sample.sha256`: um evento de amostra com as chaves fora de ordem e o hash calculado pelo spike, para a conferência com outra implementação de JCS;
- `checkpoint-root.bin`, `checkpoint-token.der`, `ca-root.pem` e `ca-intermediate.pem`: a raiz de um checkpoint, o carimbo dela e os certificados públicos da AC de teste, para conferir o carimbo com `openssl ts -verify`.

Nenhum desses arquivos tem chave privada. O `RESULTADO.md` descreve as duas conferências.

## Dependências

- Jackson 3 (`jackson-databind`), na versão do BOM do Spring Boot 4.2.0, para ler JSON.
- Driver JDBC do PostgreSQL, em `runtime`, na versão do BOM.
- DSS 6.5.1: `dss-service` (`OnlineTSPSource` e LCR por HTTP), `dss-validation`, `dss-policy-jaxb`, `dss-crl-parser-x509crl` e `dss-utils-apache-commons` (validação do carimbo).
- Em teste: `okei-devtools` (AC, LCR e TSA de teste).
- Em teste: Testcontainers 2.0.5 (`testcontainers-postgresql` e `testcontainers-junit-jupiter`).
- Em teste: `java-json-canonicalization` 1.1 (Apache-2.0), a implementação Java citada no Apêndice G da RFC 8785, usada só como oráculo na conferência dos números.
