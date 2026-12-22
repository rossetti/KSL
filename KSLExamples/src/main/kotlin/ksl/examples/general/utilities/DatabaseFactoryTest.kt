package ksl.examples.general.utilities

import ksl.utilities.io.KSL
import ksl.utilities.io.dbutil.*
import java.nio.file.Path
import java.nio.file.Paths
import javax.sql.DataSource

class DatabaseFactoryTest {

}
var pathToWorkingDir: Path = Paths.get("").toAbsolutePath()
var pathToDbExamples: Path = pathToWorkingDir.resolve("dbExamples")

fun main() {
//   testSQLite()
//    testSQLite2()
//    testCreateH2DbCreation()

//    testDatabaseCreation()

    // the postgres tests assume that postgres is installed on the local machine
    // and there is a user called test with pw test with appropriate privileges on the server
//    testPostgresLocalHost()
//    testPostgresLocalHostKSLDb()
    testPGConnection()
//    createPostgresLocalHostKSLDb()
}

/**
 *  This example assumes that the KSL database already exists on the server
 *  and this makes a connection to it.
 */
fun testPGConnection() {
    val kslDb = KSLDatabase.connectPostgresKSLDatabase(
        dbName = "test", user = "test", pWord = "test"
    )
    val df = kslDb.acrossReplicationStatistics
    print(df)
}

fun testSQLite() {
    val database = SQLiteDb.createDatabase("someDB.db")
    database.executeCommand("drop table if exists person")
    database.executeCommand("create table person (id integer, name string)")
    println(database)
    val allTableNames = database.userDefinedTables
    for ((s, t) in allTableNames) {
        println("Schema: $s Table: ${t.joinToString(prefix = "[", postfix = "]", separator = ", ")}")
    }
    database.executeCommand("insert into person values(1, 'PersonA')")
    database.executeCommand("insert into person values(2, 'PersonB')")
    database.printTableAsText(tableName = "person")
    println()
    database.printTableAsMarkdown(tableName = "person")
    database.exportToExcel(tableNames = listOf("person"))
    database.printInsertQueries(tableName = "person")
}

fun testSQLite2() {
    val database = SQLiteDb.openDatabase("someDB.db")
    database.printTableAsText(tableName = "person")
    println("Done!")
}

fun testDatabaseCreation() {
    val name = "TestH2Db"
    val database = H2Db.createDatabase(name, KSL.dbDir)
    println(database)
}

fun testCreateH2DbCreation(){
    val db = H2Db.createDatabase("TestSPDb")
    println(db)
}

fun testPostgresLocalHost() {
    val dbName = "test"
    val user = "test"
    val pw = "test"
    val dataSource: DataSource = PostgresDb.createDataSourceWithLocalHost(dbName, user, pw)
    // make the database
    val db = Database(dataSource, dbName)
    // builder the creation task
    val pathToCreationScript: Path = pathToDbExamples.resolve("SPDatabase_Postgres.sql")
    val task = db.create().withCreationScript(pathToCreationScript).execute()
    System.out.println(task)
    task.creationScriptCommands.forEach(System.out::println)
    db.printTableAsText("s")
}

fun testPostgresLocalHostKSLDb() {
    val dbName = "test"
    val user = "test"
    val pw = "test"
    val dataSource: DataSource = PostgresDb.createDataSourceWithLocalHost(dbName, user, pw)
    // make the database
    val db = Database(dataSource, dbName)
    db.executeCommand("DROP SCHEMA IF EXISTS ksl_db CASCADE")
    // build the creation task from the script KSL ships as a resource
    val creationScript = KSLDatabase::class.java.classLoader.getResource("KSL_Db.sql")!!
    val task = db.create().withCreationScript(Path.of(creationScript.toURI())).execute()
    System.out.println(task)
    task.creationScriptCommands.forEach(System.out::println)
    db.printTableAsText("simulation_run", "ksl_db")

}

fun createPostgresLocalHostKSLDb(){
    val db = KSLDatabase.createPostgresSQLKSLDatabase(dbName = "test", user = "test", pWord = "test")
    db.printAllTablesAsText()
}