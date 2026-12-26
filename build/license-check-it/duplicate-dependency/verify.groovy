def log = new File(basedir, 'build.log').getText('UTF-8')
// A regra não usa o <message> do pom: a frase é a dela.
assert log.contains('Found 1 duplicate dependency declaration in this project')
assert log.contains('dependencies.dependency[io.github.okeimind:okei-devtools:jar] (2 times)')
