package at.rocworks.gateway.core.service

import java.util.LinkedList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.Filter
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

class ComponentLogger(private val className: String, private val id: String) : Handler() {
    private val max = 1000
    private val log = ConcurrentLinkedQueue<LogRecord>()

    companion object {
        private const val MAX_START = 3000
        private const val MAX_END = 1000

        private val loggers = ConcurrentHashMap<String, ComponentLogger>()

        private fun getId(className: String, id: String="") = "$className"+(if (id.isNotEmpty()) "/$id" else "")

        fun getLogger(className: String, id: String=""): Logger {
            val logger = Logger.getLogger(getId(className, id))
            val memoryHandler = ComponentLogger(className, id)
            logger.addHandler(memoryHandler)
            logger.filter = Filter { record ->
                record.message = shorten(record.message)
                true
            }
            return logger
        }

        /** Messages can contain texts of clients, and many of them are kept in memory. The reason of an error is often at the end. */
        private fun shorten(text: String?): String? {
            val omitted = (text ?: return null).length - MAX_START - MAX_END
            return if (omitted <= 0) text else text.take(MAX_START) + "...[$omitted characters omitted]..." + text.takeLast(MAX_END)
        }

        private fun addLogger(className: String, id: String, logger: ComponentLogger) = loggers.put(getId(className, id), logger)
        private fun delLogger(className: String, id: String) = loggers.remove(getId(className, id))

        fun getMessages(className: String, id: String, last: Int): List<LogRecord> {
            return loggers[getId(className, id)]?.getMessages(last) ?: listOf()
        }

        /** The messages of all classes that log with this id, not sorted. */
        fun getMessages(id: String, isClass: (String) -> Boolean): List<LogRecord> =
            loggers.values.filter { it.id == id && isClass(it.className) }.flatMap { it.getMessages(0) }
    }

    init {
        addLogger(className, id, this)
    }

    override fun publish(record: LogRecord) {
        log.add(record)
        if (log.size > max)
            log.remove()
    }

    override fun flush() {
        log.clear()
    }

    override fun close() {
        log.clear()
        delLogger(className, id)
    }

    fun getMessages(last: Int): List<LogRecord> {
        return if (last<=0) {
            log.toList()
        }
        else {
            log.toList().takeLast(last)
        }
    }
}