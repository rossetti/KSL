package ksl.examples.general.utilities

import kotlin.time.Clock
import ksl.examples.book.chapter4.DriveThroughPharmacy
import ksl.simulation.Model
import ksl.utilities.io.dbutil.*
import ksl.utilities.io.writeMarkDownTable
import ksl.utilities.random.rvariable.ExponentialRV
import org.jetbrains.kotlinx.dataframe.api.filter
import org.jetbrains.kotlinx.dataframe.api.schema
import java.nio.file.Path
import java.nio.file.Paths
import java.util.*

/**
 * The purpose of this class is to provide a series of examples that utilize some functionality within
 * the dbutil package
 */

fun main() {

//    DBExamples.createKSLDatabases()

//    DBExamples.createH2Database("TestH2")
    DBExamples.testKSLDatabase()

//    DBExamples.exampleExcelDbImport()
}

object DBExamples {
    var pathToWorkingDir: Path = Paths.get("").toAbsolutePath()
    var pathToDbExamples: Path = pathToWorkingDir.resolve("dbExamples")

    /**
     *  Creates an empty H2 database called [dbName]
     *  in the kslOutput/dbDir
     */
    fun createH2Database(dbName: String){
        val db = H2Db.createDatabase(dbName)

        val list = db.tableNames("PUBLIC")
        println(list.toString())

        println(db)
    }

    /**
     *   Uses the DriveThroughPharmacy model to create and attach multiple
     *   databases and executes the model. Output from the databases are written
     *   to markdown, Excel, and to CSV files
     */
    fun testKSLDatabase() {
        val model = Model("Drive Through Pharmacy", autoCSVReports = false)
        model.numberOfReplications = 10
        model.lengthOfReplication = 20000.0
        model.lengthOfReplicationWarmUp = 5000.0
        // add DriveThroughPharmacy to the main model
        val dtp = DriveThroughPharmacy(model, 1)
        dtp.arrivalRV.initialRandomSource = ExponentialRV(6.0, 1)
        dtp.serviceRV.initialRandomSource = ExponentialRV(3.0, 2)

        // this creates and attaches a KSLDatabase
//        val sdb = KSLDatabase.createSQLiteKSLDatabase("TestSQLiteKSLDb")
        val kdb = KSLDatabase.createH2KSLDatabase("TestH2KSLDb", model.outputDirectory.dbDir)
        KSLDatabaseObserver(model, kdb)
        // this also creates and attached another KSLDatabase, using the defaults
        val adb = KSLDatabaseObserver(model)

        model.simulate()
        model.print()

//        println("Exporting from sqlite to Excel")
//        adb.db.exportToExcel()

        kdb.writeAllTablesAsMarkdown()

        println()
        val df = kdb.withinRepViewStatistics
        println(df.schema())
        println(df)

        df.writeMarkDownTable()

        val filter = df.filter { it["exp_name"] == "Experiment_1" }["stat_name"].values()

        println("Found = " + filter.count())

        val observations = kdb.withinReplicationObservationsFor("Experiment_1", "# in System")
        println(observations.toList())

        println(kdb.acrossReplicationStatistics)

        println("Exporting from db to csv")
        kdb.exportAllTablesAsCSV()
        println("Exporting from db to Excel")
        kdb.exportToExcel()

        println("Done!")
    }

    /**
     *  Illustrates the creation of a blank KSLDatabase based on SQLite, on an H2 file and in memory
     */
    fun createKSLDatabases() {
        val sdb = KSLDatabase.createSQLiteKSLDatabase("TestSQLiteKSLDb")
        println("created SQLite based KSLDatabase")
        println(sdb)
        println()
        val hdb = KSLDatabase.createH2KSLDatabase("TestH2KSLDb")
        println("created H2 based KSLDatabase")
        println(hdb)
        println()
        val mdb = KSLDatabase.createInMemoryKSLDatabase("TestInMemory")
        println("created in-memory KSLDatabase")
        println(mdb)
        mdb.close()
        println()
    }

    /**
     * This example shows how to create a new database from a creation script and perform some simple
     * operations on the database
     */
    fun createDbViaCreationScript() {
        // This is an H2 database which resides on the disk, in the file SP_Example_Db.mv.db.
        // A new database is created, replacing any earlier one of the same name.
        val db = H2Db.createDatabase("SP_Example_Db", pathToDbExamples)
        // We have only established the database, but there isn't anything in it.
        // Specify the path to the full SQL script file that will create the database structure and fill it.
        val script = pathToDbExamples.resolve("SPDatabase_FullCreate.sql")
        // Create a database creation execution task and execute it.
        val task: DbCreateTask = db.create().withCreationScript(script).execute()
        // You can print out the task to illustrate what it is
        // println(task);
        // You can even print out the script commands
        task.creationScriptCommands.forEach(::println)
        // Perform a simple select * command on the table SP
        db.printAllTablesAsText("PUBLIC")
    }

    /** Shows how to make a SP database from scripts and then writes the database to an Excel workbook
     *
     * @throws IOException an exception
     */
    fun exampleDbToExcelExport() {
        val dbName = "SP_To_Excel"
        // make the database
        val db: DatabaseIfc = H2Db.createDatabase(dbName, pathToDbExamples)
        // build the creation task
        val tables = pathToDbExamples.resolve("SPDatabase_Tables.sql")
        val inserts = pathToDbExamples.resolve("SPDatabase_Insert.sql")
        val alters = pathToDbExamples.resolve("SPDatabase_Alter.sql")
        val task: DbCreateTask = db.create().withTables(tables)
            .withInserts(inserts)
            .withConstraints(alters)
            .execute()
        println(task)
        db.printAllTablesAsText("PUBLIC")
        db.exportToExcel("PUBLIC", "${dbName}_${Clock.System.now()}", pathToDbExamples)
    }

    /** Shows how to create the SP database by importing from an Excel workbook
     *
     * @throws IOException the IO exception
     */
    fun exampleExcelDbImport() {
        val dbName = "SP_From_Excel"
        // make the database
        val db: DatabaseIfc = H2Db.createDatabase(dbName, pathToDbExamples)

        // builder the creation task
        val tables = pathToDbExamples.resolve("SPDatabase_Tables.sql")
        val inserts = pathToDbExamples.resolve("SPDatabase_Insert.sql")
        val alters = pathToDbExamples.resolve("SPDatabase_Alter.sql")
        val wbPath = pathToDbExamples.resolve("SP_To_DB.xlsx")
        db.create().withTables(tables)
            .withExcelData(wbPath, listOf("S", "P", "SP"))
            .withConstraints(alters)
            .execute()
        db.printAllTablesAsText("PUBLIC")
    }

    /**
     * This example shows how to create the SP database from a creation script and perform a simple
     * operation on the database.
     *
     * @return the created database
     */
    fun exampleSPCreationFromFullScript(): DatabaseIfc {
        // This is an H2 database which resides on the disk, in the file SP_FullCreate_Db.mv.db.
        // A new database is created, replacing any earlier one of the same name.
        val db = H2Db.createDatabase("SP_FullCreate_Db", pathToDbExamples)
        // We have only established the database, but there isn't anything in it.
        // Specify the path to the full SQL script file that will create the database structure and fill it.
        val script = pathToDbExamples.resolve("SPDatabase_FullCreate.sql")
        // Create a database creation execution task and execute it.
        val task: DbCreateTask = db.create().withCreationScript(script).execute()
        // Perform a simple select * command on the table SP
        db.printTableAsText(tableName = "SP", schemaName = "PUBLIC")
        return db
    }
}