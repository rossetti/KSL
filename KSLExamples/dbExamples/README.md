# dbExamples

This folder holds the example database scripts and workbooks used by the database examples in
`ksl.examples.general.utilities` (`DBExamples`, `DatabaseFactoryTest` and `MiscDbTesting`), and is where those
examples create their databases.

- `SPDatabase_*.sql`: scripts that build the supplier and parts (SP) database, whole or in parts (tables, inserts,
  constraints), and a PostgreSQL version.
- `SP_To_DB.xlsx`: the SP data as a workbook, for importing into a database.
- `SP_To_Excel.xlsx`: an SP database exported to a workbook.
- `postgresDB.properties`: connection properties for a local PostgreSQL server, for the PostgreSQL examples.

The scripts that create KSL results databases are not copied here: KSLCore ships them as resources
(`KSL_SQLite.sql` for SQLite, `KSL_Db.sql` for H2, PostgreSQL and Derby), and the examples read them from there.
