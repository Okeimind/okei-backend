# okei-backend

Serviço de assinatura eletrônica do Okeimind, escrito em Java com Spring Boot.

## Módulos

| Módulo | Conteúdo |
|---|---|
| `okei-signer-protocol` | Mensagem de tamanho fixo trocada entre o papel `seal` e o `seal-signer`. Sem dependências. |
| `okei-platform` | Monólito modular. O mesmo binário roda os papéis `api`, `worker`, `seal` e `validator`. |
| `okei-seal-signer` | Processo `seal-signer`, empacotado como artefato próprio. Depende só do `okei-signer-protocol`. |
| `okei-devtools` | AC, TSA e LCR de teste para o ambiente local. Não vai para produção. |

## Pacotes do okei-platform

O código fica em `io.github.okeimind.<módulo>`, um pacote por módulo lógico: `shared`, `tenancy`, `iam`, `idempotency`, `files`, `envelopes`, `signing`, `notifications`, `privacy`, `audit`, `sealing`, `webhooks`, `validator`, `usage`, `api` e `ops`. Cada pacote tem um `package-info.java` anotado com `@NullMarked` (JSpecify).

Dentro de um módulo:

- a interface pública fica na raiz do pacote do módulo;
- repositórios e entidades ficam em `<módulo>.internal`;
- cada adaptador de uma dependência externa fica em `<módulo>.adapters.<nome>`, e a porta que ele implementa tem nome terminado em `Port`.

O `ArchitectureTest` confere as regras de fronteira a cada build. Nas regras, repositório é a classe anotada com `@Repository`, com nome terminado em `Repository` ou que usa `JdbcTemplate`, `JdbcClient` ou `EntityManager`; entidade é a classe anotada com `@Entity` (Jakarta Persistence) ou `@Table` (Spring Data); adaptador é a classe em `adapters` ou a classe concreta que implementa um tipo com nome terminado em `Port`.

| Regra | O que o teste recusa |
|---|---|
| Fronteira entre módulos | Classe de um módulo que usa de outro módulo um tipo fora da raiz do pacote dele, ou um repositório, entidade ou adaptador dele, mesmo na raiz. |
| Repositórios e entidades em `internal` | Repositório ou entidade fora de `<módulo>.internal`. |
| Controllers | `@Controller` ou `@RestController` fora de `api`, `signing..web` e `validator..web`. |
| Repositórios de tenant | Repositório que não implementa `TenantScoped`. Os repositórios de tabela sem tenant ficam numa lista no próprio teste, cada um com o motivo. |
| Transação | Chamada a `append` do módulo `audit` ou a `outbox` do módulo `webhooks` vinda de método ou classe sem `@Transactional`, ou com `@Transactional(propagation = NEVER)` ou `NOT_SUPPORTED`. O `@Transactional` do método vale sobre o da classe. Também recusa a autochamada: o método transacional que faz a chamada é chamado por outro método da mesma classe que não roda em transação. |
| Validator, lista branca | Classe do `validator` que depende de algo fora desta lista: o próprio `validator`, `shared`, o JDK, as anotações JSpecify, o DSS, o Spring web (`web`, `http`, `ui`, `stereotype`, `validation` e as anotações de configuração), o Thymeleaf e o Spring JDBC, este para ler a projeção mascarada, que é tabela do próprio `validator`. Itens da lista que estão entre os proibidos abaixo continuam recusados. |
| Validator, transitiva | Classe do `validator` que alcança, direto ou por outras classes do `okei-platform`, os módulos `privacy`, `files`, `sealing` ou `webhooks`, pacote `keystore`, `KmsPort`, `StoragePort`, o SDK da AWS, `Socket`, `DatagramSocket`, `URLConnection`, canais de socket do NIO, `javax.net`, `java.net.http`, clientes HTTP (HttpClient 4 e 5, OkHttp, os clientes do Spring), as fontes online do DSS, ou que chama `URL.openStream` ou `URL.openConnection`. |

Cada regra também roda contra classes-isca no pacote `archfixtures`, em `okei-platform/src/test/java/archfixtures/`, que precisam falhar. O pacote fica fora de `io.github.okeimind`, e assim nem a importação do código de produção nem a varredura de componentes do Spring alcançam as iscas.

O `okei-seal-signer` tem um teste que procura classes do PDFBox e do DSS PAdES no classpath de runtime e falha se encontrar alguma.

### Limitações conhecidas do ArchitectureTest

- O ArchUnit lê bytecode e não vê SQL. Uma consulta que lê ou grava a tabela de outro módulo passa pelo teste. Essa parte da fronteira fica com os papéis do banco e com a revisão de código.
- A regra de transação pega a autochamada só quando o método transacional é chamado por outro método da mesma classe, e esse outro método não roda em transação. Não pega a cadeia que passa por várias classes, a chamada por uma referência a si mesmo obtida do contexto do Spring, o método privado anotado nem o código que roda em outra thread. A regra também só reconhece `append` e `outbox` chamados direto numa classe de `audit` ou `webhooks`; a chamada por uma interface declarada em outro módulo passa.
- A regra transitiva do validator segue só as classes do `okei-platform`. O que acontece dentro de uma biblioteca permitida, como o DSS, fica com a lista de proibidos e com a configuração do perfil `validator`.

## Requisitos

- JDK 25. O enforcer recusa outra versão.
- Maven 3.9.16, baixado pelo Maven Wrapper (`./mvnw`). Use sempre o wrapper.

## Como compilar

```sh
export JAVA_HOME=/caminho/do/jdk-25
./mvnw -B verify
```

Testes com sufixo `*Test` rodam no Surefire e não usam banco nem Docker. Testes com sufixo `*IT` rodam no Failsafe.

Para rodar um teste só:

```sh
./mvnw -pl okei-platform -am -Dtest=ProfilesHealthTest
./mvnw -pl okei-platform -am -Dit.test=NomeDoTesteIT
```

Os módulos que não têm o teste pedido não falham.

Para conferir que o build recusa o JDK 21 (usa `JAVA21_HOME` ou, sem a variável, o `java_home` do macOS; com `JAVA21_HOME` apontando para um caminho sem JDK, o script falha):

```sh
./scripts/check-jdk21-rejected.sh
```

## Checagens de qualidade

```sh
./mvnw -B -Plicense-check verify
```

O `verify` roda os testes, confere a formatação (Spotless com google-java-format), gera o relatório de cobertura do JaCoCo em `<módulo>/target/site/jacoco/` e o SBOM CycloneDX em `target/bom.json` e `target/bom.xml`. O enforcer recusa iText em qualquer groupId, `com.lowagie` e `dss-pades-openpdf`, e recusa o `okei-devtools` fora do escopo `test` no `okei-platform` e no `okei-seal-signer`.

O perfil `license-check` confere a licença de cada dependência pela política em `build/license-policy.xml` e roda os projetos-isca de `build/license-check-it/`, que precisam falhar nas regras de dependência e de licença. O CI usa esse mesmo comando.

Para corrigir a formatação:

```sh
./mvnw spotless:apply
```

## CI

Os workflows ficam em `.github/workflows/` e rodam em push e pull request para `main`.

| Workflow | O que faz |
|---|---|
| `ci.yml` | Roda o gitleaks sobre o histórico, depois `./mvnw -B -Plicense-check verify` no Temurin 25 e publica o SBOM e o relatório do JaCoCo como artefatos. Um segundo job instala o Temurin 21 e roda `scripts/check-jdk21-rejected.sh`. |
| `forbidden-terms.yml` | Roda `scripts/scan-forbidden-terms.sh` sobre a árvore, o histórico, os metadados dos commits e os nomes de branch e de tag. A lista vem do segredo `OKEI_FORBIDDEN_TERMS`, um termo por linha. A saída mostra o commit ou o arquivo e o campo, nunca o termo. Sem o segredo, o job avisa e passa. |

## Hook de pre-commit

O hook roda o gitleaks sobre o que está no stage e procura os termos proibidos nos arquivos do stage, nos nomes desses arquivos e no autor do commit. A lista de termos não fica no repositório: a variável `OKEI_FORBIDDEN_TERMS_FILE` aponta para ela, com um termo por linha. Sem a variável, sem a lista ou sem o gitleaks no PATH, o hook recusa o commit.

```sh
export OKEI_FORBIDDEN_TERMS_FILE=/caminho/da/lista.txt
scripts/install-hooks.sh
```

O gitleaks usado é o 8.30.1, o mesmo do CI.

## Perfis

O `okei-platform` escolhe o papel pelo perfil do Spring:

```sh
java -jar okei-platform/target/okei-platform-0.1.0-SNAPSHOT.jar --spring.profiles.active=api
```

| Perfil | Papel |
|---|---|
| `api` | API HTTP |
| `worker` | Processamento de filas, como entrega de webhooks e notificações |
| `seal` | Montagem do selo PAdES nos PDFs, sem acesso à chave de selo |
| `validator` | Validador público de documentos assinados |

Todos os perfis expõem o health em `/actuator/health`.

Todos os direitos reservados.
