# Spike S2, parte 1: trilha concorrente, JCS e âncora carimbada

Prova, com código e testes, o desenho da trilha de auditoria antes do código de produção:

1. o hash de cada evento é o SHA-256 da forma canônica JCS (RFC 8785) do evento sem o campo `hash`.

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

Todos os comandos rodam na raiz do repositório, no JDK 25.

## Código

| Arquivo | Conteúdo |
|---|---|
| `src/main/java/.../s2/jcs/Jcs.java` | Canonicalização JCS sobre valores Java. Números no formato do ECMAScript a partir do `Double.toString` do JDK. |
| `src/main/java/.../s2/jcs/JsonText.java` | Leitura de texto JSON (Jackson) para os valores da `Jcs`, com todo número tratado como double. |
| `src/test/java/.../s2/jcs/JcsTest.java` | Vetores da RFC 8785 e conferência diferencial dos números contra outra implementação. |

## Dependências

- Jackson 3 (`jackson-databind`), na versão do BOM do Spring Boot 4.2.0, para ler JSON.
- Em teste: `java-json-canonicalization` 1.1 (Apache-2.0), a implementação Java citada no Apêndice G da RFC 8785, usada só como oráculo na conferência dos números.
