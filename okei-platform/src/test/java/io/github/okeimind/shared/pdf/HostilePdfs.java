package io.github.okeimind.shared.pdf;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * PDFs pequenos que derrubam por memória quem os abre sem limite, montados byte a byte a cada
 * execução. O tamanho da bomba é parâmetro, para o teste usar o menor que passa do limite dele.
 */
public final class HostilePdfs {

  private static final String PAGE = "<</Type/Page/Parent 2 0 R/MediaBox[0 0 100 100]>>";

  /** Os valores de produção. */
  public static final NameCleanup CLEANUP = new NameCleanup(64L << 20, Duration.ofSeconds(5));

  private HostilePdfs() {}

  /** Uma página, sem conteúdo: o controle. */
  public static byte[] clean() {
    return new Writer().body().table();
  }

  /** A tabela de referências em fluxo descomprime {@code size} bytes além das entradas dela. */
  public static byte[] referenceStreamBomb(long size) {
    Writer pdf = new Writer().body();
    byte[] rows = pdf.rows(4, Map.of());
    return pdf.references(4, "/W[1 4 2]/Size 5/Filter/FlateDecode", deflate(rows, " ", size));
  }

  /** O catálogo está num fluxo de objetos que descomprime {@code size} bytes. */
  public static byte[] objectStreamBomb(long size) {
    return objectStream("null ", " ", size, "");
  }

  /** O fluxo de objetos tem um vetor com {@code arrays} vetores vazios. */
  public static byte[] objectStreamOfArrays(long arrays) {
    return objectStream("[", "[]", arrays, "]");
  }

  /** O preditor da tabela de referências pede uma linha de {@code columns} bytes. */
  public static byte[] predictorRow(int columns) {
    Writer pdf = new Writer().body();
    byte[] rows = pdf.rows(4, Map.of());
    return pdf.references(
        4,
        "/W[1 4 2]/Size 5/Filter/FlateDecode/DecodeParms<</Predictor 12/Columns " + columns + ">>",
        deflate(rows, "", 0));
  }

  /** Entradas de largura zero: a quantidade vem só do número escrito no arquivo. */
  public static byte[] zeroWidthReferences(int entries) {
    return new Writer()
        .body()
        .references(4, "/W[0 0 0]/Index[10 " + entries + "]/Size 9000000", ascii("x"));
  }

  /** Tabela em fluxo com {@code entries} entradas de dois bytes. */
  public static byte[] manyReferences(int entries) {
    return new Writer()
        .body()
        .references(
            4,
            "/W[0 1 1]/Index[10 " + entries + "]/Size 9000000/Filter/FlateDecode",
            deflate(new byte[0], "\u0001\u0001", entries));
  }

  /** O conteúdo da página descomprime {@code size} bytes; a abertura não o lê. */
  public static byte[] pageContentBomb(long size) {
    return new Writer()
            .object(1, "<</Type/Catalog/Pages 2 0 R>>")
            .object(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>")
            .object(3, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/Contents 4 0 R>>")
            .stream(4, "/Filter/FlateDecode", deflate(new byte[0], " ", size))
            .table();
  }

  /** Um objeto só, sem compressão, com {@code arrays} vetores vazios. */
  public static byte[] manyArrays(int arrays) {
    return new Writer().body().object(4, "[" + "[]".repeat(arrays) + "]").table();
  }

  /** Um objeto com {@code count} nomes que nenhum outro arquivo usa. */
  public static byte[] ownNames(String prefix, int count) {
    StringBuilder names = new StringBuilder("[");
    for (int i = 0; i < count; i++) {
      names.append('/').append(prefix).append(i);
    }
    return new Writer().body().object(4, names.append(']').toString()).table();
  }

  private static byte[] objectStream(String last, String unit, long times, String end) {
    String[] objects = {
      "<</Type/Catalog/Pages 6 0 R>>",
      "<</Type/Pages/Kids[7 0 R]/Count 1>>",
      "<</Type/Page/Parent 6 0 R>>"
    };
    int[] numbers = {1, 6, 7, 8};
    StringBuilder header = new StringBuilder();
    StringBuilder body = new StringBuilder();
    for (int i = 0; i < objects.length; i++) {
      header.append(numbers[i]).append(' ').append(body.length()).append(' ');
      body.append(objects[i]).append(' ');
    }
    header.append("8 ").append(body.length()).append(' ');
    Writer pdf = new Writer();
    pdf.stream(
        5,
        "/Type/ObjStm/N 4/First " + header.length() + "/Filter/FlateDecode",
        deflate(ascii(header.toString() + body + last), unit, times, end));
    byte[] rows =
        pdf.rows(
            9,
            Map.of(
                1,
                new int[] {5, 0},
                6,
                new int[] {5, 1},
                7,
                new int[] {5, 2},
                8,
                new int[] {5, 3}));
    return pdf.references(9, "/W[1 4 2]/Size 10", rows);
  }

  public static byte[] ascii(String text) {
    return text.getBytes(StandardCharsets.ISO_8859_1);
  }

  /** Comprime {@code head} seguido de {@code unit} repetido, sem montar o conteúdo na memória. */
  public static byte[] deflate(byte[] head, String unit, long times) {
    return deflate(head, unit, times, "");
  }

  private static byte[] deflate(byte[] head, String unit, long times, String end) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (DeflaterOutputStream deflater =
        new DeflaterOutputStream(out, new Deflater(Deflater.BEST_COMPRESSION), 1 << 16)) {
      deflater.write(head);
      byte[] block = ascii(unit.repeat(8192));
      for (long left = times; left > 0; left -= 8192) {
        deflater.write(block, 0, (int) (Math.min(left, 8192) * unit.length()));
      }
      deflater.write(ascii(end));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  /** Escreve os objetos na ordem e guarda a posição de cada um. */
  public static final class Writer {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final TreeMap<Integer, Integer> offsets = new TreeMap<>();
    private String trailer = "";

    public Writer() {
      out.writeBytes(ascii("%PDF-1.7\n"));
    }

    public Writer body() {
      return object(1, "<</Type/Catalog/Pages 2 0 R>>")
          .object(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>")
          .object(3, PAGE);
    }

    public Writer object(int number, String content) {
      offsets.put(number, out.size());
      out.writeBytes(ascii(number + " 0 obj\n" + content + "\nendobj\n"));
      return this;
    }

    public Writer stream(int number, String entries, byte[] data) {
      offsets.put(number, out.size());
      out.writeBytes(
          ascii(number + " 0 obj\n<<" + entries + "/Length " + data.length + ">>\nstream\n"));
      out.writeBytes(data);
      out.writeBytes(ascii("\nendstream\nendobj\n"));
      return this;
    }

    /** Um objeto da tabela, sem o {@code endobj}. */
    public Writer unended(int number, String content) {
      offsets.put(number, out.size());
      return raw(number + " 0 obj\n" + content);
    }

    /** O objeto continua no corpo e a tabela diz que o número está livre. */
    public Writer free(int number) {
      offsets.remove(number);
      return this;
    }

    /** Fecha o arquivo e acrescenta uma revisão que redefine um objeto. */
    public byte[] update(int number, String content) {
      int previous = out.size();
      table();
      object(number, content);
      int start = out.size();
      raw("xref\n" + number + " 1\n" + "%010d 00000 n \n".formatted(offsets.get(number)));
      raw("trailer\n<</Size " + (offsets.lastKey() + 1) + "/Root 1 0 R/Prev " + previous + ">>\n");
      return end(start);
    }

    /** Fecha o arquivo e acrescenta uma revisão cuja tabela só marca os números como livres. */
    public byte[] freeing(int... numbers) {
      int previous = out.size();
      table();
      int start = out.size();
      raw("xref\n");
      for (int number : numbers) {
        raw(number + " 1\n0000000000 00001 f \n");
      }
      raw("trailer\n<</Size " + (offsets.lastKey() + 1) + "/Root 1 0 R/Prev " + previous + ">>\n");
      return end(start);
    }

    /** A tabela em fluxo, no primeiro número sem uso. */
    public byte[] tableInStream() {
      int self = offsets.lastKey() + 1;
      return references(self, "/W[1 4 2]/Size " + (self + 1), rows(self, Map.of()));
    }

    /** O mesmo que {@link #freeing}, com as duas tabelas em fluxo. */
    public byte[] freeingInStream(int number) {
      int previous = out.size();
      tableInStream();
      int self = offsets.lastKey() + 1;
      byte[] rows = new byte[12];
      rows[6] = 1;
      for (int i = 0; i < 4; i++) {
        rows[7 + i] = (byte) (out.size() >>> (24 - 8 * i));
      }
      return references(
          self,
          "/W[1 4 1]/Index[%d 1 %d 1]/Size %d/Prev %d".formatted(number, self, self + 1, previous),
          rows);
    }

    /** Escreve bytes que nenhuma tabela aponta. */
    public Writer raw(String text) {
      out.writeBytes(ascii(text));
      return this;
    }

    public int size() {
      return out.size();
    }

    public byte[] bytes() {
      return out.toByteArray();
    }

    public Writer trailer(String entries) {
      trailer = entries;
      return this;
    }

    public byte[] table() {
      int start = out.size();
      int size = offsets.lastKey() + 1;
      raw("xref\n0 " + size + "\n0000000000 65535 f \n");
      for (int i = 1; i < size; i++) {
        Integer offset = offsets.get(i);
        raw(offset == null ? "0000000000 65535 f \n" : "%010d 00000 n \n".formatted(offset));
      }
      raw("trailer\n<</Size " + size + "/Root 1 0 R" + trailer + ">>\n");
      return end(start);
    }

    public byte[] references(int number, String entries, byte[] data) {
      int start = out.size();
      stream(number, "/Type/XRef/Root 1 0 R" + entries, data);
      return end(start);
    }

    private byte[] end(int start) {
      raw("startxref\n" + start + "\n%%EOF\n");
      return out.toByteArray();
    }

    /** Entradas de sete bytes para a tabela em fluxo, que fica no objeto {@code self}. */
    public byte[] rows(int self, Map<Integer, int[]> compressed) {
      ByteArrayOutputStream rows = new ByteArrayOutputStream();
      for (int i = 0; i <= self; i++) {
        int[] entry = {0, 0, 0};
        if (i == self) {
          entry = new int[] {1, out.size(), 0};
        } else if (compressed.containsKey(i)) {
          entry = new int[] {2, compressed.get(i)[0], compressed.get(i)[1]};
        } else if (offsets.containsKey(i)) {
          entry = new int[] {1, offsets.get(i), 0};
        }
        rows.write(entry[0]);
        for (int shift = 24; shift >= 0; shift -= 8) {
          rows.write(entry[1] >>> shift);
        }
        rows.write(entry[2] >>> 8);
        rows.write(entry[2]);
      }
      return rows.toByteArray();
    }
  }

  public static byte[] concat(byte[] first, byte[] second) {
    byte[] all = Arrays.copyOf(first, first.length + second.length);
    System.arraycopy(second, 0, all, first.length, second.length);
    return all;
  }
}
