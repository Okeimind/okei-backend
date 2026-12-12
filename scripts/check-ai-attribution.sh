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
# Ferramentas de IA: Claude, Anthropic, ChatGPT, GPT com versão (GPT-4, GPT-5),
# OpenAI, Copilot, Gemini, Cursor AI, Cursor IDE, cursor.com, cursor.sh, OpenAI
# Codex, Devin AI e devin.ai. O nome conta no começo de uma palavra ou colado
# depois de outra em camelCase (GitHubCopilot), e pode vir colado à palavra
# seguinte em camelCase (ClaudeCode); 1 e 0 no lugar de l e o também contam
# (C1aude). Claudette não conta. GPT, Cursor, Codex e Devin sozinhos não
# contam: partição GPT, cursor de banco e Devin, nome de gente.
#
# Regras:
#   trailer de IA        linha "Chave: valor", com a chave de uma a seis
#                        palavras separadas por hífen ou espaço e talvez um
#                        marcador de Markdown antes (-, *, >, negrito). Recusa
#                        quando a chave cita uma ferramenta (Claude-Session);
#                        quando o valor é "Nome <e-mail>" que cai na regra de
#                        nome ou e-mail; quando o valor sem e-mail cita uma
#                        ferramenta; e, se a chave termina em by ou por ou é de
#                        coautoria, quando o valor traz IA ou AI em maiúsculas
#   frase de autoria     gerad[oa], escrit[oa], feit[oa], criad[oa],
#                        desenvolvid[oa], generated, written, created, made ou
#                        assisted, seguido de por, pelo, pela, com, by, with,
#                        using, via ou usando; ou "com ajuda de" e "with help
#                        of". A ferramenta, ou IA ou AI em maiúsculas, precisa
#                        vir até duas palavras depois, sem contar artigos
#   link de IA           endereço em claude.ai, claude.com, anthropic.com,
#                        openai.com ou chatgpt.com
#   emoji de robô        o emoji de robô dos rodapés de geração
#   nome ou e-mail de IA e-mail com [bot] ou de domínio de IA (anthropic.com,
#                        openai.com, claude.ai, cursor.com, devin.ai e seus
#                        subdomínios), nome com [bot] ou o emoji de robô, nome
#                        IA ou AI, ou nome que é só o da ferramenta, com
#                        palavras de produto e versão (Claude Opus 4.5, GitHub
#                        Copilot). Jean-Claude Silva e Ana Gemini passam
#
# Antes das regras, a mensagem é normalizada: CR vira quebra de linha, NFKC,
# sem caracteres de largura zero e de controle, homóglifos cirílicos e gregos
# comuns trocados pela letra latina. Para comparar nomes, os acentos caem e
# tudo vai para minúsculas; para IA e AI, vale o texto com acento e caixa, e
# "aí" não conta.
#
# A varredura é linear: nenhuma expressão tem quantificador aninhado, e linhas
# com mais de 4096 caracteres são lidas em trechos de 4096 com sobreposição de
# 256. A saída mostra só o nome da regra e o número de linhas, nunca a linha
# encontrada. Sai com 1 quando alguma regra pega e com 2 em erro de uso.
set -euo pipefail

read -r -d '' program <<'PERL' || true
use utf8;
use strict;
use warnings;
use Encode qw(decode);
use Unicode::Normalize qw(NFKC NFD);

my $SEGMENT = 4096;
my $OVERLAP = 256;
my $ROBOT = "\x{1F916}";

my $tool_named = qr/claudecode|claude|anthropic|chatgpt|openai|copilot|gemini|cursor[ -](?:ai|ide)|cursor\.(?:com|sh)|devin[ -]ai|devin\.ai/;
my $tool_versioned = qr/(?:chat)?gpt-?\d[a-z0-9.]*/;
my $link = qr/(?<![a-z0-9-])(?:claude\.(?:ai|com)|anthropic\.com|openai\.com|chatgpt\.com)(?![a-z0-9-])/;
my $ai_domain = qr/(?:^|\.)(?:anthropic\.com|openai\.com|chatgpt\.com|claude\.(?:ai|com)|cursor\.(?:com|sh)|devin\.ai)$/;

my %verbs = map { $_ => 1 } qw(
  gerado gerada gerados geradas escrito escrita escritos escritas
  feito feita feitos feitas criado criada criados criadas
  desenvolvido desenvolvida desenvolvidos desenvolvidas
  generated written created made assisted);
my %preps = map { $_ => 1 } qw(por pelo pela com by with using via usando);
my %articles = map { $_ => 1 } qw(o a os as um uma the an);
my %help = map { $_ => 1 } qw(ajuda help);
my %product = map { $_ => 1 } qw(
  github code bot ai ia assistant assistente agent agente opus sonnet haiku
  pro flash ultra turbo mini codex model modelo chat cli ide swe the de do da
  by);

# Normaliza o texto que entra: CR vira LF, NFKC, sem formato e controle,
# homóglifos trocados pela letra latina da mesma caixa.
sub prepare {
  my ($text) = @_;
  $text =~ s/\r\n?/\n/g;
  $text = NFKC($text);
  $text =~ s/\t/ /g;
  $text =~ s/\p{Cf}//g;
  $text =~ s/[^\n\P{Cc}]//g;
  $text =~ tr/\x{0430}\x{0432}\x{0435}\x{043A}\x{043C}\x{043D}\x{043E}\x{0440}\x{0441}\x{0442}\x{0443}\x{0445}\x{0455}\x{0456}\x{0458}\x{0501}\x{051B}\x{051D}\x{04CF}\x{04AF}/abekmhopctyxsijdqwly/;
  $text =~ tr/\x{0410}\x{0412}\x{0415}\x{041A}\x{041C}\x{041D}\x{041E}\x{0420}\x{0421}\x{0422}\x{0423}\x{0425}\x{0405}\x{0406}\x{0408}\x{04C0}/ABEKMHOPCTYXSIJI/;
  $text =~ tr/\x{03B1}\x{03B2}\x{03B3}\x{03B5}\x{03B9}\x{03BA}\x{03BD}\x{03BF}\x{03C1}\x{03C4}\x{03C5}\x{03C7}/abyeikvoptux/;
  $text =~ tr/\x{0391}\x{0392}\x{0395}\x{0396}\x{0397}\x{0399}\x{039A}\x{039C}\x{039D}\x{039F}\x{03A1}\x{03A4}\x{03A5}\x{03A7}/ABEZHIKMNOPTYX/;
  $text =~ tr/\x{0131}\x{0261}/ig/;
  return $text;
}

my %folded;
# Um caractere sem acento e em minúscula, sempre com o mesmo comprimento, para
# que as posições do texto dobrado batam com as do original.
sub fold_char {
  my ($ch) = @_;
  return $folded{$ch} //= do {
    my $d = NFD($ch);
    $d =~ s/\p{Mn}//g;
    $d = ' ' if $d eq '';
    substr(lc(substr($d, 0, 1)), 0, 1);
  };
}

# Devolve (original, dobrado, dobrado com 1 e 0 trocados por l e o).
sub fold {
  my ($orig) = @_;
  my $norm = $orig;
  $norm =~ s/([^\x00-\x7f])/fold_char($1)/ge;
  $norm =~ tr/A-Z/a-z/;
  (my $leet = $norm) =~ tr/10/lo/;
  return ($orig, $norm, $leet);
}

# Posições onde uma ferramenta começa: início de palavra ou fronteira camelCase.
# Devolve um hash de início para fim.
sub tool_spans {
  my ($orig, $norm, $leet) = @_;
  my %spans;
  my $n = length $norm;
  for my $i (0 .. $n - 1) {
    next unless substr($norm, $i, 1) =~ /[a-z0-9]/;
    my $word_start = $i == 0 || substr($norm, $i - 1, 1) !~ /[a-z0-9]/;
    my $camel = $i > 0 && substr($orig, $i, 1) =~ /\p{Lu}/ && substr($orig, $i - 1, 1) =~ /\p{Ll}/;
    next unless $word_start || $camel;
    for my $text ($norm, $leet) {
      pos($text) = $i;
      if ($text =~ /\G$tool_versioned/gc) {
        $spans{$i} = pos($text);
        last;
      }
      pos($text) = $i;
      if ($text =~ /\G$tool_named/gc) {
        my $end = pos($text);
        if ($end >= $n || substr($norm, $end, 1) !~ /[a-z]/ || substr($orig, $end, 1) =~ /\p{Lu}/) {
          $spans{$i} = $end;
          last;
        }
      }
    }
  }
  return \%spans;
}

# Palavras separadas por espaço que têm letra ou número. Cada uma traz a posição
# do primeiro caractere alfanumérico, o núcleo dobrado (até 40 caracteres) e o
# núcleo original, para IA e AI.
sub words {
  my ($orig, $norm) = @_;
  my @words;
  while ($orig =~ /\S+/g) {
    my ($start, $end) = ($-[0], $+[0]);
    my $chunk = substr($norm, $start, $end - $start);
    next unless $chunk =~ /[a-z0-9]/g;
    my $first = $start + $-[0];
    my ($core, $ocore) = ('', '');
    if ($end - $start <= 40) {
      ($core) = $chunk =~ /([a-z0-9](?:.*[a-z0-9])?)/s;
      my $o = substr($orig, $start, $end - $start);
      ($ocore) = $o =~ /([\p{L}\p{N}](?:.*[\p{L}\p{N}])?)/s;
      $ocore //= '';
    }
    push @words, { start => $start, end => $end, first => $first, core => $core, ocore => $ocore };
  }
  return @words;
}

# Marca as palavras que têm uma ferramenta no começo ou depois de uma fronteira
# camelCase, mas não depois de hífen (Jean-Claude).
sub mark_tools {
  my ($orig, $words, $spans) = @_;
  my @starts = sort { $a <=> $b } keys %$spans;
  my $s = 0;
  for my $word (@$words) {
    $s++ while $s < @starts && $starts[$s] < $word->{start};
    my $t = $s;
    while ($t < @starts && $starts[$t] < $word->{end}) {
      my $at = $starts[$t];
      if ($at == $word->{first} || substr($orig, $at - 1, 1) ne '-') {
        $word->{tool} = 1;
        last;
      }
      $t++;
    }
  }
}

sub is_ai_word { return $_[0]{ocore} eq 'IA' || $_[0]{ocore} eq 'AI'; }

sub has_phrase {
  my ($words) = @_;
  for my $i (0 .. $#$words) {
    my $start;
    if ($verbs{ $words->[$i]{core} } && $i < $#$words && $preps{ $words->[$i + 1]{core} }) {
      $start = $i + 2;
    }
    if ($words->[$i]{core} eq 'com' || $words->[$i]{core} eq 'with') {
      my $j = $i + 1;
      $j++ while $j <= $#$words && $articles{ $words->[$j]{core} };
      if ($j <= $#$words && $help{ $words->[$j]{core} }) {
        return 1 if near_tool($words, $j + 1);
      }
    }
    return 1 if defined $start && near_tool($words, $start);
  }
  return 0;
}

# A ferramenta, ou IA ou AI em maiúsculas, nas duas palavras a partir de $k,
# sem contar artigos.
sub near_tool {
  my ($words, $k) = @_;
  my $seen = 0;
  while ($k <= $#$words && $seen < 2) {
    my $word = $words->[$k++];
    next if $articles{ $word->{core} };
    return 1 if $word->{tool} || is_ai_word($word);
    $seen++;
  }
  return 0;
}

# Nome e e-mail de autor, committer, tagger ou coautor de trailer.
sub ident_hit {
  my ($name, $email) = @_;
  $name = prepare($name);
  $email = prepare($email // '');
  my (undef, $email_norm) = fold($email);
  return 1 if index($email_norm, '[bot]') >= 0;
  my $at = rindex($email_norm, '@');
  if ($at >= 0) {
    (my $domain = substr($email_norm, $at + 1)) =~ s/[\s>]+$//;
    return 1 if $domain =~ $ai_domain;
  }
  $name =~ s/\s+/ /g;
  $name =~ s/^ | $//g;
  my ($orig, $norm, $leet) = fold($name);
  return 1 if index($norm, '[bot]') >= 0 || index($orig, $ROBOT) >= 0;
  my @words = words($orig, $norm);
  return 1 if grep { is_ai_word($_) } @words;
  my $spans = tool_spans($orig, $norm, $leet);
  return 0 unless %$spans;
  my $rest = $norm;
  substr($rest, $_, $spans->{$_} - $_) = ' ' x ($spans->{$_} - $_) for keys %$spans;
  for my $word (split /[^a-z0-9.]+/, $rest) {
    $word =~ s/^\.+|\.+$//g;
    next if $word eq '' || $product{$word} || $word =~ /^v?\d+(?:\.\d+)*[a-z]?$/;
    return 0;
  }
  return 1;
}

sub has_trailer {
  my ($orig, $norm, $spans) = @_;
  $norm =~ /^[\s\-*>+_]*/g;
  my $p = pos($norm) // 0;
  pos($norm) = $p;
  return 0 unless $norm =~ /\G([a-z][a-z0-9]*(?:[ -][a-z0-9]+){0,5})(?:\*\*|__)? ?:/gc;
  my ($key, $key_start, $key_end, $value_start) = ($1, $-[1], $+[1], pos($norm));
  for my $at (keys %$spans) {
    return 1 if $at >= $key_start && $at < $key_end;
  }
  my $by = $key =~ /(?:^|[ -])(?:by|por)$/ || $key =~ /^co[ -]?(?:aut|developed)/;
  my $value = substr($orig, $value_start);
  my $lt = index($value, '<');
  my $gt = $lt >= 0 ? index($value, '>', $lt) : -1;
  if ($gt > $lt) {
    my $name = substr($value, 0, $lt);
    $name =~ s/^[\s*_]+//;
    my $email = substr($value, $lt + 1, $gt - $lt - 1);
    return 1 if ident_hit($name, $email);
    return 0;
  }
  for my $at (keys %$spans) {
    return 1 if $at >= $value_start;
  }
  if ($by) {
    my (undef, $value_norm) = fold($value);
    return 1 if grep { is_ai_word($_) } words($value, $value_norm);
  }
  return 0;
}

# Devolve "<regra> (<n> linha(s))" para cada regra que pega na mensagem.
sub check_message {
  my ($raw) = @_;
  my %count;
  for my $line (split /\n/, prepare(decode('UTF-8', $raw))) {
    $line =~ s/\s+/ /g;
    my %hit;
    my $length = length $line;
    for (my $offset = 0; $offset == 0 || $offset + $OVERLAP < $length; $offset += $SEGMENT - $OVERLAP) {
      my ($orig, $norm, $leet) = fold(substr($line, $offset, $SEGMENT));
      my $spans = tool_spans($orig, $norm, $leet);
      $hit{'trailer de IA'} = 1 if $offset == 0 && has_trailer($orig, $norm, $spans);
      my @words = words($orig, $norm);
      mark_tools($orig, \@words, $spans);
      $hit{'frase de autoria de IA'} = 1 if has_phrase(\@words);
      $hit{'link de IA'} = 1 if $norm =~ $link;
      $hit{'emoji de robô'} = 1 if index($norm, $ROBOT) >= 0;
    }
    $count{$_}++ for keys %hit;
  }
  my @order = ('trailer de IA', 'frase de autoria de IA', 'link de IA', 'emoji de robô');
  return map { "$_ ($count{$_} linha(s))" } grep { $count{$_} } @order;
}

# Devolve a regra quando o "Nome <e-mail> [data]" é de IA.
sub check_ident {
  my ($raw) = @_;
  my $ident = decode('UTF-8', $raw);
  my $lt = rindex($ident, '<');
  my $gt = $lt >= 0 ? index($ident, '>', $lt) : -1;
  my ($name, $email) = $gt > $lt ? (substr($ident, 0, $lt), substr($ident, $lt + 1, $gt - $lt - 1)) : ($ident, '');
  return ident_hit($name, $email) ? ('nome ou e-mail de IA') : ();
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
    my ($tagger) = $header =~ /^tagger ([^\n]*)$/m;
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
if ($mode eq '-' && !@ARGV) {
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
