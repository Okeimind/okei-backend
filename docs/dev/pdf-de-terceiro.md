# PDF de terceiro

Um PDF enviado por alguém de fora é entrada hostil. Aberto sem limite, um arquivo de 300 bytes a 500 KB derruba o processo por falta de memória. O pacote `shared.pdf` abre esse arquivo com limites.

## Como abrir

`BoundedPdf.open` recebe o conteúdo por leitura de acesso aleatório, os `PdfLimits` e o cache de fluxos do PDFBox e o `NameCleanup`, e devolve o documento aberto. `checkWholeFile` confere o arquivo inteiro e é a conferência de entrada. Use `try` com recursos: o documento aberto segura a limpeza descrita abaixo.

O pacote depende só do JDK e do PDFBox e não escreve log, para poder rodar num processo filho. Na aplicação, os loggers do PDFBox e do FontBox ficam desligados, porque citam trechos do arquivo.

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

`PdfLimits` tem o teto de páginas, de objetos indiretos, de valores lidos, de bytes decodificados por fluxo e somados, de filtros encadeados e de aninhamento. O valor igual ao teto passa. As entradas da tabela e os objetos de um fluxo também não passam do tamanho do arquivo em bytes, e os números da tabela em fluxo (`/W`, `/Index` e `/Size`) precisam bater entre si. As páginas são contadas pelo percurso da árvore, sem usar o `/Count`.

Os limites valem também na leitura tardia. O PDFBox lê objetos sob demanda, e qualquer uso do documento pode sair com `PdfRefusedException`. Reserve 256 MiB de heap para cada documento aberto ao mesmo tempo: com o teto de um milhão de valores, o pior arquivo aceito que foi medido, de dicionários vazios, esgota 160 MiB e abre com 192 MiB.

O que os limites não cobrem:

- Os pixels das imagens DCT, JPX, JBIG2 e CCITT, que não são decodificadas aqui.
- O trabalho repetido: um fluxo desenhado mil vezes conta uma vez. O limite de tempo é de quem usa o documento.
- Um arquivo que explore um caminho do PDFBox que ninguém conhece ainda. Ele pode derrubar a instância.

## Um documento, uma abertura

A leitura é estrita e o arquivo é aberto uma vez só. O modo tolerante, padrão do `Loader` do PDFBox, procura no corpo do arquivo o objeto que falta na tabela. Um arquivo pode então passar limpo na leitura estrita e mostrar outro texto, um JavaScript ou um anexo num leitor tolerante. Conferir de um jeito e abrir de outro deixa essa porta aberta; por isso quem precisa do documento usa o que já foi aberto.

Pela mesma razão, a referência a um objeto do corpo que falta na tabela é recusada. A referência a um objeto que não existe em lugar nenhum vale nulo, como manda o formato.

Também são recusados os arquivos que leitores comuns mostram de formas diferentes:

- qualquer coisa além do número, do `%%EOF` e de espaço do último `startxref` em diante;
- o número de objeto repetido num fluxo de objetos, ou em dois fluxos de objetos da mesma revisão;
- o `/Length` que não bate com o fluxo. O PDFBox procuraria o fim no conteúdo, mesmo no modo estrito.

Há uma tolerância. Um gerador conhecido omite o `endobj` de um objeto, e o arquivo é aceito quando, depois do valor completo, só há espaço ou comentário até o cabeçalho do objeto seguinte ou a tabela, na posição exata que a tabela ou o `startxref` diz. Com qualquer outra coisa no meio, é recusado. Uma tolerância nova entra do mesmo jeito, com nome e teste, e nunca pelo modo tolerante da biblioteca.

## Memória dos nomes

O PDFBox guarda num mapa estático cada nome que lê e nunca o esvazia. Sem limpeza, 200 arquivos com 20 mil nomes próprios cada deixam 579 MiB presos, aceitos ou recusados.

O mapa é limpo quando o último documento aberto fecha. Com carga contínua esse instante pode não chegar: passado o volume de nomes do `NameCleanup`, a limpeza fica pendente e as aberturas novas esperam os documentos em curso, até o prazo dele. O nome repetido num arquivo conta uma vez. Vencido o prazo, a abertura sai com `PdfBusyException`, que não diz nada sobre o arquivo: o chamador responde que está ocupado e o cliente tenta de novo. A abertura nunca segue sem a limpeza. `BoundedPdf.nameMemory` devolve os documentos abertos, o volume lido desde a última limpeza e quantas houve. A revisão de um arquivo já aberto entra por `openInside`, que não espera: a limpeza pendente depende do fechamento do primeiro documento.

## Trocar a versão do PDFBox

A proteção usa métodos `protected` da biblioteca. O `PdfBoxExtensionPointsTest` prende a versão conferida e quebra de propósito quando ela muda. Antes de trocar o número, rode o `PdfMemoryTest`, que abre as bombas de verdade num processo filho, e leia no fonte se todo fluxo, todo valor e todo nome ainda passam pelos métodos que o `BoundedPdfParser` redefine.
