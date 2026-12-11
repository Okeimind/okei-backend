def log = new File(basedir, 'build.log').getText('UTF-8')
assert log.contains('Dependência banida por licença')
assert log.contains('org.example.itext.isca:pdf-lib')
