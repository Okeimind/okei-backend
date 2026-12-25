def log = new File(basedir, 'build.log').getText('UTF-8')
assert log.contains('A mesma dependência está declarada duas vezes no pom')
assert log.contains('io.github.okeimind:okei-devtools')
