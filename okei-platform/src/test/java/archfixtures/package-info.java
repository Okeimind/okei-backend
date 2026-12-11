/**
 * Classes-isca do {@code ArchitectureTest}. Cada subpacote imita a raiz {@code io.github.okeimind}
 * para uma regra: as classes que violam a regra ficam ao lado das que a cumprem. O pacote fica fora
 * de {@code io.github.okeimind} para que a varredura de componentes do Spring não registre as iscas
 * nos testes de contexto, e a importação do código de produção também não as alcança.
 */
package archfixtures;
