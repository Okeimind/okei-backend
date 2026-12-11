def log = new File(basedir, 'build.log').getText('UTF-8')
assert log.contains('There are some forbidden licenses used')
assert log.contains('License: \'CC0-1.0\'')
