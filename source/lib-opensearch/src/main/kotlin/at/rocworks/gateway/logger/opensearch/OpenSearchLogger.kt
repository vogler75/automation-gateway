package at.rocworks.gateway.logger.opensearch

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.logger.LimitedLog
import at.rocworks.gateway.core.logger.LoggerBase
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.json.JsonObject
import java.time.YearMonth
import org.apache.hc.core5.http.HttpHost
import org.apache.hc.client5.http.auth.AuthScope
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider
import org.opensearch.client.Request
import org.opensearch.client.ResponseException
import org.opensearch.client.RestClient
import org.opensearch.client.json.jackson.JacksonJsonpMapper
import org.opensearch.client.opensearch.OpenSearchClient
import org.opensearch.client.opensearch._types.OpenSearchException
import org.opensearch.client.opensearch.core.BulkRequest
import org.opensearch.client.opensearch.core.bulk.BulkOperation
import org.opensearch.client.opensearch.core.bulk.IndexOperation
import org.opensearch.client.transport.rest_client.RestClientTransport
import java.time.format.DateTimeFormatter

/* Create an index template "<index name>" with an index pattern "<index name>-*" with the following JSON index mapping
{
  "properties": {
    "topicName": { "type": "text" },
    "systemType": { "type": "text" },
    "systemName": { "type": "text" },
    "topicType": { "type": "text" },
    "topicPath": { "type": "text" },
    "topicNode": { "type": "text" },
    "browsePath": { "type": "text" },
    "valueAsString": { "type": "text" },
    "valueAsNumber": { "type": "double" },
    "statusCode": { "type": "text" },
    "sourceTime": { "type": "date" },
    "serverTime": { "type": "date" }
  }
}
 */

class OpenSearchLogger(config: JsonObject) : LoggerBase(config) {
    data class IndexData(
        val topicName: String,
        val systemType: Topic.SystemType,
        val systemName: String,
        val topicType: Topic.TopicType,
        val topicPath: String,
        val topicNode: String,
        val browsePath: String,
        val valueAsString: String,
        val valueAsNumber: Double?,
        val statusCode: String,
        val sourceTime: Long,
        val serverTime: Long
    )

    private val host = config.getString("Host", "http://localhost")
    private val port = config.getInteger("Port", 9200)
    private val index = config.getString("Index", "gateway")
    private val username = config.getString("Username", "")
    private val password = config.getString("Password", "")

    private val httpHost = HttpHost(host.substringBefore("://", "http"), host.substringAfter("://"), port)
    private val credentialsProvider = BasicCredentialsProvider()

    //Initialize the client
    private var client : OpenSearchClient? = null

    override fun open(): Future<Unit> {
        val result = Promise.promise<Unit>()
        try {
            val restClient = RestClient.builder(httpHost).setHttpClientConfigCallback { httpClientBuilder ->
                httpClientBuilder.setDefaultCredentialsProvider(
                    credentialsProvider
                )
            }.build()
            val transport = RestClientTransport(restClient, JacksonJsonpMapper())
            credentialsProvider.setCredentials(
                AuthScope(httpHost),
                UsernamePasswordCredentials(username, password.toCharArray())
            )
            try {
                restClient.performRequest(Request("HEAD", "/"))
            } catch (e: ResponseException) {
                val status = e.response.statusLine.statusCode
                if (status == 401 || status >= 500) {
                    restClient.close()
                    throw e
                }
                logger.fine { "OpenSearch answers with [${e.message}]" } // the user can be allowed to write only
            } catch (e: Exception) {
                restClient.close()
                throw e
            }
            client = OpenSearchClient(transport)
            logger.info("OpenSearch connected.")
            result.complete()
        } catch (e: Exception) {
            logger.severe("OpenSearch connect failed! [${e.message}]")
            client = null
            result.fail(e)
        }
        return result.future()
    }

    override fun close(): Future<Unit> {
        val promise = Promise.promise<Unit>()
        client?._transport()?.close()
        client = null
        skippedValues.flush()
        promise.complete()
        return promise.future()
    }

    override fun isEnabled(): Boolean {
        return client != null
    }

    private val skippedValues = LimitedLog(logger, "values were skipped, because they are too large for OpenSearch", 10)

    // Both belong to the writer thread
    private var finished = 0 // values of the current block that are written or skipped, they must not be sent again
    private var requestSize = maxOf(writeParameterBlockSize, 1) // smaller after a request was too large

    private fun isTooLarge(error: Throwable) = generateSequence(error) { it.cause }.any {
        it is ResponseException && it.response.statusLine.statusCode == 413 || it is OpenSearchException && it.status() == 413
    }

    override fun writeExecutor() {
        skippedValues.flushAfterInterval()
        val indexCurrent = index+"-"+YearMonth.now().format(DateTimeFormatter.ofPattern("yyyy-MM"))
        val points = mutableListOf<DataPoint>()
        val bulkOperations : MutableList<BulkOperation> = mutableListOf()

        pollDatapointBlock { point ->
            val value = point.value.valueAsDouble()
            val data = IndexData(
                point.topic.topicName,
                point.topic.systemType,
                point.topic.systemName,
                point.topic.topicType,
                point.topic.topicPath,
                point.topic.topicNode,
                point.topic.getBrowsePathOrNode().toString(),
                point.value.valueAsString(),
                if (value == null || value.isNaN()) null else value,
                point.value.statusCode,
                point.value.sourceTime.toEpochMilli(),
                point.value.serverTime.toEpochMilli()
            )
            val indexOperation = IndexOperation.Builder<IndexData>().index(indexCurrent).document(data).build()
            points.add(point)
            bulkOperations.add(BulkOperation.Builder().index(indexOperation).build())
        }
        if (bulkOperations.size > 0) {
            try {
                client?.let { session ->
                    while (finished < bulkOperations.size) {
                        val operations = bulkOperations.subList(finished, minOf(finished + requestSize, bulkOperations.size))
                        try {
                            writeOperations(session, operations)
                            finished += operations.size
                            requestSize = minOf(requestSize * 2, maxOf(writeParameterBlockSize, 1))
                        } catch (e: Exception) {
                            if (!isTooLarge(e)) throw e
                            if (operations.size > 1) requestSize = operations.size / 2 else {
                                skip(points[finished], e)
                                finished++
                            }
                        }
                        connectionStatus.connected()
                    }
                    commitDatapointBlock()
                    finished = 0
                }
            } catch (e: Exception) {
                logger.severe("Error writing batch [${e.message}]")
                writeFailed()
                connectionStatus.disconnected(e)
            }
        }
    }

    private fun writeOperations(session: OpenSearchClient, operations: List<BulkOperation>) {
        val result = session.bulk(BulkRequest.Builder().operations(operations).build())
        if (result.errors()) {
            logger.severe("Bulk had some errors...")
            for (item in result.items()) {
                if (item.error() != null) {
                    logger.fine(item.error()!!.reason())
                }
            }
        }
        val rejected = result.items().count { it.error() != null }
        valuesWritten(operations.size - rejected)
        valuesLost(rejected)
    }

    private fun skip(point: DataPoint, error: Exception) {
        valuesLost(1)
        skippedValues.add { "Value of [${point.topic.topicName}] with source time [${point.value.sourceTimeAsISO()}] skipped, it is too large [${error.message}]" }
    }
}
