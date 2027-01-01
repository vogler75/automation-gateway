package at.rocworks.gateway.core.data

import at.rocworks.gateway.core.service.Common
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.eventbus.DeliveryOptions
import io.vertx.core.eventbus.Message
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.util.logging.Logger

class EventBus(val logger: Logger) {
    fun requestPublishTopicBuffer(
        vertx: Vertx,
        topic: Topic,
        data: Buffer
    ) {
        val target = topic.copy(dataFormat=Topic.Format.Value)
        val address = "${target.systemType.name}/${target.systemName}/Publish"

        val request = JsonObject()
        request.put("Topic", target.encodeToJson())
        request.put("Buffer", data)

        vertx.eventBus().request<JsonObject>(address, request).onComplete {
            logger.finest { "Publish response [${it.succeeded()}] [${it.result()?.body()}]" }
        }
    }

    fun requestPublishTopicValue(
        vertx: Vertx,
        topic: Topic,
        value: TopicValue
    ) {
        requestPublishDataPoint(vertx, DataPoint(topic, value))
    }

    fun requestPublishDataPoint(
        vertx: Vertx,
        data: DataPoint
    ) {
        val address = "${data.topic.systemType.name}/${data.topic.systemName}/Publish"

        val request = JsonObject()
        request.put("Topic", data.topic.encodeToJson())
        request.put("Value", data.value.encodeToJson())

        vertx.eventBus().request<JsonObject>(address, request).onComplete {
            logger.finest { "Publish response [${it.succeeded()}] [${it.result()?.body()}]" }
        }
    }

    /**
     * Fails with the reason if the driver refuses the topic, then the client is not registered there.
     * With a [filter] the result contains the last values of the topic. The consumer has to be registered before.
     * With [missedValues] the client is a logger that takes the values of [requestAddMissedValues].
     */
    fun requestSubscribeTopic(
        vertx: Vertx,
        clientId: String,
        topic: Topic,
        filter: LastValueFilter? = null,
        missedValues: Boolean = false
    ): Future<List<DataPoint>> {
        val address = "${topic.systemType}/${topic.systemName}/Subscribe"
        val request = JsonObject()
            .put("ClientId", clientId)
            .put("Topic", topic.encodeToJson())
            .put("LastValues", filter != null)
            .put("MissedValues", missedValues)
        return requestLastValues(vertx, address, request, filter)
    }

    /** The last values of a topic that the client has already subscribed. The result is empty if the driver can't answer. */
    fun requestLastValues(
        vertx: Vertx,
        topic: Topic,
        filter: LastValueFilter
    ): Future<List<DataPoint>> {
        val address = "${topic.systemType}/${topic.systemName}/LastValues"
        val request = JsonObject().put("Topic", topic.encodeToJson())
        return requestLastValues(vertx, address, request, filter).otherwise(emptyList())
    }

    private fun requestLastValues(
        vertx: Vertx,
        address: String,
        request: JsonObject,
        filter: LastValueFilter?
    ): Future<List<DataPoint>> {
        filter?.requested()
        return vertx.eventBus().request<JsonObject>(address, request).transform { response ->
            val body = response.result()?.body()
            val values = (body?.getValue("LastValues") as? LastValues)?.values.orEmpty()
            val missing = filter?.answered(values).orEmpty()
            logger.fine { "Response of [$address] [${response.succeeded()}] [${body?.getValue("Ok")}] with [${values.size}] values" }
            when {
                body == null -> Future.failedFuture(response.cause())
                body.getBoolean("Ok") -> Future.succeededFuture(missing)
                else -> Future.failedFuture(body.getString("Error", "Refused by the driver"))
            }
        }
    }

    /** Returns how many of the values the logger has taken, from the first one on. */
    fun requestAddMissedValues(
        vertx: Vertx,
        loggerId: String,
        values: List<DataPoint>
    ): Future<Int> {
        val request = JsonObject().put("Values", MissedValues(values))
        return vertx.eventBus().request<JsonObject>("${Common.BUS_ROOT_URI_LOG}/$loggerId/AddMissedValues", request).map { it.body().getInteger("Accepted") }
    }

    fun requestUnsubscribeTopic(
        vertx: Vertx,
        clientId: String,
        topic: Topic,
        onComplete: (Boolean)->Unit
    ) {
        val request = JsonObject().put("ClientId", clientId)
        request.put("Topic", topic.encodeToJson())
        val address = "${topic.systemType}/${topic.systemName}"
        logger.fine { "Unsubscribe from [${address}] [$topic]" }
        vertx.eventBus().request<JsonObject>("${address}/Unsubscribe", request).onComplete {
            logger.fine { "Unsubscribe response [${it.succeeded()}] [${it.result()?.body()}]" }
            val ok = it.succeeded() && it.result().body().getBoolean("Ok")
            onComplete(ok)
        }
    }

    fun requestUnsubscribeTopics(
        vertx: Vertx,
        clientId: String,
        topics: List<Topic>,
        onComplete: (Boolean, List<Topic>)->Unit
    ) {
        topics.groupBy { "${it.systemType}/${it.systemName}"  }.forEach { group ->
            val request = JsonObject().put("ClientId", clientId)
            request.put("Topics", JsonArray(group.value.map { it.encodeToJson() }))
            val address = "${group.key}/Unsubscribe"
            vertx.eventBus().request<JsonObject>(address, request).onComplete {
                logger.fine { "Unsubscribe response [${it.succeeded()}] [${it.result()?.body()}]" }
                val ok = it.succeeded() && it.result().body().getBoolean("Ok")
                onComplete(ok, group.value)
            }
        }
    }

    fun publishDataPoint(
        vertx: Vertx,
        dataPoint: DataPoint
    ) {
        vertx.eventBus().publish(dataPoint.topic.topicName, dataPoint)
    }

    /** For the clients that got this value as uncertain before, all others have to leave it out. */
    fun publishRestoredDataPoint(
        vertx: Vertx,
        dataPoint: DataPoint
    ) {
        vertx.eventBus().publish(dataPoint.topic.topicName, dataPoint, DeliveryOptions().addHeader(RESTORED, ""))
    }

    fun publishBufferValue(
        vertx: Vertx,
        topic: String,
        value: Buffer
    ) {
        vertx.eventBus().publish(rawTopicAddress(topic), value)
    }

    fun publishJsonValue(
        vertx: Vertx,
        topic: String,
        value: JsonObject
    ) {
        vertx.eventBus().publish(rawTopicAddress(topic), value)
    }

    companion object {
        private const val RESTORED = "Restored"

        fun isRestored(message: Message<*>) = message.headers().contains(RESTORED)

        /**
         * The address of a topic that does not belong to a driver. MQTT clients can choose any name for such a topic,
         * without the prefix they could reach the internal addresses, for example the one for writing to a driver.
         */
        fun rawTopicAddress(topic: String) = "${Common.BUS_ROOT_URI_RAW}/$topic"
    }
}