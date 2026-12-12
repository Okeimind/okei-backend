# Spike S1: pré-selo, manifesto, selo PAdES, B-LT e B-LTA

Prova, com código e testes, o fluxo de selo do documento antes do código de produção:

1. gera um PDF de teste com texto e imagem fictícios;
2. gera o pré-selo com o PDFBox, com a imagem de assinatura na página, e grava os bytes uma vez;
3. acrescenta a página de manifesto, que declara o SHA-256 do pré-selo gravado, por gravação incremental;
4. sela o PDF com PAdES B-B e /DocMDP P=1 pelo DSS, por assinatura externa: o DSS entrega os dados a assinar, o fluxo calcula o SHA-256 e o assinante recebe só esse digest de 32 bytes;
5. estende o selo para B-LT, com o carimbo da TSA de teste e a LCR de teste, e depois para B-LTA, por gravação incremental;
6. valida offline, só com os dados embutidos no PDF e a raiz de teste, com a política de validação da plataforma.

As respostas do spike estão em [RESULTADO.md](RESULTADO.md).

## Forma do módulo

- Módulo Maven fora do reactor: o `pom.xml` da raiz não o lista em `<modules>`, e `./mvnw verify` na raiz não o compila.
- Herda o pom pai por `relativePath` (`../../pom.xml`), com o enforcer (JDK 25, Maven do wrapper, dependências banidas por licença), o Spotless, o JaCoCo e o perfil `license-check`.
- Põe `okei.devtools-ban.skip` em `false`: a regra do enforcer recusa o `okei-devtools` em escopo `compile` e `runtime`. O `okei-devtools` entra só em `test`.
- O pom pai define `okei.root` por `maven.multiModuleProjectDirectory`. Com `-f spikes/s1-pades/pom.xml` a partir da raiz, e também com `../../mvnw` a partir deste diretório, o Maven acha o `.mvn/` da raiz e a propriedade aponta para a raiz do repositório. A checagem de licença lê `build/license-policy.xml` por ela.

## Como rodar

O spike resolve o `okei-devtools` pelo repositório Maven local. Antes de cada execução, instale o `okei-devtools` atual. Na fase `validate`, o build do spike confere que o jar instalado é mais novo que o `pom.xml` e o `src/main` do módulo; com jar ausente ou antigo, ele falha antes de compilar e mostra o comando de instalação:

```bash
./mvnw -B -pl okei-devtools -am install -DskipTests
./mvnw -B -f spikes/s1-pades/pom.xml verify
./mvnw -B -f spikes/s1-pades/pom.xml -Plicense-check verify
```

Todos os comandos rodam na raiz do repositório, no JDK 25. Nenhum teste sobe Docker nem banco, e nenhum acessa rede externa: a LCR e a TSA da AC de teste são servidas em portas livres do loopback.

Cada classe de teste gera o próprio material no `@BeforeAll` e não lê arquivo gravado por outra classe, então a ordem de execução das classes não muda o resultado. Dentro do `LongTermTest`, o fluxo inteiro (selo, B-LT, B-LTA) roda no `@BeforeAll`, os servidores param no fim dele e os testes só validam offline, com o instante de validação fixado; nenhum teste muda o relógio do fluxo.

## Código

| Arquivo | Conteúdo |
|---|---|
| `src/main/java/io/github/okeimind/spikes/s1/S1Pades.java` | O fluxo: documento de teste, pré-selo, manifesto, selo por assinatura externa, extensão para B-LT e B-LTA, leitura do hash declarado e recuperação do pré-selo. |
| `src/main/java/io/github/okeimind/spikes/s1/signer/` | `DigestSigner` e `SignatureAlgorithmId`: o assinante de digest. Usa só o JDK. |
| `src/test/java/.../PreSealTest.java` | Pré-selo gravado uma vez, manifesto com o hash, regeração do pré-selo. |
| `src/test/java/.../signer/DigestSignerTest.java` | Tamanho do digest, equivalência com `SHA256withRSA` e com o `signDigest` do DSS, isolamento de classes. |
| `src/test/java/.../SealTest.java` | Selo, validação pelo DSS, /DocMDP P=1, anotação depois do selo, recuperação do pré-selo. |
| `src/test/java/.../LongTermTest.java` | Carimbo da TSA local, B-LT com a LCR local, B-LTA, validação offline, alterações depois do selo, validação 8 dias depois, selo revogado e número da LCR depois do reinício do publicador. |
| `src/test/java/.../ExpiredSealTest.java` | Validação offline do B-LT depois do vencimento simulado do selo, com a TSA vencida e com a TSA válida. |
| `src/test/java/.../TsaCertificates.java` | Certificado de TSA com validade própria, para o caso em que só o selo vence. |
| `src/test/java/.../ValidationPolicyTest.java` | Diferença entre a política de validação do spike e a padrão do DSS. |
| `src/test/java/archfixtures/leakysigner/` | Classe-isca que abre PDF, para provar que a regra de isolamento do assinante falha. |

## Política de validação

`src/test/resources/pades/validation-policy.xml` é a política de validação usada pelos testes: cópia do `policy/constraint.xml` do `dss-policy-jaxb` 6.5.1 (LGPL-2.1, como o resto do DSS) com `DocMDP`, `FieldMDP`, `SigFieldLock`, `UndefinedChanges` e `ByteRangeCollision` em `FAIL` nas restrições da assinatura e nas do carimbo. O resto é igual ao padrão. O `ValidationPolicyTest` compara o arquivo com a política padrão do DSS no classpath e falha se a diferença passar dessas dez linhas.

## Dependências

- `dss-pades-pdfbox` 6.5.1 e PDFBox 3.0.8, nas versões do pom pai. O `dss-pades-openpdf` e o iText são banidos pelo enforcer.
- `dss-cms-object`: o DSS 6.5.1 exige escolher a implementação de CMS (`dss-cms-object` ou `dss-cms-stream`); sem uma delas, o `getDataToSign` falha.
- Em teste: `okei-devtools` (AC de teste), `dss-validation`, `dss-policy-jaxb`, `dss-crl-parser-x509crl` e `dss-service` (validação), `dss-token` (só para comparar a assinatura do assinante com a do DSS) e ArchUnit.

## Material gerado

A AC de teste é gerada a cada execução pelo `okei-devtools`, num diretório temporário do teste, com o `seal.p12` gravado pelo `PkiStore`. Nenhuma chave nem `.p12` vai para o repositório.

Os testes gravam em `target/s1-output/` o PDF selado (`selado.pdf`), os PDFs estendidos pelo `LongTermTest` (`selado-lt.pdf`, `selado-lta.pdf` e `selado-lta-com-anotacao.pdf`, com o hash do pré-selo deles em `pre-selo-lt.sha256`), a cópia com uma anotação acrescentada depois do selo (`selado-com-anotacao.pdf`), o SHA-256 do pré-selo contido no `selado.pdf` (`pre-selo.sha256`, gravado pelo `SealTest` junto com o PDF) e os resumos das validações do DSS. Esses arquivos servem para a verificação manual no Adobe Reader e no validador do ITI. Capturas de tela e relatórios baixados dos validadores ficam fora do repositório.
