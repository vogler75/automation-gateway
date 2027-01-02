package at.rocworks.gateway.core.service

import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.Vertx
import io.vertx.core.eventbus.MessageConsumer
import io.vertx.core.json.JsonObject
import io.vertx.servicediscovery.Record
import io.vertx.servicediscovery.ServiceDiscovery
import io.vertx.servicediscovery.ServiceDiscoveryOptions
import io.vertx.servicediscovery.Status

import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

class ServiceHandler(val vertx: Vertx, val logger: Logger) {
    private val discovery = ServiceDiscovery.create(vertx)!!
    private val observers : MutableMap<String, (Record)->Unit> = ConcurrentHashMap()

    private val consumer = onServiceChanged {
        observers[idOf(it)]?.invoke(it)
    }

    /** Ends the observation. Vert.x does this only for handlers that are created by the thread of a component. */
    fun close() {
        observers.clear()
        consumer.unregister()
    }

    fun observeService(type: String, name: String, result: (record: Record)->Unit) {
        observers[idOf(type, name)] = result
        getServiceRecord(type, name).onComplete {
            if (it.result() != null) result(it.result())
        }
    }

    fun unobserveService(type: String, name: String) {
        observers.remove(idOf(type, name))
    }

    fun registerService(type: String, name: String, endpoint: String): Future<Record> {
        val record = Record()
            .setType(type)
            .setName(name)
            .setLocation(JsonObject()
                .put("endpoint", endpoint))
        return discovery.publish(record)
    }

    companion object {
        /** Calls [onUp] with the type and the name of each service that is started from now on. */
        fun onServiceUp(vertx: Vertx, onUp: (String, String) -> Unit): MessageConsumer<JsonObject> =
            vertx.eventBus().consumer(ServiceDiscoveryOptions.DEFAULT_ANNOUNCE_ADDRESS) { message ->
                val record = Record(message.body())
                if (record.status == Status.UP) onUp(record.type, record.name)
            }

        fun idOf(record: Record) = "${record.type}/${record.name}"
        fun idOf(type: String, name: String) = "$type/$name"
        fun endpointOf(record: Record) = record.location.getString("endpoint", "")!!
    }

    fun unregisterService(record: Record): Future<Void> = discovery.unpublish(record.registration)

    private fun onServiceChanged(result: (record: Record)->Unit): MessageConsumer<JsonObject> {
        return vertx.eventBus().consumer<JsonObject>(discovery.options().announceAddress) { message ->
            result(Record(message.body()))
        }
    }

    private fun getServiceRecord(type: String, name: String): Future<Record> {
        val promise = Promise.promise<Record>()
        discovery.getRecord { r -> r.name == name && r.type == type }.onComplete { record ->
            if (record.succeeded() && record.result() != null) {
                promise.complete(record.result())
            } else {
                promise.complete(null)
            }
        }
        return promise.future()
    }
}