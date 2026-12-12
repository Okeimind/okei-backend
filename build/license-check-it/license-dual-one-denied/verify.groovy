def log = new File(basedir, 'build.log').getText('UTF-8')
assert log.contains('BUILD SUCCESS')
assert !log.contains('There are some forbidden licenses used')
['dual-mit-gpl-lib', 'dual-gpl-mit-lib'].each { artifact ->
  assert log.contains("com.example.isca:${artifact}:0.0.0-isca")
}
assert log.count("but also it is licensed under 'MIT'") >= 2
