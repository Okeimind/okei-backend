# Resultado do spike S1

Parte 1 (respostas 1 a 9): pré-selo, página de manifesto, selo PAdES com /DocMDP P=1 por assinatura externa, validação de integridade pelo DSS e detecção de alteração depois do selo.

Parte 2 (respostas 10 a 19): carimbo do tempo RFC 3161 da TSA de teste, PAdES B-LT com a LCR de teste, extensão B-LTA, política de validação da plataforma e validação offline, inclusive depois do vencimento do certificado de selo.

Os testes citados estão em `src/test/java/io/github/okeimind/spikes/s1/` e rodam com `./mvnw -B -f spikes/s1-pades/pom.xml verify` (ver o [README](README.md)).

## Ambiente

| Item | Versão |
|---|---|
| JDK | 25.0.5.1 |
| Maven | 3.9.16, pelo wrapper |
| Apache PDFBox | 3.0.8 |
| EU DSS | 6.5.1 (`dss-pades-pdfbox`, com `dss-cms-object`) |
| Bouncy Castle | 1.87 |
| AC de teste | `okei-devtools`: raiz, intermediária, selo e TSA RSA 3072 com SHA-256, "TESTE" no titular, sem a extensão Authority Information Access |
| TSA e LCR de teste | `okei-devtools` (`DevTsa`, `CrlPublisher`, `DevPkiHttpServer`), em portas livres do loopback, com o relógio simulado do teste |

## Respostas

### 1. O PDFBox 3.0.8 e o DSS 6.5.1 rodam no JDK 25?

Sim. O `PreSealTest.runsPdfbox308OnJdk25` confere o JDK 25 e a versão 3.0.8 do PDFBox em execução, e os demais testes usam o DSS 6.5.1 no mesmo JDK. Único ajuste: o DSS 6.5.1 exige escolher a implementação de CMS. Sem `dss-cms-object` ou `dss-cms-stream` no classpath, o `getDataToSign` falha com "No implementation found for CMSGenerator". O spike usa o `dss-cms-object`.

### 2. Pré-selo gravado uma vez, com SHA-256 registrado

Funciona. O pré-selo é o documento original com a imagem de assinatura e a legenda desenhadas na primeira página, regravado por inteiro pelo PDFBox (`PDDocument.save`). O teste grava os bytes uma vez (`CREATE_NEW`), lê o arquivo de volta e registra o SHA-256 dele (`PreSealTest.storesThePreSealOnceAndRecordsItsSha256`). O `target/s1-output/pre-selo.sha256` é gravado pelo `SealTest`, com o hash do pré-selo contido no `selado.pdf` gravado junto (`SealTest.recordedPreSealHashIsTheOneDeclaredInTheSealedPdfWrittenForManualCheck`).

### 3. Manifesto com o hash do pré-selo, derivado dos bytes gravados

Funciona. A página de manifesto entra por gravação incremental sobre os bytes lidos do arquivo de pré-selo e declara o SHA-256 desses bytes. O teste lê o hash declarado na página (extração de texto do PDFBox) e confere com o SHA-256 do arquivo gravado (`PreSealTest.manifestDeclaresTheSha256OfTheStoredPreSealAndKeepsItAsPrefix`). Como a gravação é incremental, o PDF com manifesto começa com os bytes exatos do pré-selo, e o PDF selado começa com os bytes exatos do PDF com manifesto.

### 4. Selo PAdES com /DocMDP P=1 por assinatura externa

Funciona. Fluxo usado, em `S1Pades.seal`:

1. `PAdESService.getDataToSign(documento, parâmetros)`, com `SignatureLevel.PAdES_BASELINE_B`, `DigestAlgorithm.SHA256`, `CertificationPermission.NO_CHANGE_PERMITTED` (P=1), cadeia do selo de teste e data de assinatura fixa;
2. `DSSUtils.digest(SHA256, toBeSigned.getBytes())`, que dá os 32 bytes enviados ao assinante;
3. o assinante devolve a assinatura RSA PKCS#1 v1.5;
4. `PAdESService.signDocument(documento, os mesmos parâmetros, new SignatureValue(RSA_SHA256, assinatura))`.

O PDF selado tem `/Filter /Adobe.PPKLite`, `/SubFilter /ETSI.CAdES.detached` e, no catálogo, `/Perms /DocMDP` apontando para a assinatura, com `/TransformMethod /DocMDP` e `/P 1`. O `SealTest.sealedPdfCarriesTheCertificationSignatureWithDocMdpP1` lê isso com o PDFBox e confere que o DSS também reporta `NO_CHANGE_PERMITTED`; o controle é o PDF antes do selo, sem /DocMDP.

Validação pelo DSS (`SealTest.signerReceivesOnly32BytesAndDssFindsTheSealIntact`), com a política padrão do DSS 6.5.1, TrustStore só com a raiz de teste, a intermediária como certificado auxiliar, a LCR da AC de teste servida no loopback e o instante de validação do relógio simulado:

```
formato: PAdES-BASELINE-B
indicação: TOTAL_PASSED
subindicação: nenhuma
erros: nenhum
avisos: The authority info access is not present!
informações: nenhuma
assinatura criptográfica íntegra: true
resumo do ByteRange encontrado e íntegro: true / true
ByteRange válido: true
/DocMDP: NO_CHANGE_PERMITTED
alteração de objetos depois da assinatura: false
certificado de selo: Selo TESTE
```

O aviso vem dos certificados de teste, que não têm a extensão Authority Information Access. Controle negativo: com o assinante trocando o digest por outro, o DSS reporta a assinatura criptográfica como não íntegra e a indicação `TOTAL_FAILED` (`SealTest.dssRejectsTheSealWhenTheSignatureValueIsWrong`).

### 5. A assinatura externa por digest funciona?

Sim. O assinante (`signer.DigestSigner`) recebe só o digest e o identificador do algoritmo (`SignatureAlgorithmId.RSA_PKCS1_SHA256`) e abre a chave do `seal.p12` gravado pela AC de teste.

- Tamanho: aceita só 32 bytes. Entradas de 0, 31, 33 e 64 bytes são recusadas com `IllegalArgumentException` (`DigestSignerTest.rejectsDigestsThatAreNot32BytesLong`). No fluxo do selo, o teste registra que o assinante foi chamado uma vez, com 32 bytes.
- Forma de assinar: para RSA PKCS#1 v1.5, o assinante monta a estrutura `DigestInfo` do SHA-256 (prefixo DER `3031300d060960864801650304020105000420` seguido do digest) e aplica a chave com `Signature.getInstance("NONEwithRSA")` do JDK. O resultado é verificável com `SHA256withRSA` sobre os dados originais (`signatureOfTheDigestEqualsSha256WithRsaOverTheData`).
- API do DSS 6.5.1 para assinar a partir de um digest: `AbstractSignatureTokenConnection.signDigest(Digest, SignatureAlgorithm, DSSPrivateKeyEntry)`, no `dss-token`. O teste `signatureEqualsTheSignDigestOfTheDssToken` assina o mesmo digest com o `Pkcs12SignatureToken` do DSS e com o assinante do spike e confere que os bytes são iguais. O spike usa a forma do JDK no assinante para que ele não dependa do DSS; o `dss-token` fica só em escopo de teste.
- Isolamento: uma regra ArchUnit confere que as classes do pacote `signer` só dependem do JDK, das anotações JSpecify e do próprio pacote (`signerClassesDependOnlyOnTheJdk`). A mesma regra aplicada à classe-isca `archfixtures.leakysigner.LeakySigner`, que recebe um `PDDocument`, falha (`isolationRuleRejectsASignerThatOpensPdf`).

### 6. Anotação incremental depois do selo

O DSS detecta a alteração. Com uma anotação de texto acrescentada pelo PDFBox na primeira página, por `saveIncremental`, depois do selo (`SealTest.annotationAddedIncrementallyAfterTheSealIsDetectedByDss`):

- a revisão assinada continua íntegra (assinatura e resumo do `ByteRange` conferem), e o `ByteRange` termina antes do fim do arquivo, ou seja, a assinatura não cobre a revisão final;
- o DSS aponta alteração de objetos depois da assinatura, com uma alteração de anotação;
- com a política padrão do DSS, a alteração restrita pelo /DocMDP sai como aviso ("Document contains changes restricted by /DocMDP dictionary!") e a indicação continua `TOTAL_PASSED`. A política padrão tem `<DocMDP Level="WARN" />`;
- com a mesma política e o /DocMDP em `FAIL`, a indicação passa a `TOTAL_FAILED` com subindicação `FORMAT_FAILURE` e o erro "Document contains changes restricted by /DocMDP dictionary!".

O controle, o mesmo PDF selado sem a anotação, fica sem alteração de objetos, com o `ByteRange` até o fim do arquivo, sem o aviso de /DocMDP e com `TOTAL_PASSED` nas duas políticas.

Conclusão: quem valida o selo (o validador do produto e a autoconferência do selo) precisa usar uma política com `DocMDP` em `FAIL`, ou tratar esse aviso como reprovação. Com a política padrão do DSS, uma alteração posterior não muda a indicação.

Na parte 2, o "/DocMDP em `FAIL`" desta resposta passou a ser a política de validação da plataforma (resposta 12), e o `SealTest` usa esse arquivo. O resultado desta resposta não mudou: controle `TOTAL_PASSED` e anotação `TOTAL_FAILED` com `FORMAT_FAILURE`.

### 7. O pré-selo é extraível do PDF final?

Sim. "Extraível" aqui quer dizer que os bytes exatos do pré-selo podem ser recuperados do PDF final e conferidos por hash contra o SHA-256 declarado no manifesto.

Mecanismo: o pré-selo é prefixo exato do PDF final, porque o manifesto e o selo entram por gravação incremental. `S1Pades.recoverPreSeal` percorre os marcadores `%%EOF` do PDF final e, para cada um, testa o prefixo que termina nele, com e sem a quebra de linha seguinte; devolve o prefixo cujo SHA-256 é o declarado. O hash declarado é lido da última página do próprio PDF final.

- `SealTest.preSealIsRecoverableFromTheSealedPdfAndCheckedByHash`: o hash lido do PDF selado é o do arquivo de pré-selo gravado, e os bytes recuperados são iguais a esse arquivo.
- `SealTest.recoveryFailsWhenAByteOfThePreSealRangeChanges`: com um bit trocado no trecho do pré-selo dentro do PDF selado, nenhum prefixo confere e a recuperação não devolve nada.

### 8. Duas gerações do mesmo pré-selo dão bytes iguais?

Depende da entrada.

- Com a mesma entrada, que já tem `/ID` no trailer, duas gerações deram bytes iguais (`PreSealTest.regeneratingThePreSealFromTheSameBytesRepeatsTheOutput`). Uma conferência manual em dois processos separados, com o mesmo arquivo de entrada, deu o mesmo SHA-256.
- Com uma entrada sem `/ID`, duas gerações deram bytes diferentes, e um manifesto montado sobre a segunda geração declara um hash que não confere com o arquivo gravado da primeira (`regeneratingThePreSealOfAnInputWithoutTrailerIdChangesBytesAndDeclaredHash`).
- Dois documentos novos gerados com o mesmo conteúdo também diferem, e só pelo `/ID` (`newDocumentsDifferOnlyInTheTrailerIdThatPdfboxDerivesFromTheTime`).

Causa: ao gravar um documento sem `/ID`, o `COSWriter` do PDFBox 3.0.8 gera um a partir de `PDDocument.getDocumentId()` ou, sem ele, de `System.currentTimeMillis()`. PDFs recebidos sem `/ID` dão um pré-selo diferente a cada geração. Isso confirma a regra de gravar o pré-selo uma vez e derivar o resto dos bytes gravados. O `PDDocument.setDocumentId(Long)` fixaria o `/ID`, mas o spike não depende disso.

### 9. API de gravação incremental do PDFBox 3.0

Método usado: `PDDocument.saveIncremental(OutputStream)`, no manifesto (`S1Pades.appendManifest`) e na anotação do teste de alteração (`PdfInspection.addTextAnnotationIncrementally`). O documento é aberto com `Loader.loadPDF(byte[])`; o `saveIncremental` copia a entrada sem mudança e acrescenta a revisão nova, com xref próprio e `/Prev` apontando para o anterior.

No PDFBox 3.0.8 as alterações feitas pela API do modelo (`addPage`, `setAnnotations`) são registradas sozinhas. O spike chamou `setNeedToBeUpdated(true)` no catálogo, na árvore de páginas e na página, como se fazia na 2.0; tirando essas chamadas, os testes passaram do mesmo jeito, e a revisão do manifesto trouxe a página nova, o `/Pages` com `/Count 2`, o conteúdo e a fonte. O código final não marca nada à mão. Há também a sobrecarga `saveIncremental(OutputStream, Set<COSDictionary>)`, que o spike não usou. A gravação incremental da assinatura é do próprio DSS.

## Respostas da parte 2

Os testes da parte 2 estão no `LongTermTest`, no `ExpiredSealTest` e no `ValidationPolicyTest`. Cada classe gera a própria AC de teste e o próprio PDF selado no `@BeforeAll`, a partir das funções da parte 1, sem ler arquivo de outra classe. No `LongTermTest` o fluxo inteiro roda no `@BeforeAll` (selo, B-LT, B-LTA), os servidores param no fim dele e os testes só validam offline.

### 10. Carimbo da TSA e extensão para B-LT

Funciona. `S1Pades.extend` chama `PAdESService.extendDocument` com `SignatureLevel.PAdES_BASELINE_LT`, SHA-256 no carimbo, `setTspSource(new OnlineTSPSource(url da TSA local))` e um `CommonCertificateVerifier` com o TrustStore só com a raiz de teste, `OnlineCRLSource` apontado para a LCR local, sem OCSP e sem fonte de AIA. O `OnlineTSPSource` do DSS 6.5.1 pede o carimbo com `certReq` (`TimeStampRequestGenerator.setCertReq(true)`).

Partindo do selo B-B, o DSS acrescenta duas revisões: um carimbo de documento (`/SubFilter /ETSI.RFC3161`), que faz o papel do carimbo de assinatura do B-T, e o dicionário `/DSS`. O `selado.pdf` de teste tem 3 revisões e o B-LT, 5.

`LongTermTest.ltCarriesTheSignatureTimestampAndTheDssDictionaryWithCertificatesAndCrls` confere, lendo o PDF com o PDFBox e o Bouncy Castle:

- o selado é prefixo exato do B-LT;
- o `/DSS` tem os certificados do selo, da intermediária e da TSA, e as LCRs da raiz e da intermediária;
- há um carimbo de documento, com a política `2.999.1.1` da TSA de teste e o certificado da TSA dentro do carimbo (resposta ao `certReq`);
- o DSS reporta o formato `PAdES-BASELINE-LT`.

### 11. Instante do carimbo e instante de validação

O `genTime` do carimbo é o instante do relógio simulado no momento da extensão, lido no token e no relatório do DSS (`timestampGenerationTimeIsTheInjectedClockAndValidationTimeIsTheOneSet`).

O instante de validação é fixado com `SignedDocumentValidator.setValidationTime(Date)`. O teste confere que `DiagnosticData.getValidationDate()` devolve o instante passado. Nenhuma asserção usa a hora real.

Na extensão há dois instantes. O `SignatureRequirementsChecker`, que recusa estender selo vencido ou revogado, usa a data de `PAdESSignatureParameters.bLevel().getSigningDate()`; `S1Pades.extend` a preenche com o instante do relógio simulado. A coleta dos dados de validação usa o `PDFDocumentAnalyzer` que o `PAdESLevelBaselineT` cria, e o instante dele é a hora real (`DefaultDocumentAnalyzer.getValidationTime`, que devolve `new Date()` quando não foi fixado); o `PAdESService` 6.5.1 não oferece como trocar. Por isso o relógio simulado do `SpikePki` parte de duas horas antes da hora real: certificados, LCRs e carimbos ficam válidos e no passado em relação à hora real durante a extensão. O outro motivo é a verificação manual, em que os PDFs são abertos no mesmo dia e precisam de certificados dentro da validade. O motivo está registrado no comentário do `SpikePki`.

### 12. Política de validação da plataforma

Arquivo: `src/test/resources/pades/validation-policy.xml`. É uma cópia do `policy/constraint.xml` do `dss-policy-jaxb` 6.5.1 com estas cinco restrições passadas de `WARN` para `FAIL`, nas restrições da assinatura (`SignatureConstraints`) e nas do carimbo (`Timestamp`):

| Restrição | Política padrão do DSS 6.5.1 | Política do spike |
|---|---|---|
| `DocMDP` | `WARN` | `FAIL` |
| `FieldMDP` | `WARN` | `FAIL` |
| `SigFieldLock` | `WARN` | `FAIL` |
| `UndefinedChanges` | `WARN` | `FAIL` |
| `ByteRangeCollision` | `WARN` | `FAIL` |

O resto é igual ao padrão (por exemplo, `ByteRange`, `PdfSignatureDictionary` e `PdfPageDifference` já estão em `FAIL`, e `PdfAnnotationOverlap` e `PdfVisualDifference` continuam em `WARN`). O `ValidationPolicyTest` compara o arquivo com a política padrão do DSS no classpath, linha a linha: a diferença tem de ser exatamente essas dez linhas, de `WARN` para `FAIL`, e as cinco restrições têm de estar em `FAIL` nas duas seções.

Todas as validações da parte 2 usam essa política, salvo os controles marcados como "política padrão do DSS".

### 13. B-LT e B-LTA não disparam as restrições de alteração

Com a política da plataforma, offline, cinco minutos depois do B-LTA (`ltAndLtaTriggerNoneOfThePdfChangeConstraintsOfThePlatformPolicy`):

```
B-LT:  PAdES-BASELINE-LT,  TOTAL_PASSED, sem subindicação
B-LTA: PAdES-BASELINE-LTA, TOTAL_PASSED, sem subindicação
erros da assinatura e dos carimbos: nenhum
avisos da assinatura: só "The authority info access is not present!"
carimbos de documento: PASSED
/DocMDP: NO_CHANGE_PERMITTED
alterações indefinidas e de anotação: nenhuma
```

O DSS classifica o dicionário `/DSS` e os carimbos de documento acrescentados depois do selo P=1 como extensão, e nenhuma das cinco restrições é acionada. O aviso de AIA vem dos certificados de teste, que não têm a extensão.

### 14. B-LTA incremental sobre o /DocMDP P=1

Funciona. A extensão de B-LT para B-LTA (`SignatureLevel.PAdES_BASELINE_LTA`) acrescenta duas revisões: a atualização do `/DSS` com os dados de validação do primeiro carimbo e um novo carimbo de documento. O B-LTA de teste tem 7 revisões.

`ltaExtensionKeepsTheDocMdpSealIntactAndThePreviousRevisionAsPrefix` confere que o B-LT e o selado são prefixos exatos do B-LTA, que o catálogo continua com /DocMDP P=1, que há dois carimbos de documento e que o DSS segue apontando a assinatura original como íntegra (assinatura criptográfica, resumo do `ByteRange` e `ByteRange` válidos), com `TOTAL_PASSED` e sem aviso de /DocMDP.

Segunda opinião: `qpdf --check` sem erro de sintaxe nem de fluxo no B-LT e no B-LTA. O `pdfsig` (poppler) dá "Signature is Valid" para o selo nos dois, com "Certificate issuer isn't Trusted", e não verifica os carimbos de documento ("Signature Type: unknown").

### 15. Alterações depois do selo reprovam

Com a política da plataforma. Depois do selo B-B, a validação é a da parte 1, com a LCR no loopback (`SealTest.annotationAddedIncrementallyAfterTheSealIsDetectedByDss` e `SealTest.contentAndPageChangesAfterTheSealFailWithThePlatformPolicy`), porque offline o B-B não tem revogação. Depois do B-LT e do B-LTA, a validação é offline (`LongTermTest.annotationContentAndPageChangesAfterTheSealFailWithFormatFailure`).

| Alteração, por gravação incremental do PDFBox | Depois do B-B | Depois do B-LT | Depois do B-LTA |
|---|---|---|---|
| Anotação de texto | `TOTAL_FAILED` / `FORMAT_FAILURE` | `TOTAL_FAILED` / `FORMAT_FAILURE` | `TOTAL_FAILED` / `FORMAT_FAILURE` |
| Texto acrescentado ao conteúdo da primeira página | `TOTAL_FAILED` / `FORMAT_FAILURE` | `TOTAL_FAILED` / `FORMAT_FAILURE` | `TOTAL_FAILED` / `FORMAT_FAILURE` |
| Página acrescentada | `TOTAL_FAILED` / `FORMAT_FAILURE` | `TOTAL_FAILED` / `FORMAT_FAILURE` | `TOTAL_FAILED` / `FORMAT_FAILURE` |
| Controle sem alteração | `TOTAL_PASSED` | `TOTAL_PASSED` | `TOTAL_PASSED` |

Erro do DSS na anotação e no conteúdo: "Document contains changes restricted by /DocMDP dictionary!". Na página acrescentada: "The number of signed pages does not match the number of pages present in the PDF!", e depois do B-LTA os dois carimbos de documento também saem `FAILED` com `FORMAT_FAILURE`. Em todos os casos a revisão assinada continua íntegra; a reprovação vem da alteração posterior. Controle da política: a mesma anotação depois do B-LTA, validada com a política padrão do DSS, dá `TOTAL_PASSED` com o aviso de /DocMDP.

### 16. Validação offline

Configuração (`SpikePki.offlineVerifier`): `CommonCertificateVerifier` com o TrustStore só com a raiz de teste, `setCrlSource(null)`, `setOcspSource(null)`, `setAIASource(null)` e nenhum certificado auxiliar. Antes de validar, o teste para a TSA e o servidor de LCR, e `serversAreStoppedBeforeTheOfflineValidation` confere que os dois endereços recusam conexão.

Resultados (`ltPassesOfflineWithEmbeddedDataAndTheSameFileWithoutThemDoesNot`):

| Arquivo | Indicação | Subindicação | Erros |
|---|---|---|---|
| B-LT | `TOTAL_PASSED` | nenhuma | nenhum |
| O mesmo B-LT cortado antes da revisão do `/DSS` (B-T: selo e carimbo, sem certificados nem LCRs embutidos) | `INDETERMINATE` | `CERTIFICATE_CHAIN_GENERAL_FAILURE` | The certificate validation is not conclusive!; No revocation data found for the certificate! |
| Selo B-B | `INDETERMINATE` | `CERTIFICATE_CHAIN_GENERAL_FAILURE` | os mesmos |

Mutação do controle negativo: o arquivo sem os dados embutidos é o próprio B-LT cortado no `%%EOF` anterior ao `/DSS`. O teste confere que esse prefixo não tem `/DSS` e tem o carimbo. A assinatura continua íntegra nele; o que falta é a revogação.

Cadeia sem AIA: nenhum certificado da AC de teste tem a extensão Authority Information Access, e a validação offline não tem fonte de AIA nem certificado auxiliar. No selo B-B, a intermediária só pode vir da cadeia gravada no CMS pelo `setCertificateChain` do selo, e o DSS monta a cadeia completa (`certificatesHaveNoAiaAndTheChainComesFromThePdf`). Mutação: sem o `setCertificateChain`, esse teste falha. O B-LT ainda passaria nesse caso, porque o carimbo pedido com `certReq` traz a cadeia da TSA, que inclui a intermediária. O `caIssuers` não foi necessário, e o `okei-devtools` não mudou por causa da AIA.

### 17. Validação depois do `nextUpdate` da LCR

A LCR de teste vale 7 dias. Validando o B-LT offline 8 dias depois do carimbo, com as LCRs embutidas já depois do `nextUpdate` (`ltStillPassesOfflineEightDaysLaterAfterTheCrlNextUpdate`):

```
indicação: TOTAL_PASSED, sem subindicação
assinatura e carimbo íntegros; carimbo de documento PASSED
avisos: só o de AIA
```

A hipótese se confirma no DSS 6.5.1: a LCR embutida vencida no instante de validação não muda o resultado do B-LT.

### 18. Validação depois do vencimento do certificado de selo

O `ExpiredSealTest` gera a AC com o selo de um dia de validade, faz o B-LT dentro da validade e valida offline dois dias depois, com as LCRs embutidas ainda no prazo. As folhas do `okei-devtools` (selo e TSA) têm uma só validade, então há dois casos. No segundo, o teste emite pela intermediária de teste um certificado de TSA com a validade da AC (`TsaCertificates`, mesmo perfil do `okei-devtools`).

| Caso | Indicação | Subindicação | Erros |
|---|---|---|---|
| Dentro da validade do selo (controle) | `TOTAL_PASSED` | nenhuma | nenhum |
| Selo e TSA vencidos | `INDETERMINATE` | `OUT_OF_BOUNDS_NOT_REVOKED` | The certificate validation is not conclusive!; The current time is not in the validity range of the signer's certificate!; The best-signature-time is not before the expiration date of the signing certificate!; No long term availability and integrity of validation material is present! |
| Selo vencido, TSA válida | `TOTAL_PASSED` | nenhuma | nenhum |

Nos três casos a assinatura e o carimbo estão íntegros (dados e assinatura do carimbo). Com a TSA vencida, o carimbo também sai `INDETERMINATE` com `OUT_OF_BOUNDS_NOT_REVOKED` ("The past time-stamp validation is not conclusive!"), e o DSS deixa de usá-lo como prova de existência. Com a TSA válida, o carimbo prova que a assinatura existia antes do vencimento do selo e o resultado é `TOTAL_PASSED`. Leitura: o B-LT se sustenta depois do vencimento do selo enquanto o certificado da TSA está válido; depois disso, é o caso do recarimbo (B-LTA) antes do vencimento da TSA.

### 19. Selo revogado e número da LCR

Selo revogado (`revokedSealLtShowsTheRevocationAndIsNotAccepted`): o selo feito com o `seal-revoked.p12` é recusado na extensão pelo verificador padrão do DSS, que lança `AlertException` por certificado revogado. Com o alerta de certificado revogado silencioso só nessa extensão, o B-LT é gravado e a validação offline dá:

```
indicação: INDETERMINATE, subindicação: REVOKED_NO_POE
erros: The certificate validation is not conclusive!; The certificate is revoked!;
  The revocation time is not after best-signature-time!;
  No long term availability and integrity of validation material is present!
revogação do certificado de selo: REVOKED, KEY_COMPROMISE, na data de início da validade do certificado
```

Número da LCR (`crlNumbersGrowPerIssuerAfterThePublisherRestarts`): as LCRs embutidas no B-LTA têm a extensão `cRLNumber`. O teste reinicia o publicador (novo `CrlPublisher`, relógio depois do B-LTA, servidor na mesma porta gravada nos certificados), busca por HTTP as LCRs servidas da raiz e da intermediária e confere que o número de cada emissor é maior que o embutido. Numa execução: raiz e intermediária com 1797044198 embutido e 1797044258 depois do reinício (segundos desde a época do relógio). Mutação: com o `CrlPublisher` anterior, de contador único que recomeça em 1, o teste falha.

### Mutações usadas nos controles da parte 2

| Mutação | Teste que falhou |
|---|---|
| `DocMDP` do carimbo de volta a `WARN` no arquivo da política | os dois do `ValidationPolicyTest` |
| `CrlPublisher` de contador único (versão anterior do `okei-devtools`) | `crlNumbersGrowPerIssuerAfterThePublisherRestarts` |
| Selo sem `setCertificateChain` | `certificatesHaveNoAiaAndTheChainComesFromThePdf` |
| Arquivo sem os dados embutidos (B-LT cortado antes do `/DSS`) | controle dentro de `ltPassesOfflineWithEmbeddedDataAndTheSameFileWithoutThemDoesNot` |
| Política padrão do DSS no lugar da política da plataforma | controle dentro de `annotationContentAndPageChangesAfterTheSealFailWithFormatFailure` |

## Verificação manual

Resultado esperado em todos os casos: integridade do selo e dos carimbos aprovada e identidade não confiável ("íntegro, cadeia não confiável"), porque a raiz de teste e a TSA de teste não estão em nenhuma lista de confiança. Integridade reprovada em qualquer validador é achado e para o spike; no B-LTA, segue a regra da compatibilidade com o /DocMDP P=1 (resposta 14).

### Parte 1: selo B-B

PDF: `target/s1-output/selado.pdf`, gerado pelo `SealTest`, com texto fictício e o certificado de selo da AC de teste.

| Item | Adobe Reader | Validador do ITI |
|---|---|---|
| Versão ou data | pendente | pendente |
| Integridade | pendente | pendente |
| Identidade e confiança | pendente | pendente |
| Certificação (/DocMDP P=1) | pendente | não se aplica |

### Parte 2: B-LT e B-LTA

PDFs: `target/s1-output/selado-lt.pdf` e `target/s1-output/selado-lta.pdf`, gerados pelo `LongTermTest`, e `selado-lta-com-anotacao.pdf` como controle de reprovação. O hash do pré-selo contido neles está em `pre-selo-lt.sha256`.

| Item | B-LT no Adobe Reader | B-LTA no Adobe Reader | B-LT no ITI | B-LTA no ITI |
|---|---|---|---|---|
| Versão ou data | pendente | pendente | pendente | pendente |
| Integridade do selo | pendente | pendente | pendente | pendente |
| Carimbos de documento | pendente | pendente | pendente | pendente |
| Identidade e confiança | pendente | pendente | pendente | pendente |
| Certificação (/DocMDP P=1) | pendente | pendente | não se aplica | não se aplica |

## Conclusão sobre o /DocMDP P=1 com B-LT e B-LTA

Pelo DSS 6.5.1, com a política de validação da plataforma e validação offline, o selo com /DocMDP P=1 comporta a extensão para B-LT e a extensão incremental para B-LTA: as duas preservam os bytes das revisões anteriores, o DSS trata o `/DSS` e os carimbos de documento como extensão, nenhuma das cinco restrições de alteração é acionada e o resultado é `TOTAL_PASSED`. Anotação, mudança de conteúdo e página acrescentada depois do selo, do B-LT ou do B-LTA reprovam com `TOTAL_FAILED` e `FORMAT_FAILURE`. Nenhum validador automatizado reprovou o conjunto. A conclusão fica sujeita à verificação manual no Adobe Reader, pendente.
