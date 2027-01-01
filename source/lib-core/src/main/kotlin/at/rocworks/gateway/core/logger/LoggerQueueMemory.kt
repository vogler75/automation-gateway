package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.DataPoint
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

class LoggerQueueMemory(
    private val logger: Logger,
    private val writeParameterQueueSize: Int,
    private val writeParameterBlockSize: Int,
    private val writeQueuePollTimeout: Long,
    private val onLost: (Int) -> Unit = {}
) : ILoggerQueue {
    private val writeValueQueue = ArrayBlockingQueue<DataPoint>(writeParameterQueueSize)
    private var writeValueQueueFull = false

    private val outputBlock = arrayListOf<DataPoint>()

    override fun isQueueFull(): Boolean = writeValueQueueFull
    override fun getCapacity(): Int = writeParameterQueueSize
    override fun getSize(): Int = writeValueQueue.size
    override val isSizeInBytes get() = false
    override val isPersistent get() = false
    override fun getUnsavedCount(): Int = writeValueQueue.size + outputBlock.size

    override fun add(dp: DataPoint) {
        try {
            writeValueQueue.add(dp)
            if (writeValueQueueFull) {
                writeValueQueueFull = false
                logger.warning("Logger write queue not full anymore. [${getSize()}]")
            }
        } catch (e: IllegalStateException) {
            onLost(1)
            if (!writeValueQueueFull) {
                writeValueQueueFull = true
                logger.warning("Logger write queue is full! [${getSize()}]")
            }
        }
    }

    private fun pollWait(): DataPoint? = writeValueQueue.poll(writeQueuePollTimeout, TimeUnit.MILLISECONDS)

    private fun pollNoWait(): DataPoint? = writeValueQueue.poll()

    override fun pollBlock(handler: (DataPoint)->Unit): Int {
        if (outputBlock.isNotEmpty()) {
            logger.warning("Repeat last data block in one second...")
            Thread.sleep(1000)
            logger.warning("Repeat last data block.")
            outputBlock.forEach(handler)
            return outputBlock.size
        } else {
            var point: DataPoint? = pollWait()
            while (point != null) {
                if (point.value.sourceTime.epochSecond > 0) {
                    outputBlock.add(point)
                    handler(point)
                } else onLost(1)
                point = if (outputBlock.size < writeParameterBlockSize) pollNoWait() else null
            }
            return outputBlock.size
        }
    }

    override fun extendBlock(maxCount: Int, handler: (DataPoint)->Unit): Int {
        var count = 0
        while (count < maxCount) {
            val point = pollNoWait() ?: break
            if (point.value.sourceTime.epochSecond > 0) {
                outputBlock.add(point)
                handler(point)
                count++
            } else onLost(1)
        }
        return count
    }

    override fun pollCommit() {
        outputBlock.clear()
    }
}