package io.github.okeimind.spikes.s2.shred;

import java.sql.Connection;
import java.sql.SQLException;

/** Abre uma conexão nova, em autocommit, com o papel de runtime do banco. */
@FunctionalInterface
public interface ConnectionSource {
  Connection open() throws SQLException;
}
