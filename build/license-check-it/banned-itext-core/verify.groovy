def log = new File(basedir, 'build.log').getText('UTF-8')
assert log.contains('Dependência banida por licença')
assert log.contains('com.itextpdf:itext-core')
