package ksl.examples.general.utilities

import ksl.utilities.io.dbutil.H2Db

class TestDbWork {
}

fun main(){
    val db = H2Db.createDatabase("TestSPDb")

    val list = db.tableNames("PUBLIC")
    println(list.toString())

    println(db)
}