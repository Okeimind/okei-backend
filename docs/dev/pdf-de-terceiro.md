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
| `okei.pdf.max-memory` | 16 MB a 160 MB | Heap que os valores de um arquivo podem ocupar, estimada durante a leitura. Use 160 MB em produção |
| `okei.pdf.max-values` | 10.000 a 10.000.000 | Valores lidos por arquivo, para limitar o tempo. Use 5.000.000 em produção |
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
| `HIDDEN_OBJECT` | Uma referência aponta para objeto que está no corpo do arquivo e falta na tabela de referências, ou para objeto que uma revisão liberou |
| `INTERRUPTED` | A thread que lia foi interrompida |

A `PdfRefusedException` leva só o motivo. A exceção do PDFBox nunca vai junto.

## Limites

O PDFBox descomprime a tabela de referências e os fluxos de objetos direto no heap, fora do cache limitado, e reserva a linha do preditor pelo número escrito no arquivo. Por isso cada fluxo é decodificado antes com a saída contada e descartada, e só depois chega à biblioteca. A linha da tabela de referências em fluxo também tem o tamanho que o arquivo escreve, e o teto de 20 bytes é conferido antes de reservá-la.

`PdfCeilings`, somado aos tetos de memória e de valores da porta, dá o teto de páginas, de objetos indiretos, de bytes decodificados por fluxo e somados, de filtros encadeados e de aninhamento. O valor igual ao teto passa. As entradas da tabela e os objetos de um fluxo também não passam do tamanho do arquivo em bytes, e os números da tabela em fluxo (`/W`, `/Index` e `/Size`) precisam bater entre si. As páginas são contadas pelo percurso da árvore, sem usar o `/Count`.

A memória é estimada valor a valor, antes de cada um ser criado. Vetor, dicionário, entrada de dicionário, número, texto, nome, objeto e fluxo somam um custo fixo pelo tipo, e o texto soma também o tamanho. O nome repetido e a referência a um objeto da tabela custam só o lugar que tomam. Os custos ficam no `ValueBudget` e são maiores que o tamanho real medido. O `PdfMemoryEstimateIT` monta, para cada tipo, o arquivo que enche o teto só com ele e o abre com 224 MiB de heap; o mesmo arquivo com uma revisão aberta junto passa com 352 MiB. Os 32 MiB que faltam para o piso são a parte de cada uso nos nomes que esperam a limpeza.

A quantidade de valores e a de objetos só limitam o tempo: quem recusa pelo tamanho é a memória. Use 300.000 objetos em produção; com 100.000, uma tabela marcada de 108 mil objetos seria recusada com 126 MB. Treze milhões de números de um algarismo, o que cabe num arquivo de 25 MB, abrem em menos de 3 segundos.

Os limites valem também na leitura tardia. O PDFBox lê objetos sob demanda, e qualquer uso do documento pode sair com `PdfRefusedException`.

O que os limites não cobrem:

- Os pixels das imagens DCT, JPX, JBIG2 e CCITT, que não são decodificadas aqui.
- O trabalho repetido: um fluxo desenhado mil vezes conta uma vez. O limite de tempo é de quem usa o documento.
- Um arquivo que explore um caminho do PDFBox que ninguém conhece ainda. Ele pode derrubar a instância. Nenhum dado se perde, e o orquestrador a sobe de novo.

## Um documento, uma abertura

A leitura é estrita e o arquivo é aberto uma vez só. O modo tolerante, padrão do `Loader` do PDFBox, procura no corpo do arquivo o objeto que falta na tabela. Um arquivo pode então passar limpo na leitura estrita e mostrar outro texto, um JavaScript ou um anexo num leitor tolerante. Conferir de um jeito e abrir de outro deixa essa porta aberta; por isso não existe "conferir e abrir de novo".

Pela mesma razão, a referência a um objeto do corpo que falta na tabela é recusada. A referência a um objeto que não existe em lugar nenhum vale nulo, como manda o formato.

O objeto que uma revisão marcou como livre e que outro ainda referencia também vale nulo no formato, mas o PDFBox e outros leitores mostram o conteúdo antigo. O arquivo é recusado com o mesmo motivo quando a referência vem de algo que muda o que se vê, o que se executa ou o que se assina: páginas, anotações e as aparências delas, ações, qualquer entrada do catálogo e, no formulário, tudo menos a lista de campos. O campo de assinatura liberado é recusado sempre. Os objetos de um fluxo de objetos liberado contam como liberados.

Alguns editores deixam essa referência ao apagar um link ou um campo. Por isso ela é aceita, e lida como nulo, quando vem só:

- da árvore de estrutura, inclusive pelo `/SE` de um item do sumário;
- da lista de um campo que não é de assinatura, no `/Fields` ou no `/Kids`.

Nesses dois casos os leitores divergem, sem mudar o que é desenhado nem o que é assinado. `CheckedPdf.freedObjects` devolve o conteúdo antigo só para a conferência de conteúdo ativo, porque um leitor que siga o objeto antigo executaria a ação dele. O `PdfGateRuleTest` recusa qualquer outro uso.

Também são recusados os arquivos que leitores comuns mostram de formas diferentes:

- qualquer byte fora da forma da norma no trecho que decide qual objeto se vê, descrito abaixo;
- o objeto com erro de sintaxe: dicionário ou vetor mal fechado, chave sem valor, valor sem chave, palavra solta, número ou nome mal escrito, `N G obj` sem espaço entre os números. Vale para todo objeto que a porta lê, também dentro de um fluxo de objetos. Há leitor que, com um dicionário quebrado, refaz a tabela pelo corpo do arquivo e mostra uma página que a tabela não cita;
- o número de objeto listado duas vezes na mesma tabela de referências, ou com duas gerações no arquivo;
- o número de objeto repetido num fluxo de objetos, ou em dois fluxos de objetos da mesma revisão;
- o fluxo de objetos em que dois objetos começam no mesmo lugar ou um entra no outro. O PDFBox leria um deles como nulo. As posições fora de ordem, sem sobreposição, são aceitas;
- o objeto que a tabela põe num fluxo que não o tem, ou em outro lugar dele;
- a tabela de referências em fluxo cujo `/Prev` aponta para uma tabela em texto. Há leitor que abandona a tabela nova e mostra a revisão antiga. O contrário, tabela em texto sobre tabela em fluxo, é aceito;
- o arquivo híbrido, com tabela em texto e `/XRefStm`, em que a tabela em texto cita, livre ou em uso, um número que a tabela em fluxo da mesma seção define, ou que tem uma tabela em fluxo numa revisão mais antiga. Nos dois casos há leitores que mostram páginas diferentes. É aceita a forma com a seção em texto vazia (`xref 0 0`). O limite atinge também o arquivo que marca como livre, na mesma seção, o objeto que só a tabela em fluxo define, para os leitores antigos; nenhum gerador medido escreve arquivo híbrido, e os editores de texto e de planilha comuns ainda não foram medidos;
- a última revisão sem `/Root`. O PDFBox usaria a raiz de uma revisão antiga;
- a revisão cujo dicionário não traz `/Size` como inteiro escrito nele, ou traz `/Prev` que não seja inteiro maior que zero ou `/Root` que não seja referência, e a tabela em fluxo sem `/Type /XRef`. Há leitor que, com uma dessas chaves torta, refaz a tabela pelo corpo do arquivo. `/Filter null` na tabela em fluxo também recusa: há leitor que não abre;
- a árvore de páginas com nó sem o `/Type` certo, com `/Parent` ausente ou de outro nó, com `/Parent` na raiz, ou com `/Count` diferente do número de páginas que há abaixo. Conforme o caso, há leitor que não abre o arquivo ou não mostra a página;
- a tabela de referências em fluxo e o fluxo de objetos cuja compressão está danificada ou acaba antes da marca de fim, e a tabela com menos entradas do que declara. O PDFBox ficaria com a parte lida, e outros leitores refazem a tabela pelo corpo do arquivo;
- a tabela de referências em fluxo com um número que não cabe em 31 bits em `/W`, `/Index`, `/Size` ou `/XRefStm`, com campo de mais de 8 bytes ou com tipo de entrada fora de 0, 1 e 2. Com o campo mais largo, há leitor que abandona a tabela nova e mostra a revisão antiga, e outro que não abre o arquivo;
- a entrada que o PDFBox lê de um jeito diferente do que está escrito. A porta lê cada entrada por conta própria, sem cortar nenhum número, e compara com a do PDFBox: número, geração e posição, ou fluxo e índice;
- o `/Length` que não bate com o fluxo. O PDFBox procuraria o fim no conteúdo, mesmo no modo estrito.

O dano no conteúdo de uma página ou na fonte não muda qual objeto se vê, e a porta não o confere: cada leitor pode mostrar a página com partes a menos, ou vazia. Por isso a compressão danificada nesse conteúdo não recusa o arquivo, nem a soma de verificação errada ou ausente em nenhum fluxo: há gerador comum que a escreve errada, e os leitores mostram o mesmo conteúdo.

O trecho que decide vai, em cada revisão, da tabela de referências ao `%%EOF`:

- a tabela em texto: `xref` numa linha, cada faixa com dois números separados por um espaço, e cada entrada com dez algarismos, cinco algarismos e `n` ou `f`, em 20 bytes;
- `trailer` e o dicionário dele;
- a tabela em fluxo: `N G obj`, o dicionário, `stream` seguido de LF ou de CR e LF, os bytes do `/Length`, `endstream` e `endobj`;
- `startxref` no começo de uma linha, o número em outra e `%%EOF` em outra. O último é o fim de uma seção que a porta leu.

No trecho não cabem comentário nem byte nulo. São aceitas quatro formas, e quatro leitores mostraram a mesma página nelas: a entrada de 19 bytes, com um LF só; um espaço no fim da linha da faixa; entre o dicionário do `trailer` e o `startxref`, linhas de comentário com letras, algarismos e espaços; e, depois do último `%%EOF`, até 512 bytes em branco. Só nesse fim o byte nulo conta como branco, para o arquivo completado com zeros. As três primeiras aparecem em arquivos legítimos do corpus; a última não apareceu, e foi aceita só pela medida dos leitores. A forma nova só entra com a medida em arquivo com uma página-isca. O `ReaderAgreementTest` traz as medidas.

Dentro de um fluxo de objetos, o que sobra depois do valor é aceito, porque cada objeto é lido pela posição que o cabeçalho do fluxo diz.

No nome, o byte de 0x80 a 0xFF pode vir escrito direto, sem o `#`: a norma só recomenda a troca, e, nos arquivos com página-isca, nenhum dos quatro leitores mostrou a isca. Nenhum arquivo legítimo do corpus tem essa forma. O byte de controle e o 0x7F continuam recusados.

No corpo do arquivo há mais uma tolerância. Um gerador conhecido omite o `endobj` de um objeto, e o arquivo é aceito quando, depois do valor completo, só há espaço ou comentário até o cabeçalho do objeto seguinte ou a tabela, na posição exata que a tabela ou o `startxref` diz. Com qualquer outra coisa no meio, é recusado. Toda tolerância nova, no trecho ou no corpo, entra com nome e teste, e nunca pelo modo tolerante da biblioteca.

## Quantos arquivos legítimos são recusados

A medida usa um corpus fora do repositório, de arquivos gerados para isso com conteúdo inventado e de PDFs que já vêm com o sistema operacional. Toda recusa é lida e classificada, e a de um produtor que os clientes usam precisa virar tolerância com nome ou limite escrito aqui.

| Origem | Arquivos | Recusados |
|---|---|---|
| Três bibliotecas de PDF em JavaScript, com texto, imagem, formulário, junção e página que é uma foto | 89 | 0 |
| Impressão para PDF de dois navegadores | 64 | 1 |
| Impressão do sistema operacional, de texto formatado, de texto puro e de imagem | 77 | 0 |
| Conversor que reescreve o PDF do navegador | 27 | 0 |
| PDFs que vêm com o sistema operacional e com aplicativos | 809 | 1 |

Cada produtor tem também os documentos grandes que consegue gerar: tabela de 8 colunas com 2.800 e 5.600 linhas, documento marcado para acessibilidade, formulário com 1.000 a 2.000 campos e documento de mais de 400 páginas. Alguns têm medida parcial. A impressão de texto formatado do sistema não terminou a tabela nem o documento longo, e o maior dela tem 120 páginas; a de texto puro e a de imagem não geram tabela marcada nem formulário.

O recusado do sistema é um ícone de 676 bytes cujo `startxref` aponta para dentro do conteúdo. A regra do objeto que falta na tabela, a do número repetido, a da compressão danificada e a da sintaxe não recusaram nenhum.

O recusado do navegador é uma tabela marcada para acessibilidade, com 24 MB, 159 mil objetos e 4,3 milhões de valores, que ocuparia 261 MB. O motivo é `LIMIT_EXCEEDED`, e quem responde ao cliente diz que o documento é complexo demais, nunca que o arquivo é inválido. A saída é imprimir sem a marcação de acessibilidade ou dividir o documento.

O que pesa é a quantidade de objetos e o tamanho de cada um, e não a de linhas, porque cada produtor marca a tabela de um jeito. Com 8 colunas:

| Tabela marcada | Objetos por linha | Memória por objeto | Total | Resultado |
|---|---|---|---|---|
| Navegador, 5.600 linhas | 17 | 1,7 KB | 96 mil objetos, 157 MB | Aceita |
| Navegador, 9.300 linhas | 17 | 1,7 KB | 159 mil objetos, 261 MB | Recusada |
| Biblioteca, 12.000 linhas | 9 | 1,2 KB | 108 mil objetos, 126 MB | Aceita |

O navegador escreve dois objetos por célula, e a biblioteca, um. Sem a marcação, a tabela de 5.600 linhas do navegador ocupa 0,4 MB e a de 9.300 ocupa 0,6 MB: as duas são aceitas.

A referência a objeto liberado não apareceu em nenhum desses arquivos. Para medi-la, 43 arquivos foram salvos por duas ferramentas de edição que acrescentam uma revisão, com links, anotações, campos e opções criados ou apagados. Só é recusado o que teve o campo de assinatura apagado.

A digitalização por aplicativo de celular e por scanner de mesa ainda não foi medida, nem o PDF exportado por editor de texto e planilha instalados: falta amostra.

Para repetir, aponte `-Dokei.pdf.corpus` para um diretório com um subdiretório por produtor e rode o `DifferentialCorpusIT`. Ele abre cada arquivo pelas duas entradas, compara o conteúdo, escreve `relatorio.tsv` e falha com uma recusa que não esteja em `classificacao.tsv`.

## Memória dos nomes

O PDFBox guarda num mapa estático cada nome que lê e nunca o esvazia. Sem limpeza, 200 arquivos com 20 mil nomes próprios cada deixam 579 MiB presos, aceitos ou recusados.

O mapa é limpo quando o último documento aberto fecha. Com carga contínua esse instante pode não chegar: passado o volume configurado, a limpeza fica pendente e as aberturas novas esperam os documentos em curso, até o prazo. O nome repetido num arquivo conta uma vez. Vencido o prazo, a abertura é recusada. Ela nunca segue sem a limpeza. A revisão de um arquivo já aberto não espera, porque a limpeza depende do fechamento dele.

## Trocar a versão do PDFBox

A proteção usa métodos `protected` da biblioteca. O `PdfBoxExtensionPointsTest` prende a versão conferida e quebra de propósito quando ela muda. Antes de trocar o número, rode o `PdfSixBombsIT`, que abre as bombas de verdade num processo filho, e o `DifferentialCorpusIT` com um corpus, e leia no fonte se todo fluxo, todo valor e todo nome ainda passam pelos métodos que o `BoundedPdfParser` redefine. O `PdfMemoryEstimateIT` mostra se algum tipo de valor passou a ocupar mais que o custo dele.
