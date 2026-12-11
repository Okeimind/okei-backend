def log = new File(basedir, 'build.log').getText('UTF-8')
assert log.contains('There are some forbidden licenses used')
assert log.contains('License: \'AGPL-3.0\'')
assert log.contains('com.example.isca:agpl-lib')
