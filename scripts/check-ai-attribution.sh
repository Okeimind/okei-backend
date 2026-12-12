#!/usr/bin/env bash
# Procura atribuição a IA em mensagens, autores e committers de commit. É a
# fonte das regras do hook de commit-msg e da checagem do histórico no CI.
#
# Uso:
#   scripts/check-ai-attribution.sh <arquivo>   confere uma mensagem ("-" lê a
#                                               entrada padrão)
#   scripts/check-ai-attribution.sh --ident "Nome <e-mail> [data]"
#                                               confere um autor ou committer,
#                                               no formato do git var
#   scripts/check-ai-attribution.sh --history   confere mensagem, autor e
#                                               committer de cada commit de
#                                               todos os refs, e mensagem e
#                                               tagger de cada tag anotada, no
#                                               repositório do diretório atual
#
# Ferramentas de IA: Claude, Anthropic, ChatGPT, GPT, OpenAI, Copilot, Gemini,
# Cursor AI, Cursor IDE, cursor.com, cursor.sh, OpenAI Codex, Devin AI e
# devin.ai, como palavra (Claudette não conta). Cursor, Codex e Devin sozinhos
# não contam: cursor é termo de banco de dados e Devin é nome de gente.
#
# Regras:
#   trailer de IA        linha no formato "Chave: valor", com a chave de uma a
#                        cinco palavras separadas por hífen ou espaço, que cita
#                        uma ferramenta (Co-authored-by, Signed-off-by,
#                        Assisted-by, Co-Authored By, Claude-Session...)
#   frase de autoria     gerad[oa], escrit[oa], feit[oa], criad[oa], generated,
#                        written, created ou made, seguido de por, pelo, pela,
#                        com, by ou with e, até três palavras depois, de uma
#                        ferramenta ou de IA/AI como palavra inteira
#   link de IA           endereço em claude.ai, claude.com, anthropic.com,
#                        openai.com ou chatgpt.com
#   emoji de robô        o emoji de robô dos rodapés de geração
#   nome ou e-mail de IA autor, committer ou tagger cujo nome ou e-mail cita
#                        uma ferramenta (noreply@anthropic.com, Claude) ou
#                        marca de bot ([bot], bot como palavra)
#
# Antes das regras, só para comparar, a mensagem é normalizada: CR vira quebra
# de linha, NFKC, sem caracteres de largura zero e de controle, sem acentos,
# homóglifos cirílicos e gregos comuns trocados pela letra latina e tudo em
# minúsculas. IA e AI fora da regra de frase não contam, nem dentro de palavra
# ou de e-mail (ia.silva@example.com passa).
#
# A saída mostra só o nome da regra e o número de linhas, nunca a linha
# encontrada. Sai com 1 quando alguma regra pega e com 2 em erro de uso.
set -euo pipefail

read -r -d '' program <<'PERL' || true
use utf8;
use strict;
use warnings;
use Encode qw(decode);
use Unicode::Normalize qw(NFKC NFD);

my $tools = qr/(?<![a-z])(?:claude|anthropic|chatgpt|gpt|openai|copilot|gemini|cursor[\s-]+(?:ai|ide)|cursor\.(?:com|sh)|devin[\s-]+ai|devin\.ai)(?![a-z])/;
my $ai = qr/(?<![a-z0-9@.])(?:ia|ai)(?![a-z0-9@]|\.[a-z0-9])/;
my $key = qr/^\s*[a-z][a-z0-9]*(?:[\s-][a-z0-9]+){0,4}\s*:/;
my $verb = qr/(?<![a-z])(?:gerad[oa]s?|escrit[oa]s?|feit[oa]s?|criad[oa]s?|generated|written|created|made)/;
my $prep = qr/(?:por|pelo|pela|com|by|with)(?![a-z0-9])/;
my $phrase = qr/$verb[\s-]+$prep[^\w\n]*(?:[\w.-]+[^\w\n]+){0,3}?(?:$tools|$ai)/;
my $link = qr/(?<![a-z0-9-])(?:claude\.(?:ai|com)|anthropic\.com|openai\.com|chatgpt\.com)(?![a-z0-9-])/;
my $robot = "\x{1F916}";
my $bot = qr/\[bot\]|(?<![a-z])bot(?![a-z])/;

sub normalize {
  my ($text) = @_;
  $text = decode('UTF-8', $text);
  $text =~ s/\r\n?/\n/g;
  $text = NFKC($text);
  $text =~ s/\t/ /g;
  $text =~ s/\p{Cf}//g;
  $text =~ s/[^\n\P{Cc}]//g;
  $text = NFD($text);
  $text =~ s/\p{Mn}//g;
  # Homóglifos: cirílico e grego que se passam por letra latina, e o i sem ponto.
  $text =~ tr/\x{0430}\x{0432}\x{0435}\x{043A}\x{043C}\x{043D}\x{043E}\x{0440}\x{0441}\x{0442}\x{0443}\x{0445}\x{0455}\x{0456}\x{0458}\x{0501}\x{051B}\x{051D}\x{04CF}\x{04AF}/abekmhopctyxsijdqwly/;
  $text =~ tr/\x{0410}\x{0412}\x{0415}\x{041A}\x{041C}\x{041D}\x{041E}\x{0420}\x{0421}\x{0422}\x{0423}\x{0425}\x{0405}\x{0406}\x{0408}\x{04C0}/abekmhopctyxsijl/;
  $text =~ tr/\x{03B1}\x{03B2}\x{03B3}\x{03B5}\x{03B9}\x{03BA}\x{03BD}\x{03BF}\x{03C1}\x{03C4}\x{03C5}\x{03C7}/abyeikvoptux/;
  $text =~ tr/\x{0391}\x{0392}\x{0395}\x{0396}\x{0397}\x{0399}\x{039A}\x{039C}\x{039D}\x{039F}\x{03A1}\x{03A4}\x{03A5}\x{03A7}/abezhikmnoptyx/;
  $text =~ tr/\x{0131}\x{0261}/ig/;
  return lc $text;
}

# Devolve "<regra> (<n> linha(s))" para cada regra que pega na mensagem.
sub check_message {
  my ($raw) = @_;
  my %count;
  for my $line (split /\n/, normalize($raw)) {
    $count{'trailer de IA'}++ if $line =~ $key && $line =~ $tools;
    $count{'frase de autoria de IA'}++ if $line =~ $phrase;
    $count{'link de IA'}++ if $line =~ $link;
    $count{'emoji de robô'}++ if index($line, $robot) >= 0;
  }
  my @order = ('trailer de IA', 'frase de autoria de IA', 'link de IA', 'emoji de robô');
  return map { "$_ ($count{$_} linha(s))" } grep { $count{$_} } @order;
}

# Devolve a regra quando o nome ou o e-mail de "Nome <e-mail> [data]" é de IA.
sub check_ident {
  my ($raw) = @_;
  my $ident = normalize($raw);
  $ident =~ s/\s+\d+\s+[-+]\d{4}\s*$//;
  return ($ident =~ $tools || $ident =~ $bot) ? ('nome ou e-mail de IA') : ();
}

sub git_output {
  my @command = @_;
  open(my $out, '-|', 'git', @command) or die "não foi possível rodar git $command[0]\n";
  binmode $out;
  local $/;
  my $text = <$out> // '';
  close($out) or die "git $command[0] falhou\n";
  return $text;
}

binmode STDOUT, ':encoding(UTF-8)';
my $mode = shift @ARGV // '';

if ($mode eq '--history' && !@ARGV) {
  my ($commits, $tags, $found) = (0, 0, 0);
  my $report = sub {
    my ($what, $field, @hits) = @_;
    for my $hit (@hits) {
      print "$what: ", ($field eq '' ? '' : "$field, "), "$hit\n";
      $found = 1;
    }
  };
  my @fields = split /\x00/, git_output('log', '--all', '-z', '--format=%H%x00%an <%ae>%x00%cn <%ce>%x00%B'), -1;
  while (@fields >= 4) {
    my ($sha, $author, $committer, $message) = splice(@fields, 0, 4);
    $sha =~ s/^\s+//;
    $commits++;
    $report->("commit $sha", '', check_message($message));
    $report->("commit $sha", 'autor', check_ident($author));
    $report->("commit $sha", 'committer', check_ident($committer));
  }
  for my $ref (split /\n/, git_output('for-each-ref', '--format=%(objecttype) %(objectname)', 'refs/tags')) {
    my ($type, $sha) = split / /, $ref;
    next unless $type eq 'tag';
    $tags++;
    my ($header, $message) = split /\n\n/, git_output('cat-file', 'tag', $sha), 2;
    my ($tagger) = $header =~ /^tagger (.*)$/m;
    $report->("tag $sha", '', check_message($message // ''));
    $report->("tag $sha", 'tagger', check_ident($tagger)) if defined $tagger;
  }
  print "$commits commit(s) e $tags tag(s) anotada(s) verificados\n";
  if ($found) {
    print "Atribuição a IA encontrada no histórico.\n";
    exit 1;
  }
  print "Nenhuma atribuição a IA no histórico.\n";
  exit 0;
}

if ($mode eq '--ident' && @ARGV == 1) {
  my @hits = check_ident($ARGV[0]);
  print "$_\n" for @hits;
  exit(@hits ? 1 : 0);
}

my $in;
if ($mode eq '-') {
  $in = \*STDIN;
} elsif ($mode ne '' && !@ARGV && -r $mode && -f $mode) {
  open($in, '<', $mode) or die "não foi possível ler $mode\n";
} else {
  print STDERR "uso: check-ai-attribution.sh <arquivo> | --ident <identidade> | --history\n";
  exit 2;
}
binmode $in;
my $raw = do { local $/; <$in> } // '';
my @hits = check_message($raw);
print "$_\n" for @hits;
exit(@hits ? 1 : 0);
PERL

exec perl -e "$program" -- "$@"
