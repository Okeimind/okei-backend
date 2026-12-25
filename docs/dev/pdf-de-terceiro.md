# PDF de terceiro

Um PDF enviado por alguém de fora é entrada hostil. Aberto sem limite, um arquivo de 300 bytes a 500 KB derruba o processo por falta de memória. O pacote `shared.pdf` abre esse arquivo com limites.

## Como abrir

Todo PDF de terceiro entra pela `PdfGate`, do pacote `shared.pdf.gate`, que existe nos papéis `api`, `seal` e `validator`. O arquivo é aberto uma vez, e quem precisa do conteúdo usa o documento que ela devolve.

```java
try (PdfIntake intake = PdfIntake.toTempFile(maxBytes)) {
  storage.copyTo(intake.output());
  try (PdfUse use = gate.enter();
      CheckedPdf pdf = use.admit(intake, ceilings)) {
    pdf.document(); // o PDDocument, com os limites valendo
    pdf.sha256();
  }
}
```

| Entrada | Para | O que faz |
|---|---|---|
| `admit` | Todo arquivo que chega de fora | Abre e percorre o arquivo inteiro |
| `reopen` | O arquivo que já passou por `admit` | Exige o mesmo SHA-256, abre com os mesmos limites e pula o percurso |
| `openProduced` | O PDF que a plataforma gerou de um documento do mesmo uso | Abre com os mesmos limites e pula o percurso |
| `CheckedPdf.openRevision` | A revisão que uma assinatura cobre | Abre os primeiros bytes do mesmo arquivo e os percorre inteiros, porque um objeto que só a revisão antiga usa não aparece no documento final |

Um `PdfUse` ocupa uma vaga até fechar e abre um documento por vez. `PdfUse`, `CheckedPdf` e a revisão são abertos com `try` com recursos.

O conteúdo fica num arquivo temporário só do dono, que perde o nome no disco logo ao ser criado e some no fechamento ou na queda do processo. `PdfIntake.inMemory` é só para o envio público do `validator`, que já chega na memória, e para o PDF que o `seal` produz. `CheckedPdf.source` lê trechos dos bytes, para copiar ou resumir, e nunca devolve o arquivo inteiro.

O `PdfGateRuleTest` recusa quem abre PDF por outro caminho, quem usa `reopen`, `openProduced` ou a memória fora da lista, quem abre sem `try` e o tratador do `worker` que chega ao PDFBox.

O pacote `shared.pdf` abaixo da porta depende só do JDK e do PDFBox e não escreve log, para poder rodar num processo filho. Na aplicação, os loggers do PDFBox e do FontBox ficam desligados, porque citam trechos do arquivo.

## Configuração

Fora do modo local todas são obrigatórias nos três papéis, sem valor padrão, e a subida recusa a que faltar ou sair da faixa.

| Propriedade | Faixa | O que é |
|---|---|---|
| `okei.pdf.max-values` | 10.000 a 2.000.000 | Valores lidos por arquivo. Use 1.000.000 em produção |
| `okei.pdf.name-cleanup-volume` | 1 MB a 64 MB | Nomes lidos desde a última limpeza que a deixam pendente |
| `okei.pdf.longest-wait` | 1 ms a 5 s | Quanto uma abertura espera a limpeza pendente |
| `okei.pdf.open-documents` | 1 ou mais | Usos ao mesmo tempo. Use 2 em `api` e `validator`; em `seal`, o número de jobs de selo simultâneos |
| `okei.pdf.reserved-heap` | 1 MB a 1 TB | Heap que o papel precisa para todo o resto |

A subida também exige que a heap do processo (`-Xmx`) comporte `reserved-heap` mais a heap de cada uso: 256 MiB em `api` e 384 MiB em `seal` e `validator`, que abrem uma revisão junto com o documento. Os outros limites do arquivo (`PdfCeilings`) vêm de quem chama.

## Quando está ocupada

`enter` recusa na hora, sem fila, se não há vaga. `admit` e as outras aberturas recusam se a limpeza dos nomes demorou mais que o prazo. Nos dois casos sai `PdfBusyException`, que não diz nada sobre o arquivo: a rota responde `503` com `Retry-After`, e o job tenta de novo.

| Métrica | O que mostra |
|---|---|
| `okei.pdf.documents.open` | PDFs abertos no processo |
| `okei.pdf.names.retained` | Volume dos nomes lidos desde a última limpeza |
| `okei.pdf.names.cleanup.pending` | 1 enquanto a limpeza espera os PDFs abertos |
| `okei.pdf.names.cleanups` | Limpezas feitas |
| `okei.pdf.gate.wait` | Aberturas que esperaram a limpeza e por quanto tempo |
| `okei.pdf.gate.refusals` | Recusas por ocupação, com `reason` igual a `permits` ou `cleanup` |

## O que é recusado

| Motivo | Quando |
|---|---|
| `NOT_PDF` | O arquivo não começa por `%PDF-` no primeiro byte |
| `MALFORMED` | A estrutura não segue o formato, ou só abriria com reparo |
| `ENCRYPTED` | Há `/Encrypt`, com ou sem senha de abertura; nenhuma senha é tentada |
| `LIMIT_EXCEEDED` | A leitura passou de um limite |
| `HIDDEN_OBJECT` | Uma referência aponta para objeto que está no corpo do arquivo e falta na tabela de referências |
| `INTERRUPTED` | A thread que lia foi interrompida |

A `PdfRefusedException` leva só o motivo. A exceção do PDFBox nunca vai junto.

## Limites

O PDFBox descomprime a tabela de referências e os fluxos de objetos direto no heap, fora do cache limitado, e reserva a linha do preditor pelo número escrito no arquivo. Por isso cada fluxo é decodificado antes com a saída contada e descartada, e só depois chega à biblioteca.

`PdfCeilings`, somado ao teto de valores da porta, dá o teto de páginas, de objetos indiretos, de valores lidos, de bytes decodificados por fluxo e somados, de filtros encadeados e de aninhamento. O valor igual ao teto passa. As entradas da tabela e os objetos de um fluxo também não passam do tamanho do arquivo em bytes, e os números da tabela em fluxo (`/W`, `/Index` e `/Size`) precisam bater entre si. As páginas são contadas pelo percurso da árvore, sem usar o `/Count`.

Os limites valem também na leitura tardia. O PDFBox lê objetos sob demanda, e qualquer uso do documento pode sair com `PdfRefusedException`. Com o teto de um milhão de valores, o pior arquivo aceito que foi medido, de dicionários vazios, esgota 160 MiB e abre com 192 MiB. Com uma revisão dele aberta ao mesmo tempo, esgota 256 MiB e abre com 384 MiB.

O que os limites não cobrem:

- Os pixels das imagens DCT, JPX, JBIG2 e CCITT, que não são decodificadas aqui.
- O trabalho repetido: um fluxo desenhado mil vezes conta uma vez. O limite de tempo é de quem usa o documento.
- Um arquivo que explore um caminho do PDFBox que ninguém conhece ainda. Ele pode derrubar a instância. Nenhum dado se perde, e o orquestrador a sobe de novo.

## Um documento, uma abertura

A leitura é estrita e o arquivo é aberto uma vez só. O modo tolerante, padrão do `Loader` do PDFBox, procura no corpo do arquivo o objeto que falta na tabela. Um arquivo pode então passar limpo na leitura estrita e mostrar outro texto, um JavaScript ou um anexo num leitor tolerante. Conferir de um jeito e abrir de outro deixa essa porta aberta; por isso não existe "conferir e abrir de novo".

Pela mesma razão, a referência a um objeto do corpo que falta na tabela é recusada. A referência a um objeto que não existe em lugar nenhum vale nulo, como manda o formato.

Também são recusados os arquivos que leitores comuns mostram de formas diferentes:

- qualquer coisa além do número, do `%%EOF` e de espaço do último `startxref` em diante;
- o número de objeto listado duas vezes na mesma tabela de referências, ou com duas gerações no arquivo;
- o número de objeto repetido num fluxo de objetos, ou em dois fluxos de objetos da mesma revisão;
- o `/Length` que não bate com o fluxo. O PDFBox procuraria o fim no conteúdo, mesmo no modo estrito.

O PDFBox procura o último `startxref` nos 2 KB finais do arquivo. Mais do que isso de espaço depois do `%%EOF` também é recusa.

Há uma tolerância. Um gerador conhecido omite o `endobj` de um objeto, e o arquivo é aceito quando, depois do valor completo, só há espaço ou comentário até o cabeçalho do objeto seguinte ou a tabela, na posição exata que a tabela ou o `startxref` diz. Com qualquer outra coisa no meio, é recusado. Uma tolerância nova entra do mesmo jeito, com nome e teste, e nunca pelo modo tolerante da biblioteca.

## Quantos arquivos legítimos são recusados

A medida usa um corpus fora do repositório, de arquivos gerados para isso com conteúdo inventado e de PDFs que já vêm com o sistema operacional. Toda recusa é lida e classificada, e a de um produtor que os clientes usam precisa virar tolerância com nome ou limite escrito aqui.

| Origem | Arquivos | Recusados |
|---|---|---|
| Três bibliotecas de PDF em JavaScript, com texto, imagem, formulário, junção e página que é uma foto | 75 | 0 |
| Impressão para PDF de dois navegadores | 50 | 0 |
| Impressão do sistema operacional, de texto formatado, de texto puro e de imagem | 75 | 0 |
| Conversor que reescreve o PDF do navegador | 25 | 0 |
| PDFs que vêm com o sistema operacional e com aplicativos | 809 | 1 |

O recusado é um ícone de 676 bytes cujo `startxref` aponta para dentro do conteúdo. A regra do objeto que falta na tabela não recusou nenhum. Os arquivos gerados têm de 1 a 162 páginas.

A digitalização por aplicativo de celular e por scanner de mesa ainda não foi medida, nem o PDF exportado por editor de texto e planilha instalados: falta amostra.

Para repetir, aponte `-Dokei.pdf.corpus` para um diretório com um subdiretório por produtor e rode o `DifferentialCorpusIT`. Ele abre cada arquivo pelas duas entradas, compara o conteúdo, escreve `relatorio.tsv` e falha com uma recusa que não esteja em `classificacao.tsv`.

## Memória dos nomes

O PDFBox guarda num mapa estático cada nome que lê e nunca o esvazia. Sem limpeza, 200 arquivos com 20 mil nomes próprios cada deixam 579 MiB presos, aceitos ou recusados.

O mapa é limpo quando o último documento aberto fecha. Com carga contínua esse instante pode não chegar: passado o volume configurado, a limpeza fica pendente e as aberturas novas esperam os documentos em curso, até o prazo. O nome repetido num arquivo conta uma vez. Vencido o prazo, a abertura é recusada. Ela nunca segue sem a limpeza. A revisão de um arquivo já aberto não espera, porque a limpeza depende do fechamento dele.

## Trocar a versão do PDFBox

A proteção usa métodos `protected` da biblioteca. O `PdfBoxExtensionPointsTest` prende a versão conferida e quebra de propósito quando ela muda. Antes de trocar o número, rode o `PdfSixBombsIT`, que abre as bombas de verdade num processo filho, e o `DifferentialCorpusIT` com um corpus, e leia no fonte se todo fluxo, todo valor e todo nome ainda passam pelos métodos que o `BoundedPdfParser` redefine.
