package at.rocworks.gateway.core.opcua.driver

import org.eclipse.milo.opcua.sdk.client.OpcUaClient
import org.eclipse.milo.opcua.stack.core.AttributeId
import org.eclipse.milo.opcua.stack.core.StatusCodes
import org.eclipse.milo.opcua.stack.core.UaServiceFaultException
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryData
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadValueId
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRawModifiedDetails
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Reads the raw values of nodes from the history of the server. Nothing here blocks. */
class OpcUaHistoryReader(private val client: () -> OpcUaClient?, private val timeoutMs: Long) {
    private class Page(val values: List<DataValue>, val continuation: ByteString?, val release: () -> Unit)

    /** The values of a node from [start] to [end], both included, in the order of their time. To be read step by step. */
    inner class Range(private val nodeId: NodeId, private val start: DateTime, end: DateTime) {
        // The end is not part of the range for the server
        private val end = DateTime(end.utcTime + 1)
        private var page: Page? = null
        private var last: DataValue? = null // the server has to start again after this value
        private var known = 0 // number of values with the same time as the last one, the server returns them again

        @Volatile var isComplete = false
            private set

        fun next(maxValues: Int, timeoutMs: Long = this@OpcUaHistoryReader.timeoutMs): CompletableFuture<List<DataValue>> {
            val client = client() ?: return CompletableFuture.failedFuture(Exception("not connected"))
            val after = last
            val count = maxValues + known
            val details = ReadRawModifiedDetails(false, after?.sourceTime ?: start, end, uint(count), false)
            val response = request(client, details, nodeId, page?.continuation)
            val limited = response.thenApply { it }.orTimeout(minOf(timeoutMs, this@OpcUaHistoryReader.timeoutMs), TimeUnit.MILLISECONDS) // without a session Milo waits for the next one
            response.thenAccept { late -> if (limited.isCompletedExceptionally) late.release() }
            page = null
            return limited.thenApply { current ->
                val values = if (after == null) current.values else valuesAfter(current.values, after.sourceTime!!.utcTime, after.value)
                if (current.continuation != null) {
                    page = current
                } else {
                    // Some servers don't tell that there are more values than requested, or than they return at once
                    val canHaveMore = current.values.size >= count || after != null && values.isNotEmpty()
                    val next = if (canHaveMore) values.lastOrNull { it.sourceTime?.isNotNull == true } ?: after else null
                    if (next == null) isComplete = true else {
                        last = next
                        known = current.values.count { it.sourceTime == next.sourceTime }
                    }
                }
                values
            }
        }

        /** To be called when not everything is read, because the server can keep only a few continuation points. */
        fun release() {
            page?.release()
            page = null
        }
    }

    /** The server has refused to read. */
    class RefusedException(val status: StatusCode) : Exception(OpcUaVariableTypes.statusText(status)) {
        /** It doesn't help to try it again. */
        val isFinal = status.value in FINAL
    }

    private fun request(client: OpcUaClient, details: ReadRawModifiedDetails, nodeId: NodeId, continuation: ByteString?): CompletableFuture<Page> {
        fun send(continuation: ByteString?, release: Boolean) = client.historyReadAsync(
            details, TimestampsToReturn.Both, release,
            listOf(HistoryReadValueId(nodeId, null, QualifiedName.NULL_VALUE, continuation ?: ByteString.NULL_VALUE))
        )
        return send(continuation, release = false).thenApply { response ->
            val result = response.results.orEmpty().singleOrNull() ?: throw Exception("no result")
            if (result.statusCode.isBad) throw RefusedException(result.statusCode)
            val data = result.historyData?.takeIf { !it.isNull }?.decode(client.staticEncodingContext) as HistoryData?
            val next = result.continuationPoint?.takeIf { it.isNotNull && it.length() > 0 }
            Page(data?.dataValues.orEmpty().toList(), next) { if (next != null) send(next, release = true) }
        }
    }

    /** Tells for each node if the server has a history that the user is allowed to read. */
    fun hasHistory(nodeIds: List<NodeId>): CompletableFuture<List<Boolean>> {
        val client = client() ?: return CompletableFuture.failedFuture(Exception("not connected"))
        val attributes = listOf(AttributeId.AccessLevel, AttributeId.UserAccessLevel)
        val request = nodeIds.flatMap { node -> attributes.map { ReadValueId(node, it.uid(), null, QualifiedName.NULL_VALUE) } }
        return client.readAsync(0.0, TimestampsToReturn.Neither, request).orTimeout(timeoutMs, TimeUnit.MILLISECONDS).thenApply { response ->
            val results = response.results.orEmpty().toList()
            check(results.size == request.size) { "The server returned ${results.size} instead of ${request.size} results" }
            results.chunked(attributes.size).map { levels ->
                val known = levels.mapNotNull { it.value.value as? UByte }
                known.isNotEmpty() && known.all { it.toInt() and HISTORY_READ != 0 }
            }
        }
    }

    companion object {
        private const val HISTORY_READ = 4 // bit of the access level

        private val FINAL = setOf(
            StatusCodes.Bad_HistoryOperationUnsupported, StatusCodes.Bad_HistoryOperationInvalid, StatusCodes.Bad_ServiceUnsupported,
            StatusCodes.Bad_NotSupported, StatusCodes.Bad_NotImplemented, StatusCodes.Bad_UserAccessDenied, StatusCodes.Bad_NotReadable,
            StatusCodes.Bad_NodeIdUnknown, StatusCodes.Bad_NodeIdInvalid
        )

        /** Without the [value] and the ones before it. Several values can have the same [time]. */
        fun valuesAfter(values: List<DataValue>, time: Long, value: Variant): List<DataValue> {
            val (same, later) = values.filter { (it.sourceTime?.utcTime ?: 0) >= time }.partition { it.sourceTime!!.utcTime == time }
            val known = same.indexOfLast { it.value == value }
            return (if (known < 0) emptyList() else same.drop(known + 1)) + later
        }

        /** The reason of a failed request, a refusal of the whole request is the same as one of the node. */
        fun causeOf(error: Throwable): Throwable {
            val cause = generateSequence(error) { if (it is CompletionException) it.cause else null }.last()
            return when (cause) {
                is UaServiceFaultException -> RefusedException(cause.statusCode)
                is TimeoutException -> Exception("no answer in time")
                else -> cause
            }
        }
    }
}
