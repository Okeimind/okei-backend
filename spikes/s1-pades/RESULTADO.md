# Resultado do spike S1, parte 1

Escopo desta parte: pré-selo, página de manifesto, selo PAdES com /DocMDP P=1 por assinatura externa, validação de integridade pelo DSS e detecção de alteração depois do selo. Carimbo do tempo, revogação, B-LT, B-LTA e validação offline ficam para a parte 2.

Os testes citados estão em `src/test/java/io/github/okeimind/spikes/s1/` e rodam com `./mvnw -B -f spikes/s1-pades/pom.xml verify` (ver o [README](README.md)).

## Ambiente

| Item | Versão |
|---|---|
| JDK | 25.0.5.1 |
| Maven | 3.9.16, pelo wrapper |
| Apache PDFBox | 3.0.8 |
| EU DSS | 6.5.1 (`dss-pades-pdfbox`, com `dss-cms-object`) |
| Bouncy Castle | 1.87 |
| AC de teste | `okei-devtools`: raiz, intermediária e selo RSA 3072 com SHA-256, "TESTE" no titular |

## Respostas

### 1. O PDFBox 3.0.8 e o DSS 6.5.1 rodam no JDK 25?

Sim. O `PreSealTest.runsPdfbox308OnJdk25` confere o JDK 25 e a versão 3.0.8 do PDFBox em execução, e os demais testes usam o DSS 6.5.1 no mesmo JDK. Único ajuste: o DSS 6.5.1 exige escolher a implementação de CMS. Sem `dss-cms-object` ou `dss-cms-stream` no classpath, o `getDataToSign` falha com "No implementation found for CMSGenerator". O spike usa o `dss-cms-object`.

### 2. Pré-selo gravado uma vez, com SHA-256 registrado

Funciona. O pré-selo é o documento original com a imagem de assinatura e a legenda desenhadas na primeira página, regravado por inteiro pelo PDFBox (`PDDocument.save`). O teste grava os bytes uma vez (`CREATE_NEW`), lê o arquivo de volta e registra o SHA-256 dele (`PreSealTest.storesThePreSealOnceAndRecordsItsSha256`).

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

## Verificação manual

PDF verificado: `target/s1-output/selado.pdf`, gerado pelo `SealTest`, com texto fictício e o certificado de selo da AC de teste. Resultado esperado nos dois validadores: integridade aprovada e identidade não confiável, porque a raiz de teste não está em nenhuma lista de confiança.

### Adobe Reader

Pendente.

| Item | Resultado |
|---|---|
| Versão do Reader | pendente |
| Integridade | pendente |
| Identidade e confiança | pendente |
| Certificação (/DocMDP P=1) | pendente |

### Validador do ITI

Pendente.

| Item | Resultado |
|---|---|
| Versão ou data do validador | pendente |
| Integridade | pendente |
| Identidade e confiança | pendente |

Integridade reprovada em qualquer um dos dois é achado e para o spike.

## O que fica para a parte 2

- Carimbo do tempo, LCR e OCSP no PDF (B-LT) e recarimbo (B-LTA) sobre um selo com /DocMDP P=1. A parte 1 mostra que o DSS assina e valida o P=1 em B-B; a compatibilidade do P=1 com o acréscimo de DSS e de carimbo de documento ainda não foi testada.
- Validação offline.
