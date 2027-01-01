package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.DataPoint

interface ILoggerQueue {
    /** Must be called before the queue is used, and again after a [close]. */
    fun open() {}

    /** Values which are not committed stay in a queue on disk. Must not fail when the queue is not open. */
    fun close() {}

    fun isQueueFull() : Boolean
    fun getSize(): Int
    fun getCapacity(): Int

    /** The size and the capacity are numbers of bytes, otherwise of values */
    val isSizeInBytes: Boolean

    /** The values are still there when the process is started again */
    val isPersistent: Boolean

    /**
     * Number of values that get lost when the process ends, because they are neither written nor on disk.
     * To be called by the thread that polls the values, or after it has ended.
     */
    fun getUnsavedCount(): Int = 0

    fun add(dp: DataPoint)

    fun pollBlock(handler: (DataPoint)->Unit): Int

    /** Adds more values to the block which is not committed yet, without waiting for them. */
    fun extendBlock(maxCount: Int, handler: (DataPoint)->Unit): Int

    fun pollCommit()
}
