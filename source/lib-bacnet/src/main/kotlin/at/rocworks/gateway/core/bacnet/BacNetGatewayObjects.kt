package at.rocworks.gateway.core.bacnet

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicStatus
import at.rocworks.gateway.core.data.TopicValue

import com.serotonin.bacnet4j.LocalDevice
import com.serotonin.bacnet4j.RemoteDevice
import com.serotonin.bacnet4j.event.DeviceEventAdapter
import com.serotonin.bacnet4j.event.ExceptionListener
import com.serotonin.bacnet4j.obj.BACnetObject
import com.serotonin.bacnet4j.service.Service
import com.serotonin.bacnet4j.service.confirmed.ReadPropertyMultipleRequest
import com.serotonin.bacnet4j.service.confirmed.ReadPropertyRequest
import com.serotonin.bacnet4j.service.unconfirmed.WhoIsRequest
import com.serotonin.bacnet4j.type.Encodable
import com.serotonin.bacnet4j.type.constructed.Address
import com.serotonin.bacnet4j.type.constructed.PropertyValue
import com.serotonin.bacnet4j.type.constructed.StatusFlags
import com.serotonin.bacnet4j.type.enumerated.BinaryPV
import com.serotonin.bacnet4j.type.enumerated.EngineeringUnits
import com.serotonin.bacnet4j.type.enumerated.EventState
import com.serotonin.bacnet4j.type.enumerated.ObjectType
import com.serotonin.bacnet4j.type.enumerated.PropertyIdentifier
import com.serotonin.bacnet4j.type.primitive.CharacterString
import com.serotonin.bacnet4j.type.primitive.ObjectIdentifier
import com.serotonin.bacnet4j.type.primitive.Real
import com.serotonin.bacnet4j.type.primitive.SignedInteger
import com.serotonin.bacnet4j.type.primitive.UnsignedInteger
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

class BacNetGatewayObjects(
    private val localDevice: LocalDevice,
    private val server: BacNetServer,
    private val logger: java.util.logging.Logger
) {

    private val bacnetObjects = ConcurrentHashMap<String, BACnetObject>()
    private val objectTopics = ConcurrentHashMap<String, Topic>()
    private val oidToTopicId = ConcurrentHashMap<ObjectIdentifier, String>()
    private val usedInstanceNumbers = ConcurrentHashMap<Int, String>()
    private val unsupportedTopics: MutableSet<String> = ConcurrentHashMap.newKeySet() // that were logged
    private val lastPollTime = ConcurrentHashMap<String, Long>() // address -> last poll timestamp ms

    // Track which updates are from us (not from external BACnet writes)
    private val internalUpdate = ConcurrentHashMap<String, Boolean>()

    init {
        localDevice.exceptionDispatcher.addListener(object : ExceptionListener {
            override fun unimplementedVendorService(vendorId: UnsignedInteger, serviceNumber: UnsignedInteger, queue: com.serotonin.bacnet4j.util.sero.ByteQueue) {
                logger.warning("BACnet unimplemented vendor service: vendor=$vendorId service=$serviceNumber")
            }
            override fun receivedException(e: Exception) {
                logger.severe("BACnet internal exception: ${e.message}\n${e.stackTraceToString()}")
            }
            override fun receivedThrowable(t: Throwable) {
                logger.severe("BACnet internal error: ${t.message}\n${t.stackTraceToString()}")
            }
        })

        localDevice.eventHandler.addListener(object : DeviceEventAdapter() {
            override fun iAmReceived(d: RemoteDevice) {
                logger.info("BACnet client connected: device=${d.instanceNumber} address=${d.address}")
            }

            override fun requestReceived(from: Address, service: Service) {
                if (service is ReadPropertyMultipleRequest) {
                    val now = System.currentTimeMillis()
                    val key = from.toString()
                    val interval = now - (lastPollTime[key] ?: now)
                    lastPollTime[key] = now
                    val lookupStart = System.currentTimeMillis()
                    val count = service.listOfReadAccessSpecs.count()
                    service.listOfReadAccessSpecs.forEach { spec -> localDevice.getObject(spec.objectIdentifier) }
                    val lookupMs = System.currentTimeMillis() - lookupStart
                    logger.fine { "BACnet poll from $from: objects=$count lookup=${lookupMs}ms interval=${interval}ms" }
                } else if (service is ReadPropertyRequest) {
                    logger.fine("BACnet poll from $from: property=${service.propertyIdentifier} object=${service.objectIdentifier}")
                } else if (service is WhoIsRequest) {
                    logger.info("BACnet WhoIs from $from — sending local broadcast I-Am")
                    Thread { localDevice.sendLocalBroadcast(localDevice.getIAm()) }.start()
                } else {
                    logger.fine("BACnet request from $from: ${service::class.java.simpleName}")
                }
            }

            override fun listenerException(e: Throwable) {
                logger.warning("BACnet listener exception: ${e.message}")
            }

            override fun propertyWritten(from: Address, obj: BACnetObject, pv: PropertyValue) {
                if (pv.propertyIdentifier == PropertyIdentifier.presentValue) {
                    onExternalWrite(obj.id, pv)
                }
            }
        })
    }

    fun preRegisterTopics(topics: List<Pair<Topic, Int?>>) {
        topics.forEach { (topic, explicitObjectId) ->
            val id = topic.getFQN()
            val instanceNumber = if (explicitObjectId != null) {
                synchronized(usedInstanceNumbers) { usedInstanceNumbers[explicitObjectId] = id }
                explicitObjectId
            } else allocateInstanceNumber(id)
            val name = "${topic.systemName}/${topic.getMetricName()}"
            val objectType = if (topic.topicType == Topic.TopicType.Event) ObjectType.multiStateValue else ObjectType.analogValue
            val obj = BACnetObject(localDevice, objectType, instanceNumber, name)
            obj.writePropertyInternal(PropertyIdentifier.description, CharacterString(id))
            obj.writePropertyInternal(PropertyIdentifier.statusFlags, StatusFlags(false, false, false, false))
            obj.writePropertyInternal(PropertyIdentifier.eventState, EventState.normal)
            if (objectType == ObjectType.analogValue) {
                obj.writePropertyInternal(PropertyIdentifier.units, EngineeringUnits.noUnits)
                obj.writePropertyInternal(PropertyIdentifier.presentValue, Real(0f))
            } else {
                obj.writePropertyInternal(PropertyIdentifier.presentValue, UnsignedInteger(1))
            }
            localDevice.addObject(obj)
            bacnetObjects[id] = obj
            objectTopics[id] = topic
            oidToTopicId[obj.id] = id
            logger.fine("Pre-registered BACnet object [$objectType:$instanceNumber] for topic [$id]")
        }
    }

    fun setDataPoint(data: DataPoint) {
        val id = data.topic.getFQN()
        val existing = bacnetObjects[id]
        logger.finest { "Received value for [$id]: value=${data.value.value} type=${data.value.value?.javaClass?.simpleName}" }
        if (existing != null) {
            updateObjectValue(id, existing, data.value)
        } else {
            createObject(id, data.topic, data.value)
        }
    }

    private fun createObject(id: String, topic: Topic, value: TopicValue) {
        try {
            val objectType = inferObjectType(value.value)
            val instanceNumber = allocateInstanceNumber(id)
            val name = "${topic.systemName}/${topic.getMetricName()}"

            val obj = BACnetObject(localDevice, objectType, instanceNumber, name)
            obj.writePropertyInternal(PropertyIdentifier.description, CharacterString(id))
            obj.writePropertyInternal(PropertyIdentifier.statusFlags, StatusFlags(false, false, false, false))
            obj.writePropertyInternal(PropertyIdentifier.eventState, EventState.normal)

            if (objectType == ObjectType.analogValue) {
                obj.writePropertyInternal(PropertyIdentifier.units, EngineeringUnits.noUnits)
            }

            setPresentValue(id, obj, objectType, value)

            bacnetObjects[id] = obj
            objectTopics[id] = topic
            oidToTopicId[obj.id] = id

            logger.info("Created BACnet object [$objectType:$instanceNumber] for topic [$id]")
        } catch (e: Exception) {
            logger.warning("Failed to create BACnet object for topic [$id]: ${e.message}")
        }
    }

    private fun updateObjectValue(id: String, obj: BACnetObject, value: TopicValue) {
        try {
            val objectType = obj.id.objectType
            setPresentValue(id, obj, objectType, value)
        } catch (e: Exception) {
            logger.warning("Failed to update BACnet object for topic [$id]: ${e.message}")
        }
    }

    private fun setPresentValue(id: String, obj: BACnetObject, objectType: ObjectType, value: TopicValue) {
        internalUpdate[id] = true
        try {
            val unsupported = if (value.value is JsonArray) "an array" else if (value.value is JsonObject) "a structure" else null
            if (unsupported != null && objectType != ObjectType.multiStateValue && unsupportedTopics.add(id))
                logger.warning("The value of [$id] is $unsupported, the BACnet object [${obj.id}] can't show it")
            when (objectType) {
                ObjectType.analogValue -> {
                    val numValue = value.valueAsDouble() ?: 0.0
                    val bacnetValue = Real(numValue.toFloat())
                    logger.finest { "Set Present_Value [$id]: $bacnetValue ($objectType)" }
                    obj.writePropertyInternal(PropertyIdentifier.presentValue, bacnetValue)
                }
                ObjectType.binaryValue -> {
                    val boolValue = when (val v = value.value) {
                        is Boolean -> v
                        is Number -> v.toInt() != 0
                        is String -> v.equals("true", ignoreCase = true) || v == "1"
                        else -> false
                    }
                    obj.writePropertyInternal(PropertyIdentifier.presentValue, if (boolValue) BinaryPV.active else BinaryPV.inactive)
                }
                ObjectType.multiStateValue -> {
                    obj.writePropertyInternal(PropertyIdentifier.presentValue, UnsignedInteger(1))
                    obj.writePropertyInternal(PropertyIdentifier.description, CharacterString(value.valueAsString()))
                }
                else -> {}
            }
        } finally {
            internalUpdate.remove(id)
        }
    }

    private fun inferObjectType(value: Any?): ObjectType {
        return when (value) {
            is Boolean -> ObjectType.binaryValue
            is Number -> ObjectType.analogValue
            is String -> {
                if (value.toDoubleOrNull() != null) ObjectType.analogValue
                else if (value.equals("true", ignoreCase = true) || value.equals("false", ignoreCase = true)) ObjectType.binaryValue
                else ObjectType.multiStateValue
            }
            else -> ObjectType.analogValue
        }
    }

    private fun allocateInstanceNumber(topicFqn: String): Int {
        var candidate = generateInstanceNumber(topicFqn)
        synchronized(usedInstanceNumbers) {
            while (usedInstanceNumbers.containsKey(candidate) && usedInstanceNumbers[candidate] != topicFqn) {
                candidate = (candidate + 1) and 0x3FFFFF
            }
            usedInstanceNumbers[candidate] = topicFqn
        }
        return candidate
    }

    private fun generateInstanceNumber(topicFqn: String): Int {
        return (topicFqn.hashCode() and 0x7FFFFFFF) % 0x3FFFFF
    }

    private fun onExternalWrite(oid: ObjectIdentifier, pv: PropertyValue) {
        val topicId = oidToTopicId[oid] ?: return
        if (internalUpdate.containsKey(topicId)) return

        val topic = objectTopics[topicId] ?: return
        val nativeValue = encodableToNative(pv.getValue())

        val topicValue = TopicValue(
            value = nativeValue,
            statusCode = TopicStatus.GOOD,
            sourceTime = Instant.now(),
            serverTime = Instant.now()
        )
        logger.finest { "External BACnet write on [$topicId]: $nativeValue" }
        server.writeValue(DataPoint(topic, topicValue))
    }

    private fun encodableToNative(value: Encodable): Any? {
        return when (value) {
            is Real -> value.floatValue()
            is com.serotonin.bacnet4j.type.primitive.Double -> value.doubleValue()
            is BinaryPV -> value == BinaryPV.active
            is UnsignedInteger -> value.longValue().let { if (it > Int.MAX_VALUE) it else it.toInt() }
            is SignedInteger -> value.intValue()
            is CharacterString -> value.value
            else -> value.toString()
        }
    }
}
