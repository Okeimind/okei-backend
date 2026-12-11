def log = new File(basedir, 'build.log').getText('UTF-8')
assert log.contains('O okei-devtools só pode entrar em escopo test')
assert log.contains('io.github.okeimind:okei-devtools')
