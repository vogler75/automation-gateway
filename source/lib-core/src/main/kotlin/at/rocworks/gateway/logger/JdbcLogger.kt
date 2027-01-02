package at.rocworks.gateway.logger

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.logger.LimitedLog
import at.rocworks.gateway.core.logger.LoggerBase
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.sql.*
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.Properties


class JdbcLogger(config: JsonObject) : LoggerBase(config) {
    private val url = config.getString("Url", "jdbc:postgresql://localhost:5432/postgres")
    private val username = config.getString("Username", "")
    private val password = config.getString("Password", "")

    override val uniqueTimeUnit = if (url.startsWith("jdbc:crate")) ChronoUnit.MILLIS else ChronoUnit.MICROS

    private val sqlDbType = config.getString("SqlDbType", "")
    private val sqlTableName = config.getString("SqlTableName", "frankenstein")
    private val sqlCreateTable = config.getBoolean("SqlCreateTable", true)
    private val sqlCreateStatements = config.getJsonArray("SqlCreateStatements", JsonArray()).map { it.toString() }

    // --------------------------------------------------------------------------------------------------------------

    private val sqlCreateTablePostgreSQL = listOf("""
        CREATE TABLE IF NOT EXISTS $sqlTableName
        (
            sys character varying(1000) NOT NULL,
            nodeid character varying(1000) NOT NULL,
            address text NULL,
            sourcetime timestamp with time zone NOT NULL,
            servertime timestamp with time zone NOT NULL,
            numericvalue numeric,
            stringvalue text,
            status character varying(255) ,
            CONSTRAINT ${sqlTableName}_pk PRIMARY KEY (sys, nodeid, sourcetime)
        );
    """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS ${sqlTableName}_sourcetime_ix ON ${sqlTableName}(sourcetime);")

    // A key can have 3072 bytes, which is too short for two columns with 1000 characters in utf8mb4.
    // In this case the first statement fails and the second one creates the table.
    private val sqlCreateTableMySQL = listOf(Pair(1000, 1000), Pair(250, 500)).map { (sysLength, nodeidLength) -> """
        CREATE TABLE IF NOT EXISTS $sqlTableName
        (
            sys varchar($sysLength) NOT NULL,
            nodeid varchar($nodeidLength) NOT NULL,
            address text,
            sourcetime timestamp(6) NOT NULL,
            servertime timestamp(6) NOT NULL,
            numericvalue double,
            stringvalue longtext,
            status varchar(255) ,
            CONSTRAINT ${sqlTableName}_pk PRIMARY KEY (sys, nodeid, sourcetime)
        );        
    """.trimIndent() } +
        "CREATE INDEX ${sqlTableName}_sourcetime_ix ON ${sqlTableName}(sourcetime);"

    private val sqlCreateTableMsSQL = listOf("""
        CREATE TABLE $sqlTableName
        (
            sys character varying(1000) NOT NULL,
            nodeid character varying(1000) NOT NULL,
            address varchar(MAX),
            sourcetime datetime2 NOT NULL,
            servertime datetime2 NOT NULL,
            numericvalue real,
            stringvalue varchar(MAX),
            status character varying(255) ,
            CONSTRAINT ${sqlTableName}_pk PRIMARY KEY (sys, nodeid, sourcetime) WITH (IGNORE_DUP_KEY = ON)
        );        
    """.trimIndent(),
        "CREATE INDEX ${sqlTableName}_sourcetime_ix ON ${sqlTableName}(sourcetime);")

    private val sqlCreateTableCrate = listOf("""
        CREATE TABLE IF NOT EXISTS $sqlTableName (
          "sys" TEXT, 
          "nodeid" TEXT,      
          "address" TEXT,
          "sourcetime" TIMESTAMP WITH TIME ZONE,
          "servertime" TIMESTAMP WITH TIME ZONE,
          "sourcetime_month" TIMESTAMP WITH TIME ZONE GENERATED ALWAYS AS date_trunc('month', "sourcetime"),
          "numericvalue" DOUBLE,
          "stringvalue" TEXT,
          "status" TEXT,
          PRIMARY KEY (sourcetime_month, sourcetime, sys, nodeid)
        ) CLUSTERED INTO 4 SHARDS PARTITIONED BY ("sourcetime_month");   
    """.trimIndent())

    private val sqlCreateTableHSQL = listOf("""
        CREATE TABLE IF NOT EXISTS $sqlTableName
        (
            sys varchar(1000) NOT NULL,
            nodeid varchar(1000) NOT NULL,
            address longvarchar,
            sourcetime timestamp with time zone NOT NULL,
            servertime timestamp with time zone NOT NULL,
            numericvalue numeric,
            stringvalue longvarchar,
            status varchar(255),
            CONSTRAINT ${sqlTableName}_pk PRIMARY KEY (sys, nodeid, sourcetime)
        );
    """.trimIndent())

    private val sqlCreateTableQuestDB = listOf("""
        CREATE TABLE IF NOT EXISTS $sqlTableName (
            sys symbol,
            nodeid symbol,
            address symbol,            
            sourcetime timestamp,
            servertime timestamp,
            numericvalue double,
            stringvalue varchar,
            status varchar
        ) TIMESTAMP (sourcetime) PARTITION BY MONTH
    """.trimIndent(),
        "ALTER TABLE $sqlTableName DEDUP ENABLE UPSERT KEYS (sourcetime, sys, nodeid)"
    )

    private val sqlCreateTableRisingWave = listOf("""
        CREATE TABLE IF NOT EXISTS $sqlTableName (
            sys VARCHAR,
            nodeid VARCHAR,
            address VARCHAR, 
            sourcetime TIMESTAMPTZ, 
            servertime TIMESTAMPTZ,
            numericvalue NUMERIC, 
            stringvalue VARCHAR, 
            status VARCHAR, 
            PRIMARY KEY (sys, nodeid, sourcetime)         
         )
    """.trimIndent())

    // --------------------------------------------------------------------------------------------------------------

    private var sqlInsertStatement = config.getString("SqlInsertStatement", "")

    private val sqlInsertStatementPostgreSQL =  """
        INSERT INTO $sqlTableName (sys, nodeid, address, sourcetime, servertime, numericvalue, stringvalue, status)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT DO NOTHING 
        """.trimIndent()

    private val sqlInsertStatementMySQL = """
        INSERT IGNORE INTO $sqlTableName (sys, nodeid, address, sourcetime, servertime, numericvalue, stringvalue, status)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)        
        """.trimIndent()

    private val sqlInsertStatementMsSQL = """
        INSERT INTO $sqlTableName (sys, nodeid, address, sourcetime, servertime, numericvalue, stringvalue, status)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)        
        """.trimIndent()

    private val sqlInsertStatementCrate =  """
        INSERT INTO $sqlTableName (sys, nodeid, address, sourcetime, servertime, numericvalue, stringvalue, status)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT DO NOTHING
        """.trimIndent()

    private val sqlInsertStatementHSQL = """
        INSERT INTO $sqlTableName (sys, nodeid, address, sourcetime, servertime, numericvalue, stringvalue, status)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)        
        """.trimIndent()

    private val sqlInsertStatementQuestDB = """
        INSERT INTO $sqlTableName (sys, nodeid, address, sourcetime, servertime, numericvalue, stringvalue, status)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)        
    """.trimIndent()

    private val sqlInsertStatementRisingWave = """
        INSERT INTO $sqlTableName (sys, nodeid, address, sourcetime, servertime, numericvalue, stringvalue, status) 
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
    """.trimIndent()

    // --------------------------------------------------------------------------------------------------------------

    private val sqlQueryStatement = config.getString("SqlQueryStatement", """
        SELECT sourcetime, servertime, numericvalue, stringvalue, status
         FROM $sqlTableName 
         WHERE sys = ? AND address = ? AND sourcetime >= ? AND sourcetime <= ? 
        """.trimIndent())

    // --------------------------------------------------------------------------------------------------------------

    @Volatile
    private var writeConnection: Connection? = null
    @Volatile
    private var readConnection: Connection? = null
    private var canCheckConnection = false // not every driver supports it
    private var databaseProductName = ""

    override fun open(): Future<Unit> {
        val promise = Promise.promise<Unit>()
        var connection: Connection? = null
        try {
            logger.info("Open connection...")
            closeConnections()
            connection = getConnection()
            databaseProductName = connection.metaData.databaseProductName
            val databaseProductVersion = connection.metaData.databaseProductVersion
            logger.info("Database product name [$databaseProductName] [$databaseProductVersion] DbType [$sqlDbType]")
            connection.autoCommit = false

            // Insert SQL
            if (sqlInsertStatement == "") {
                sqlInsertStatement = when (databaseProductName) {
                    "MySQL" -> sqlInsertStatementMySQL
                    "Crate" -> sqlInsertStatementCrate
                    "PostgreSQL" -> when (sqlDbType) {
                        "QuestDB" -> sqlInsertStatementQuestDB
                        "RisingWave" -> sqlInsertStatementRisingWave
                        else -> sqlInsertStatementPostgreSQL
                    }
                    "Microsoft SQL Server" -> sqlInsertStatementMsSQL
                    "HSQL Database Engine" -> sqlInsertStatementHSQL
                    else -> sqlInsertStatement
                }
            }

            if (sqlInsertStatement == "") {
                logger.severe("Please provide a sqlInsertStatement in config file!")
            }

            // Create Table
            if (sqlCreateTable) {
                sqlCreateStatements.ifEmpty {
                    when (databaseProductName) {
                        "MySQL" -> sqlCreateTableMySQL
                        "Crate" -> sqlCreateTableCrate
                        "PostgreSQL" -> when (sqlDbType) {
                            "QuestDB" -> sqlCreateTableQuestDB
                            "RisingWave" -> sqlCreateTableRisingWave
                            else -> sqlCreateTablePostgreSQL
                        }
                        "Microsoft SQL Server" -> sqlCreateTableMsSQL
                        "HSQL Database Engine" -> sqlCreateTableHSQL
                        else -> listOf()
                    }
                }.forEach { sql -> createTable(connection, sql) }
            }

            canCheckConnection = isValid(connection)
            this.readConnection = getConnection()
            // The writer thread uses the connection as soon as it is set
            this.writeConnection = connection

            promise.complete()
            logger.info("Open connection done [$databaseProductName] [$databaseProductVersion]")
        } catch (e: SQLException) {
            logger.severe("SQL Exception: ${e.message}")
            closeQuietly(connection)
            promise.fail(e)
        }
        return promise.future()
    }

    private fun createTable(connection: Connection, sql: String) {
        try {
            connection.createStatement().use { it.execute(sql) }
            connection.commit()
        } catch (e: Exception) {
            logger.warning("Create table exception [${e.message}]")
            connection.rollback()
        }
    }

    /**
     * These drivers would wait forever for a server that accepts the connection but does not answer, and the logger could
     * not be stopped. The time is only limited until the connection is open, statements can take longer.
     */
    private fun getConnection(): Connection {
        val properties = Properties()
        if (username != "" || password != "") {
            properties["user"] = username
            properties["password"] = password
        }
        val loginTimeout = when {
            "socketTimeout" in url -> null // the user has set it, also for the statements
            url.startsWith("jdbc:postgresql:") -> "$LOGIN_SECONDS"
            url.startsWith("jdbc:mysql:") -> "${LOGIN_SECONDS * 1000}"
            else -> null
        } ?: return DriverManager.getConnection(url, properties)
        properties["socketTimeout"] = loginTimeout
        return DriverManager.getConnection(url, properties).also { it.setNetworkTimeout(Runnable::run, 0) }
    }

    override fun close(): Future<Unit> {
        closeConnections()
        skippedRows.flush()
        duplicateRows.flush()
        return Future.succeededFuture()
    }

    private fun closeConnections() {
        closeQuietly(readConnection)
        readConnection = null
        closeQuietly(writeConnection)
        writeConnection = null
    }

    private fun closeQuietly(connection: Connection?) {
        try {
            connection?.close()
        } catch (e: SQLException) {
            logger.fine { "Error closing the connection [${e.message}]" }
        }
    }

    override fun isEnabled(): Boolean {
        return writeConnection != null
    }

    // --------------------------------------------------------------------------------------------------------------

    private enum class Failure {
        CONNECTION, // connect again and repeat
        READ_ONLY,  // the same, but the values are never the reason
        TEMPORARY,  // repeat, the values are not the reason
        REFUSED,    // missing table or permission, but it can also be a rule for single rows
        DATA,       // the database does not accept the values
        UNKNOWN
    }

    /** A part of the block which is not written yet. */
    private class Part(val rows: List<DataPoint>, var failedAt: Long? = null, var connectionFailures: Int = 0) {
        var proofs = 0

        /** It has failed before, and other rows were written since then. */
        fun isProven(written: Long) = failedAt.let { it != null && written > it }
    }

    companion object {
        private const val LOGIN_SECONDS = 20 // less than the time that the stop of a component may take
        private const val CONNECTION_CHECK_SECONDS = 5
        private const val MAX_FAILED_ROWS = 100
        private const val MAX_ROW_FAILURES = 2
        private const val MAX_CONNECTION_FAILURES = 3
        private const val MAX_ADDITIONAL_ROWS = 100
        private const val MAX_UNPROVEN_ROWS = 10_000
        private const val MAX_MESSAGE_LENGTH = 300

        // Error codes of databases which don't report a meaningful SQLState
        private val MYSQL_READ_ONLY = setOf(1290, 1792, 1836)
        private val MYSQL_TEMPORARY = setOf(1021, 1030, 1037, 1041, 1114, 1205, 1213, 3024)
        private const val MYSQL_DUPLICATE_KEY = 1062
        private val MSSQL_READ_ONLY = setOf(976, 978, 3906)
        // Locks, disk or log full, out of memory
        private val MSSQL_TEMPORARY = setOf(701, 802, 1101, 1105, 1204, 1205, 1222, 3960, 8645, 9002)
        // Missing table or column, permissions
        private val MSSQL_REFUSED = setOf(207, 208, 229, 230)
        // Overflow, conversion, row or index entry too long, text too long, invalid number
        private val MSSQL_DATA = setOf(220, 232, 241, 242, 511, 1946, 2628, 8023, 8114, 8115, 8152)
        private val MSSQL_TEXT_TOO_LONG = setOf(2628, 8152)
        private val MSSQL_DUPLICATE_KEY = setOf(2601, 2627)
    }

    /** Upper limit of the milliseconds between two attempts, in addition to the pause of the queue */
    internal var maxRetryPause = 10_000L
    internal var connectRetryPause = 5_000L
    override val connectRetryTime get() = connectRetryPause

    // All of this belongs to the writer thread
    private var block: List<DataPoint> = listOf()
    private val pending = ArrayDeque<Part>()
    private var written = 0L // rows, without ignored duplicates
    private var failedAttempts = 0

    private val skippedRows = LimitedLog(logger, "values were skipped, because the database rejected them", 10)
    private val duplicateRows = LimitedLog(logger, "values were skipped, because the table already has a value with the same key", 1)

    override fun writeExecutor() {
        val connection = this.writeConnection
        if (connection == null || connection.isClosed) {
            if (connectionStatus.isConnected) connectionStatus.disconnected("Connection is closed")
            if (!isStopping()) reconnect()
            Thread.sleep(100)
            return
        }

        skippedRows.flushAfterInterval()
        duplicateRows.flushAfterInterval()

        val polled = ArrayList<DataPoint>()
        if (pollDatapointBlock { polled.add(it) } == 0) return

        // The queue repeats a block until it is committed, but parts of it can be written already
        if (polled.size != block.size || polled.first() !== block.first()) {
            block = polled
            pending.clear()
            pending.add(Part(polled))
        }

        if (writePending(connection)) {
            commitDatapointBlock()
            block = listOf()
            failedAttempts = 0
        } else {
            pauseAfterFailure()
        }
    }

    private fun pauseAfterFailure() {
        val end = System.nanoTime() + minOf(failedAttempts * 1000L, maxRetryPause) * 1_000_000
        failedAttempts++
        while (!isStopping() && System.nanoTime() < end) Thread.sleep(100)
    }

    /** Returns false when the rest must be repeated later. */
    private fun writePending(connection: Connection): Boolean {
        var failedRows = 0
        while (pending.isNotEmpty()) {
            val part = pending.removeFirst()
            val error = write(connection, part)
            if (error == null) {
                failedRows = 0
                continue
            }
            writeFailed()
            val failure = rollback(connection, error)
            val connectionLost = failure == Failure.CONNECTION || failure == Failure.READ_ONLY
            if (failure == Failure.CONNECTION) part.connectionFailures++
            when {
                failure == Failure.DATA && part.rows.size == 1 -> {
                    skip(part.rows.first(), error)
                    continue
                }
                failure == Failure.READ_ONLY || failure == Failure.TEMPORARY -> pending.addFirst(part)
                // A row can also be the reason for a closed connection, for example when it is too big for the server
                failure == Failure.CONNECTION && part.connectionFailures < MAX_CONNECTION_FAILURES && part.rows.size > 1 -> pending.addFirst(part)
                part.rows.size > 1 -> {
                    split(part)
                    if (!connectionLost) continue
                }
                countProof(part) >= (if (failure == Failure.CONNECTION) MAX_CONNECTION_FAILURES else MAX_ROW_FAILURES) -> {
                    skip(part.rows.first(), error)
                    if (!connectionLost) continue
                }
                else -> {
                    pending.addLast(part) // try others first
                    failedRows++
                    if (!connectionLost && failedRows < minOf(MAX_FAILED_ROWS, pending.size)) continue
                    addRowsForProof()
                }
            }
            if (connectionLost) connectionLost(messageOf(error)) else connectionStatus.error(messageOf(error))
            if (pending.isEmpty()) return true
            logger.severe("Error writing batch, repeat it later [${messageOf(error)}]")
            return false
        }
        return true
    }

    private fun connectionLost(reason: String) {
        connectionStatus.disconnected(reason)
        closeConnections()
        if (!isStopping()) reconnect()
    }

    override fun checkConnection(): Boolean {
        val connection = this.writeConnection
        if (connection == null || !canCheckConnection) return false
        if (isValid(connection)) return true
        logger.warning("The connection is lost, connect again")
        connectionLost("Connection lost")
        return false
    }

    private fun split(part: Part) {
        val half = part.rows.size / 2
        listOf(part.rows.subList(half, part.rows.size), part.rows.subList(0, half)).forEach {
            pending.addFirst(Part(it, written, part.connectionFailures))
        }
    }

    /** A single row is only the reason for an error if it fails again and again after other rows were written. */
    private fun countProof(part: Part): Int {
        if (part.isProven(written)) part.proofs++
        part.failedAt = written
        return part.proofs
    }

    /** Without other rows it would stay unclear if the rest of the block or the database is the reason. */
    private fun addRowsForProof() {
        if (pending.size >= writeParameterBlockSize + MAX_UNPROVEN_ROWS) return
        if (pending.any { it.rows.size > 1 || it.failedAt == null || it.isProven(written) }) return
        val rows = ArrayList<DataPoint>()
        if (extendDatapointBlock(MAX_ADDITIONAL_ROWS) { rows.add(it) } == 0) return
        block = block + rows
        pending.addFirst(Part(rows))
    }

    private fun write(connection: Connection, part: Part): Exception? =
        try {
            val results = execute(connection, part.rows)
            connection.commit()
            val before = written
            val rejected = part.rows.filterIndexed { index, _ -> results.getOrNull(index) == Statement.EXECUTE_FAILED }
            valuesWritten(part.rows.size - rejected.size)
            // An ignored duplicate has the result 0, and doesn't show that the database can write
            written += results.count { it != 0 && it != Statement.EXECUTE_FAILED }
            if (written > before) failedAttempts = 0
            // The reason is only reported for single rows
            rejected.asReversed().forEach { pending.addFirst(Part(listOf(it), before)) }
            null
        } catch (e: Exception) {
            e
        }

    /** Returns the results of the rows. Some drivers report a rejected row there, without an exception. */
    private fun execute(connection: Connection, rows: List<DataPoint>): IntArray =
        connection.prepareStatement(sqlInsertStatement).use { statement ->
            if (rows.size == 1) {
                setParameters(statement, rows.first())
                intArrayOf(statement.executeUpdate()) // some drivers don't report the reason for a batch
            } else {
                rows.forEach {
                    setParameters(statement, it)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
        }

    private fun rollback(connection: Connection, error: Exception): Failure {
        val failure = failureOf(error)
        if (failure == Failure.CONNECTION || failure == Failure.READ_ONLY) return failure
        val done = try {
            connection.rollback()
            true
        } catch (e: SQLException) {
            false
        }
        return if ((!done || failure != Failure.DATA) && !isValid(connection)) Failure.CONNECTION else failure
    }

    private fun isValid(connection: Connection): Boolean =
        try {
            connection.isValid(CONNECTION_CHECK_SECONDS)
        } catch (e: SQLException) {
            false
        }

    private fun errorsOf(error: Exception): List<SQLException> =
        if (error is SQLException) error.filterIsInstance<SQLException>() else listOf()

    private fun failureOf(error: Exception): Failure =
        errorsOf(error).map(::failureOf).minOrNull() ?: Failure.UNKNOWN

    private fun failureOf(error: SQLException): Failure {
        val state = error.sqlState ?: ""
        val isMySQL = databaseProductName == "MySQL"
        val isMsSQL = databaseProductName == "Microsoft SQL Server"
        return when {
            // After a failover the connection can lead to a server which is read-only now
            isMySQL && error.errorCode in MYSQL_READ_ONLY -> Failure.READ_ONLY
            isMsSQL && error.errorCode in MSSQL_READ_ONLY -> Failure.READ_ONLY
            state.startsWith("25") -> Failure.READ_ONLY
            error is SQLRecoverableException
                    || error is SQLNonTransientConnectionException
                    || error is SQLTransientConnectionException
                    || error is SQLInvalidAuthorizationSpecException -> Failure.CONNECTION
            listOf("08", "28", "57P").any { state.startsWith(it) } -> Failure.CONNECTION
            isMySQL && error.errorCode in MYSQL_TEMPORARY -> Failure.TEMPORARY
            isMsSQL && error.errorCode in MSSQL_TEMPORARY -> Failure.TEMPORARY
            error is SQLTransientException -> Failure.TEMPORARY
            // Deadlock, disk full, locked, canceled, system error, timeout
            listOf("40", "53", "55", "57", "58", "HYT").any { state.startsWith(it) } -> Failure.TEMPORARY
            state.startsWith("42") || (isMsSQL && error.errorCode in MSSQL_REFUSED) -> Failure.REFUSED
            isMsSQL && error.errorCode in MSSQL_DATA -> Failure.DATA
            error is SQLDataException || error is SQLIntegrityConstraintViolationException -> Failure.DATA
            // Invalid value, constraint, check option, limits like the size of an index entry
            listOf("22", "23", "44", "54").any { state.startsWith(it) } -> Failure.DATA
            else -> Failure.UNKNOWN
        }
    }

    private fun isDuplicateKey(error: Exception): Boolean = errorsOf(error).any {
        it.sqlState == "23505"
                || (databaseProductName == "MySQL" && it.errorCode == MYSQL_DUPLICATE_KEY)
                || (databaseProductName == "Microsoft SQL Server" && it.errorCode in MSSQL_DUPLICATE_KEY)
    }

    private fun isTextTooLong(error: Exception): Boolean = errorsOf(error).any {
        it.sqlState == "22001" || (databaseProductName == "Microsoft SQL Server" && it.errorCode in MSSQL_TEXT_TOO_LONG)
    }

    // The message of a batch can contain the whole statement with its values
    private fun messageOf(error: Exception): String {
        val reason = (error as? BatchUpdateException)?.nextException ?: error
        return (reason.message ?: reason.toString()).replace(Regex("\\s+"), " ").take(MAX_MESSAGE_LENGTH)
    }

    private fun skip(row: DataPoint, error: Exception) {
        val value = "Value of [${row.topic.topicName}] with source time [${row.value.sourceTimeAsISO()}] skipped"
        if (isDuplicateKey(error)) {
            duplicateRows.add { "$value, the table already has a value with the same key" }
        } else {
            valuesLost(1)
            skippedRows.add {
                val hint = if (isTextTooLong(error)) ". A column of the table is too short, see \"Column sizes\" in doc/databases.md" else ""
                "$value, the database rejected it [${messageOf(error)}]$hint"
            }
        }
    }

    // PostgreSQL refuses texts with a zero character, for example of a binary MQTT payload
    private fun textOf(text: String): String =
        if (databaseProductName == "PostgreSQL") text.replace('\u0000', '\uFFFD') else text

    private fun setParameters(statement: PreparedStatement, row: DataPoint) {
        try {
            statement.setString(1, textOf(row.topic.systemName))
            statement.setString(2, textOf(row.topic.getNodeOrBrowsePath()))
            statement.setString(3, textOf(row.topic.getBrowsePathOrNode().toString()))
            statement.setTimestamp(4, Timestamp.from(row.value.sourceTime()))
            statement.setTimestamp(5, Timestamp.from(row.value.serverTime()))
            // Most databases have no number for NaN and Infinity
            val doubleValue = row.value.valueAsDouble()?.takeIf { it.isFinite() }
            if (doubleValue != null) {
                statement.setDouble(6, doubleValue)
                statement.setNull(7, Types.VARCHAR)
            } else {
                statement.setNull(6, Types.DOUBLE)
                statement.setString(7, textOf(row.value.valueAsString()))
            }
            statement.setString(8, textOf(row.value.statusAsString()))
        } catch (e: RuntimeException) {
            throw SQLDataException("Invalid value: $e", e) // for example a time outside the range of a timestamp
        }
    }

    override fun queryExecutor(
        system: String,
        nodeId: String,
        fromTimeMS: Long,
        toTimeMS: Long,
        result: (Boolean, List<List<Any?>>?) -> Unit
    ) {
        val connection = this.readConnection
        if (connection != null)
        {
            try {
                connection.prepareStatement(sqlQueryStatement).use { stmt ->
                    val data = mutableListOf<List<Any>>()
                    stmt.setString(1, system)
                    stmt.setString(2, nodeId)
                    stmt.setTimestamp(3, Timestamp(fromTimeMS))
                    stmt.setTimestamp(4, Timestamp(toTimeMS))
                    val rs = stmt.executeQuery()
                    while (rs.next()) {
                        // source time, server time, numeric value, string value, status
                        val value = if (rs.getObject(3) != null) {
                            rs.getDouble(3)
                        } else {
                            rs.getString(4)
                        }
                        data.add(
                            listOf(
                                rs.getTimestamp(1).toInstant(), // sourcetime
                                rs.getTimestamp(2).toInstant(), // servertime
                                value, // value
                                rs.getString(5)  // status
                            )
                        )
                    }
                    result(true, data)
                }
            } catch (e: SQLException) {
                logger.severe("Error executing query [${e.message}]")
                result(false, null)
            }
        } else {
            result(false, null)
        }
    }

    override fun sqlExecutor(sql: String, result: (Boolean, List<List<Any?>>) -> Unit) {
        val connection = this.readConnection
        if (connection != null)
        {
            try {
                connection.prepareStatement(sql).use { stmt ->
                    val data = mutableListOf<List<Any?>>()
                    val rs = stmt.executeQuery()
                    val range = 1..rs.metaData.columnCount
                    data.add(range.map { rs.metaData.getColumnName(it) })
                    while (rs.next()) {
                        data.add(range.map { index ->
                            val value = rs.getObject(index)
                            if (value == null) null
                            else when (value) {
                                is OffsetDateTime -> value.toString()
                                else -> value
                            }
                        })
                    }
                    result(true, data)
                }
            } catch (e: SQLException) {
                logger.severe("Error executing query [${e.message}]")
                result(true, listOf(listOf(e.message ?: "Unknown error")))
            }
        } else {
            result(true, listOf(listOf("No connection")))
        }
    }
}