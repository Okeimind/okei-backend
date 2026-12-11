# okei-backend

Serviço de assinatura eletrônica do Okeimind, escrito em Java com Spring Boot.

## Módulos

| Módulo | Conteúdo |
|---|---|
| `okei-signer-protocol` | Mensagem de tamanho fixo trocada entre o papel `seal` e o `seal-signer`. Sem dependências. |
| `okei-platform` | Monólito modular. O mesmo binário roda os papéis `api`, `worker`, `seal` e `validator`. |
| `okei-seal-signer` | Processo `seal-signer`, empacotado como artefato próprio. Depende só do `okei-signer-protocol`. |
| `okei-devtools` | AC, TSA e LCR de teste para o ambiente local. Não vai para produção. |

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
