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

Para conferir que o build recusa o JDK 21 (usa `JAVA21_HOME` ou, no macOS, o `java_home`):

```sh
./scripts/check-jdk21-rejected.sh
```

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
