package at.rocworks.gateway.core.data

import at.rocworks.gateway.core.service.Common
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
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

    /** Fails with the reason if the driver refuses the topic, then the client is not registered there. */
    fun requestSubscribeTopic(
        vertx: Vertx,
        clientId: String,
        topic: Topic
    ): Future<Void> {
        val address = "${topic.systemType}/${topic.systemName}/Subscribe"
        val request = JsonObject()
            .put("ClientId", clientId)
            .put("Topic", topic.encodeToJson())
        return vertx.eventBus().request<JsonObject>(address, request).onComplete {
            logger.fine { "Subscribe response [${it.succeeded()}] [${it.result()?.body()}]" }
        }.compose {
            if (it.body().getBoolean("Ok")) Future.succeededFuture()
            else Future.failedFuture(it.body().getString("Error", "Refused by the driver"))
        }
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
        /**
         * The address of a topic that does not belong to a driver. MQTT clients can choose any name for such a topic,
         * without the prefix they could reach the internal addresses, for example the one for writing to a driver.
         */
        fun rawTopicAddress(topic: String) = "${Common.BUS_ROOT_URI_RAW}/$topic"
    }
}