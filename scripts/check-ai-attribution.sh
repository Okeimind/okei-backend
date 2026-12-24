#!/usr/bin/env bash
# Procura atribuição a IA em mensagens, autores e committers de commit. É a
# fonte das regras do hook de commit-msg e da checagem do histórico no CI.
#
# Uso:
#   scripts/check-ai-attribution.sh <arquivo>   confere uma mensagem ("-" lê a
#                                               entrada padrão)
#   scripts/check-ai-attribution.sh --ident "Nome <e-mail> [data]"
#                                               confere um autor ou committer,
#                                               no formato do git var ("-" lê
#                                               a entrada padrão)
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
#                        desenvolvid[oa], implementad[oa], generated, written,
#                        created, made, assisted, authored, implemented ou
#                        pair-programmed, seguido de por, pelo, pela, com, by,
#                        with, using, via ou usando; ou "com ajuda de", "com
#                        auxílio de" e "with help of". A ferramenta, ou IA ou
#                        AI em maiúsculas, precisa vir até duas palavras
#                        depois, sem contar artigos nem de, do, da e of ("um
#                        modelo de IA"). Também "<ferramenta> escreveu" e
#                        "<ferramenta> gerou"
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
# Limites de tamanho: uma mensagem com mais de 64 KiB e um nome ou e-mail com
# mais de 256 caracteres não são analisados, e o tamanho é o achado. No modo de
# arquivo, usado pelo hook, o limite vale para o texto antes da linha de corte
# do git commit -v (sai com 3 acima dele), e depois dela só os primeiros 64 KiB
# são lidos. Nenhuma expressão tem quantificador aninhado, e as posições são
# contadas em texto ASCII: a CPU gasta cresce em linha com o tamanho.
#
# A saída mostra só o nome da regra e o número de linhas, nunca a linha
# encontrada. Sai com 1 quando alguma regra pega e com 2 em erro de uso. É uma
# rede de segurança contra o rastro que as ferramentas deixam, não uma garantia
# contra quem quer esconder a autoria.
set -euo pipefail

read -r -d '' program <<'PERL' || true
use utf8;
use strict;
use warnings;
use Encode qw(decode);
use Unicode::Normalize qw(NFKC NFD);

my $MAX_MESSAGE = 65536;
my $MAX_IDENT = 256;
my $SCISSORS = "# ------------------------ >8 ------------------------";
my $ROBOT = "\x{1F916}";

my $tool = qr/(?:chat)?gpt-?\d[a-z0-9.]*|claudecode|claude|anthropic|chatgpt|openai|copilot|gemini|cursor[ -](?:ai|ide)|cursor\.(?:com|sh)|devin[ -]ai|devin\.ai/;
my $link = qr/(?<![a-z0-9-])(?:claude\.(?:ai|com)|anthropic\.com|openai\.com|chatgpt\.com)(?![a-z0-9-])/;
my $ai_domain = qr/(?:^|\.)(?:anthropic\.com|openai\.com|chatgpt\.com|claude\.(?:ai|com)|cursor\.(?:com|sh)|devin\.ai)$/;

my %verbs = map { $_ => 1 } qw(
  gerado gerada gerados geradas escrito escrita escritos escritas
  feito feita feitos feitas criado criada criados criadas
  desenvolvido desenvolvida desenvolvidos desenvolvidas
  implementado implementada implementados implementadas
  generated written created made assisted authored implemented
  pair-programmed);
my %preps = map { $_ => 1 } qw(por pelo pela com by with using via usando);
my %articles = map { $_ => 1 } qw(o a os as um uma the an);
my %connectors = map { $_ => 1 } qw(de do da dos das of);
my %help = map { $_ => 1 } qw(ajuda auxilio help);
my %wrote = map { $_ => 1 } qw(escreveu gerou);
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
# Um caractere sem acento e em minúscula. O resultado é sempre um caractere
# ASCII que não é espaço, para que as posições batam com as do original.
sub fold_char {
  my ($ch) = @_;
  return $folded{$ch} //= do {
    my $d = NFD($ch);
    $d =~ s/\p{Mn}//g;
    my $c = $d eq '' ? '_' : substr(lc(substr($d, 0, 1)), 0, 1);
    $c =~ /^[!-~]$/ ? $c : '~';
  };
}

# Devolve (original, dobrado, dobrado com 1 e 0 trocados por l e o, mapa de
# caixa). Os três últimos são ASCII puro, para que posição e substr custem O(1);
# no mapa, U é maiúscula, l é minúscula e . é o resto.
sub fold {
  my ($orig) = @_;
  my $norm = $orig;
  $norm =~ s/([^\x00-\x7f])/fold_char($1)/ge;
  $norm =~ tr/A-Z/a-z/;
  utf8::downgrade($norm);
  (my $leet = $norm) =~ tr/10/lo/;
  my $case = $orig;
  $case =~ s/\p{Lu}/U/g;
  $case =~ s/\p{Ll}/l/g;
  $case =~ s/[^Ul]/./g;
  utf8::downgrade($case);
  return ($orig, $norm, $leet, $case);
}

# Onde uma ferramenta começa, com uma regex global sobre a linha: vale no início
# de palavra ou numa fronteira camelCase, e o nome não pode seguir colado em
# minúscula (Claudette), só em maiúscula (ClaudeCode) ou com versão (GPT-4o).
# Devolve um hash de início para fim.
sub tool_spans {
  my ($norm, $leet, $case) = @_;
  my %spans;
  my $n = length $norm;
  for my $text ($norm, $leet) {
    while ($text =~ /$tool/g) {
      my ($s, $e) = ($-[0], $+[0]);
      next if exists $spans{$s};
      my $starts = $s == 0 || substr($norm, $s - 1, 1) !~ /[a-z0-9]/
        || (substr($case, $s, 1) eq 'U' && substr($case, $s - 1, 1) eq 'l');
      next unless $starts;
      my $ends = substr($text, $s, $e - $s) =~ /gpt-?\d/ || $e >= $n
        || substr($norm, $e, 1) !~ /[a-z]/ || substr($case, $e, 1) eq 'U';
      $spans{$s} = $e if $ends;
    }
  }
  return \%spans;
}

# Palavras separadas por espaço que têm letra ou número, com as posições somadas
# pelo comprimento. Cada uma traz a posição do primeiro caractere alfanumérico,
# o núcleo dobrado (até 40 caracteres) e o núcleo original, para IA e AI.
sub words {
  my ($orig, $norm) = @_;
  my @o = split / /, $orig, -1;
  my @n = split / /, $norm, -1;
  my @words;
  my $p = 0;
  for my $k (0 .. $#n) {
    my $chunk = $n[$k];
    my $len = length $chunk;
    if ($chunk =~ /[a-z0-9]/) {
      my $first = $p + $-[0];
      my ($core, $ocore) = ('', '');
      if ($len <= 40) {
        ($core) = $chunk =~ /([a-z0-9](?:.*[a-z0-9])?)/s;
        ($ocore) = ($o[$k] // '') =~ /([\p{L}\p{N}](?:.*[\p{L}\p{N}])?)/s;
        $ocore //= '';
      }
      push @words, { start => $p, end => $p + $len, first => $first, core => $core, ocore => $ocore };
    }
    $p += $len + 1;
  }
  return @words;
}

# Marca as palavras que têm uma ferramenta no começo ou depois de uma fronteira
# camelCase, mas não depois de hífen (Jean-Claude).
sub mark_tools {
  my ($words, $spans, $norm) = @_;
  my @starts = sort { $a <=> $b } keys %$spans;
  my $s = 0;
  for my $word (@$words) {
    $s++ while $s < @starts && $starts[$s] < $word->{start};
    my $t = $s;
    while ($t < @starts && $starts[$t] < $word->{end}) {
      my $at = $starts[$t++];
      if ($at == $word->{first} || substr($norm, $at - 1, 1) ne '-') {
        $word->{tool} = 1;
        last;
      }
    }
  }
}

sub is_ai_word { return $_[0]{ocore} eq 'IA' || $_[0]{ocore} eq 'AI'; }

sub has_phrase {
  my ($words) = @_;
  for my $i (0 .. $#$words) {
    my $core = $words->[$i]{core};
    return 1 if $words->[$i]{tool} && $i < $#$words && $wrote{ $words->[$i + 1]{core} };
    if ($verbs{$core} && $i < $#$words && $preps{ $words->[$i + 1]{core} }) {
      return 1 if near_tool($words, $i + 2);
    }
    if ($core eq 'com' || $core eq 'with') {
      my $j = $i + 1;
      $j++ while $j <= $#$words && $articles{ $words->[$j]{core} };
      return 1 if $j <= $#$words && $help{ $words->[$j]{core} } && near_tool($words, $j + 1);
    }
  }
  return 0;
}

# A ferramenta, ou IA ou AI em maiúsculas, nas duas palavras a partir de $k,
# sem contar artigos nem de, do, da e of ("um modelo de IA").
sub near_tool {
  my ($words, $k) = @_;
  my $seen = 0;
  while ($k <= $#$words && $seen < 2) {
    my $word = $words->[$k++];
    next if $articles{ $word->{core} } || $connectors{ $word->{core} };
    return 1 if $word->{tool} || is_ai_word($word);
    $seen++;
  }
  return 0;
}

# Nome e e-mail de autor, committer, tagger ou coautor de trailer. Devolve 2
# quando um dos dois passa de $MAX_IDENT caracteres, 1 quando é de IA e 0 no
# resto.
sub ident_hit {
  my ($name, $email) = @_;
  $email //= '';
  # O tamanho é conferido antes de aparar: com muitos espaços no meio, aparar um
  # texto grande com alternância custaria tempo quadrático. A folga de 2 vezes
  # deixa passar espaços nas pontas; aparar fica em substituições ancoradas.
  return 2 if length($name) > 2 * $MAX_IDENT || length($email) > 2 * $MAX_IDENT;
  $name =~ s/^\s+//;
  $name =~ s/\s+$//;
  $email =~ s/^\s+//;
  $email =~ s/\s+$//;
  return 2 if length($name) > $MAX_IDENT || length($email) > $MAX_IDENT;
  $name = prepare($name);
  my (undef, $email_norm) = fold(prepare($email));
  return 1 if index($email_norm, '[bot]') >= 0;
  my $at = rindex($email_norm, '@');
  return 1 if $at >= 0 && substr($email_norm, $at + 1) =~ $ai_domain;
  $name =~ s/\s+/ /g;
  my ($orig, $norm, $leet, $case) = fold($name);
  return 1 if index($norm, '[bot]') >= 0 || index($orig, $ROBOT) >= 0;
  return 1 if grep { is_ai_word($_) } words($orig, $norm);
  my $spans = tool_spans($norm, $leet, $case);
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

# A linha inteira é lida: o valor do trailer não tem limite próprio além do da
# mensagem.
sub has_trailer {
  my ($orig, $norm, $spans, $words) = @_;
  $norm =~ /^[ \-*>+_]*/g;
  my $p = pos($norm) // 0;
  pos($norm) = $p;
  return 0 unless $norm =~ /\G([a-z][a-z0-9]*(?:[ -][a-z0-9]+){0,5})(?:\*\*|__)? ?:/gc;
  my ($key, $key_start, $key_end, $value_start) = ($1, $-[1], $+[1], pos($norm));
  for my $at (keys %$spans) {
    return 1 if $at >= $key_start && $at < $key_end;
  }
  my $by = $key =~ /(?:^|[ -])(?:by|por)$/ || $key =~ /^co[ -]?(?:aut|developed)/;
  if ($by) {
    my $lt = index($norm, '<', $value_start);
    my $gt = $lt >= 0 ? index($norm, '>', $lt) : -1;
    if ($gt > $lt) {
      my $name = substr($orig, $value_start, $lt - $value_start);
      $name =~ s/^[\s*_]+//;
      return ident_hit($name, substr($orig, $lt + 1, $gt - $lt - 1)) ? 1 : 0;
    }
  }
  for my $at (keys %$spans) {
    return 1 if $at >= $value_start;
  }
  return 1 if $by && grep { $_->{start} >= $value_start && is_ai_word($_) } @$words;
  return 0;
}

# Devolve "<regra> (<n> linha(s))" para cada regra que pega na mensagem. Acima
# de $limit bytes, a mensagem não é analisada e o tamanho é o achado.
sub check_message {
  my ($raw, $limit) = @_;
  $limit //= $MAX_MESSAGE;
  return ('mensagem com mais de 64 KiB, não analisada') if length($raw) > $limit;
  my %count;
  for my $line (split /\n/, prepare(decode('UTF-8', $raw))) {
    $line =~ s/\s+/ /g;
    my ($orig, $norm, $leet, $case) = fold($line);
    my $spans = tool_spans($norm, $leet, $case);
    my @words = words($orig, $norm);
    mark_tools(\@words, $spans, $norm);
    $count{'trailer de IA'}++ if has_trailer($orig, $norm, $spans, \@words);
    $count{'frase de autoria de IA'}++ if has_phrase(\@words);
    $count{'link de IA'}++ if $norm =~ $link;
    $count{'emoji de robô'}++ if index($orig, $ROBOT) >= 0;
  }
  my @order = ('trailer de IA', 'frase de autoria de IA', 'link de IA', 'emoji de robô');
  return map { "$_ ($count{$_} linha(s))" } grep { $count{$_} } @order;
}

# Devolve a regra quando o "Nome <e-mail> [data]" é de IA ou longo demais.
sub check_ident {
  my ($raw) = @_;
  my $ident = decode('UTF-8', $raw);
  my $lt = rindex($ident, '<');
  my $gt = $lt >= 0 ? index($ident, '>', $lt) : -1;
  my ($name, $email) = $gt > $lt ? (substr($ident, 0, $lt), substr($ident, $lt + 1, $gt - $lt - 1)) : ($ident, '');
  my $hit = ident_hit($name, $email);
  return ('nome ou e-mail com mais de 256 caracteres') if $hit == 2;
  return ('nome ou e-mail de IA') if $hit == 1;
  return ();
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
  # "-" lê a identidade da entrada padrão: um nome grande não cabe num argumento.
  my $ident = $ARGV[0];
  if ($ident eq '-') {
    binmode STDIN;
    $ident = do { local $/; <STDIN> } // '';
    $ident =~ s/\n\z//;
  }
  my @hits = check_ident($ident);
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
# A mensagem que o hook recebe pode trazer o diff do git commit -v depois da
# linha de corte. O texto antes dela tem o limite de 64 KiB; depois dela, só os
# primeiros 64 KiB são lidos, porque com -m, -F ou --cleanup=whitespace o git
# grava esse trecho. Uma mensagem gravada acima do limite é achado no --history.
my $cut = index("\n$raw", "\n$SCISSORS\n");
my ($before, $after) = $cut < 0 ? ($raw, '') : (substr($raw, 0, $cut), substr($raw, $cut));
if (length($before) > $MAX_MESSAGE) {
  print "mensagem com mais de 64 KiB\n";
  exit 3;
}
my @hits = check_message($before . substr($after, 0, $MAX_MESSAGE), 2 * $MAX_MESSAGE);
print "$_\n" for @hits;
exit(@hits ? 1 : 0);
PERL

exec perl -e "$program" -- "$@"
