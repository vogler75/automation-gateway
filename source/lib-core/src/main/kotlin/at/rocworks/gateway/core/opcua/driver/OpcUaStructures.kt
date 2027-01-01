package at.rocworks.gateway.core.opcua.driver

import io.netty.buffer.Unpooled
import io.vertx.core.json.JsonObject
import org.eclipse.milo.opcua.sdk.client.OpcUaClient
import org.eclipse.milo.opcua.sdk.client.dtd.BinaryDataTypeDictionaryReader
import org.eclipse.milo.opcua.sdk.client.typetree.LazyClientDataTypeManager
import org.eclipse.milo.opcua.sdk.client.typetree.LazyClientDataTypeTree
import org.eclipse.milo.opcua.sdk.client.typetree.LazyClientDataTypeTreeSeed
import org.eclipse.milo.opcua.sdk.core.dtd.AbstractBsdCodec
import org.eclipse.milo.opcua.sdk.core.dtd.BsdStructWrapper
import org.eclipse.milo.opcua.sdk.core.types.DynamicOptionSetType
import org.eclipse.milo.opcua.sdk.core.types.DynamicStructType
import org.eclipse.milo.opcua.sdk.core.types.DynamicUnionType
import org.eclipse.milo.opcua.sdk.core.types.codec.DynamicCodecFactory
import org.eclipse.milo.opcua.sdk.core.typetree.DataType
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.OpcUaDataType
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager
import org.eclipse.milo.opcua.stack.core.types.DefaultDataTypeManager
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId
import org.eclipse.milo.opcua.stack.core.types.builtin.XmlElement
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn
import org.eclipse.milo.opcua.stack.core.types.structured.StructureDefinition
import org.eclipse.milo.opcua.stack.core.types.structured.StructureField
import org.eclipse.milo.opcua.stack.core.util.Unit as MiloUnit
import org.opcfoundation.opcua.binaryschema.StructuredType
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * Decodes structures to JSON objects with the type information of the server. It is read when the first value of a
 * type comes, and again in each new session, because the types can be others then.
 */
class OpcUaStructures(private val logger: Logger, private val retryAfterMs: Long = 60_000) {
    /** The type could not be read, but another attempt can work, maybe with a new session. */
    class ConnectionLostException(cause: Throwable?) : Exception("The connection was lost while the data types were read", cause)

    /** The type has to be read from the server first. */
    class NotReadException : Exception(null, null, false, false)

    /** Values belong to the [session] in which they arrive, the types can be others in the next one. */
    interface Session

    private class Failure(val attempts: Int) {
        val time = System.nanoTime()
        fun isOlderThan(ms: Long) = System.nanoTime() - time > ms * 1_000_000
    }

    private class Decoder(val source: Source, val codec: DataTypeCodec)

    private class Types(val client: OpcUaClient, val id: NodeId?) : Session {
        // What was read last
        @Volatile var definitions: Definitions? = null
        @Volatile var dictionaries: Dictionaries? = null

        /** For the encodings whose type was read. They are used without waiting for a type that is being read. */
        val decoders = ConcurrentHashMap<NodeId, Decoder>()

        /** The last attempts to read the type of an encoding */
        val failures = ConcurrentHashMap<NodeId, Failure>()

        fun forget() {
            definitions = null
            dictionaries = null
        }
    }

    @Volatile private var types: Types? = null
    private val warned = ConcurrentHashMap.newKeySet<NodeId>()

    val session: Session? get() = types

    /** To be called before the [client] connects. */
    fun prepare(client: OpcUaClient) {
        types = Types(client, null)
        client.addSessionInitializer { _, session -> // also called if the client continues a session
            if (types?.let { it.client === client && it.id == session.sessionId } != true) types = Types(client, session.sessionId)
            CompletableFuture.completedFuture(MiloUnit.VALUE)
        }
    }

    /**
     * A structure that can't be decoded becomes an object with its encoding and its body.
     * Reading a type blocks. If this is not allowed with [mayRead], a [NotReadException] tells that it is necessary.
     */
    fun toJson(value: Any, session: Session?, mayRead: Boolean): Any? {
        if (session is Types && session === types) return toJson(session, value, mayRead, 0)
        // Only the types of the session of the value are right, and they can't be read anymore
        return try {
            toJson(session as Types, value, false, 0)
        } catch (e: NotReadException) {
            toUndecoded(value as ExtensionObject)
        }
    }

    private fun toJson(types: Types, value: Any, mayRead: Boolean, depth: Int): Any? {
        if (value is ExtensionObject) return if (isEmpty(value)) null else decode(types, value, mayRead, depth)
        if (depth > MAX_DEPTH) throw Exception("more than $MAX_DEPTH nested structures")
        fun toObject(fields: Map<String, Any?>) = JsonObject(fields.mapValuesTo(LinkedHashMap<String, Any?>()) { (_, field) ->
            OpcUaValueReader.toElement(field) { toJson(types, it, mayRead, depth + 1) }
        })
        return when (value) {
            is DynamicStructType -> toObject(value.members)
            is DynamicUnionType -> toObject(value.value.map { mapOf(it.fieldName() to it.fieldValue()) }.orElse(emptyMap()))
            is DynamicOptionSetType -> toObject(mapOf("Value" to value.value, "ValidBits" to value.validBits))
            is BsdStructWrapper<*> -> @Suppress("UNCHECKED_CAST") toObject(value.`object`() as Map<String, Any?>)
            else -> throw Exception("no fields known for ${value.javaClass.simpleName}")
        }
    }

    private fun isEmpty(value: ExtensionObject) = value.isNull && value.encodingOrTypeId.isNull

    private fun decode(types: Types, value: ExtensionObject, mayRead: Boolean, depth: Int): Any? {
        val encoding = value.encodingOrTypeId
        var error: Exception? = null
        fun tryDecode(decoder: Decoder, mayRead: Boolean): Any? = try {
            toJson(types, decodeBody(value, decoder, mayRead), mayRead, depth)
        } catch (e: NotReadException) {
            throw e
        } catch (e: ConnectionLostException) {
            throw e
        } catch (e: Exception) {
            if (error == null) error = e
            null
        }
        fun isAttemptDue() = types.failures[encoding]?.let { it.isOlderThan(retryAfterMs shl minOf(it.attempts - 1, MAX_RETRY_DOUBLINGS)) } ?: true

        if (depth > MAX_DEPTH) return toUndecoded(value).also { warn(encoding, "more than $MAX_DEPTH nested structures") }
        try {
            types.decoders[encoding]?.let { decoder -> tryDecode(decoder, false)?.let { return it } }
            if (!isAttemptDue()) return toUndecoded(value)
        } catch (e: NotReadException) {
            if (!mayRead) throw e
        }
        if (!mayRead) throw NotReadException()

        synchronized(this) {
            val known = types.decoders[encoding]
            val failure = types.failures[encoding]
            known?.let { decoder -> tryDecode(decoder, true)?.let { return it.also { checkSession(types) } } }
            if (!isAttemptDue()) return toUndecoded(value)

            // Milo also keeps what it could not read. And if the type is known, the server has changed it.
            val lastFailure = failure?.time ?: if (known != null) System.nanoTime() else null
            fun isUsable(source: Source) = lastFailure == null || source.readAt - lastFailure > 0
            val sources = listOf(
                { types.definitions?.takeIf(::isUsable) ?: Definitions(types.client).also { types.definitions = it } },
                { types.dictionaries?.takeIf(::isUsable) ?: if (encoding.namespaceIndex.toInt() == 0) null else readDictionaries(types) })
            var unsuited: Decoder? = null
            for (source in sources) {
                val decoder = source()?.let { Decoder(it, it.getCodec(encoding) ?: return@let null) } ?: continue
                val json = tryDecode(decoder, true)
                if (json == null) {
                    if (unsuited == null) unsuited = decoder
                    continue
                }
                checkSession(types)
                types.decoders[encoding] = decoder
                types.failures.remove(encoding)
                return json
            }
            checkConnection(types)
            unsuited?.let { types.decoders[encoding] = it } // only this value can be wrong
            types.failures[encoding] = Failure((failure?.attempts ?: 0) + 1)
        }
        warn(encoding, error?.let { it.message ?: it.toString() } ?: "the server doesn't describe the type")
        return toUndecoded(value)
    }

    private fun warn(encoding: NodeId, reason: String) {
        if (warned.add(encoding)) logger.warning("Can't decode structures with the encoding [${encoding.toParseableString()}], " +
            "they are delivered with their body only: $reason")
    }

    /** Milo doesn't tell why it has not found a type. Without a connection this says nothing about the type. */
    private fun checkConnection(types: Types) {
        try {
            types.client.readValues(0.0, TimestampsToReturn.Neither, listOf(NodeIds.Server_ServerStatus_State))
        } catch (e: Exception) {
            types.forget()
            throw ConnectionLostException(e)
        }
        checkSession(types)
    }

    /** Requests wait for the next session, so the types can be those of the next one. */
    private fun checkSession(types: Types) {
        if (types === this.types) return
        types.forget()
        types.decoders.clear()
        throw ConnectionLostException(null)
    }

    private fun readDictionaries(types: Types): Dictionaries? = try {
        Dictionaries(types.client).also { types.dictionaries = it }
    } catch (e: Exception) {
        logger.fine { "Can't read the type dictionaries: ${e.message ?: e}" }
        null
    }

    private fun toUndecoded(value: ExtensionObject) = JsonObject()
        .put("EncodingId", value.encodingOrTypeId.toParseableString())
        .put("Body", when (val body = value.body) {
            is ByteString -> OpcUaValueReader.toValue(body)
            is XmlElement -> body.fragment
            else -> body
        })

    private class Context(base: EncodingContext, private val manager: DataTypeManager, val mayRead: Boolean) : EncodingContext by base {
        override fun getDataTypeManager() = manager
    }

    /** Where the codecs of the structures come from */
    private abstract class Source {
        val readAt = System.nanoTime()
        abstract fun getCodec(encoding: NodeId): DataTypeCodec?
        abstract fun createContext(mayRead: Boolean): Context
    }

    /** The attributes DataTypeDefinition of the data types, each is read when it is needed. */
    private class Definitions(private val client: OpcUaClient) : Source() {
        private val tree = TypeTree(client)
        private val manager = LazyClientDataTypeManager(client, client.namespaceTable, tree, ::DefinitionCodec)
        private val fieldCodecs = ConcurrentHashMap<NodeId, DataTypeCodec>()

        init {
            // Milo has classes for the types of the specification. With the other codecs they have the names of their fields too.
            tree.getTreeNode(NodeIds.Structure)?.traverse { type ->
                if (type.dataTypeDefinition != null && type.nodeId.namespaceIndex.toInt() == 0)
                    manager.registerType(type.nodeId, DefinitionCodec(type, tree), type.binaryEncodingId, type.xmlEncodingId, type.jsonEncodingId)
            }
        }

        override fun getCodec(encoding: NodeId): DataTypeCodec? = manager.getCodec(encoding)

        override fun createContext(mayRead: Boolean) = Context(client.staticEncodingContext, object : DataTypeManager by manager {
            /** Without the codecs for encodings, so that Milo leaves a structure with an own encoding to [decode]. */
            override fun getCodec(id: NodeId): DataTypeCodec? = fieldCodecs[id] ?: when {
                !mayRead -> throw NotReadException()
                tree.isResolved(id) -> manager.getCodec(id)?.also { fieldCodecs[id] = it }
                else -> null
            }
        }, mayRead)
    }

    /** The types of the fields are read when the first value is decoded. */
    private class DefinitionCodec private constructor(private val codec: DataTypeCodec) : DataTypeCodec by codec {
        constructor(type: DataType, tree: DataTypeTree) : this(DynamicCodecFactory.create(withoutSubtypes(type, tree), tree))

        @Volatile private var fieldsRead = false

        override fun decode(context: EncodingContext, decoder: UaDecoder): UaStructuredType {
            if (!fieldsRead && !(context as Context).mayRead) throw NotReadException()
            return codec.decode(context, decoder).also { if (it !is DynamicUnionType || it.value.isPresent) fieldsRead = true }
        }
    }

    /** The type dictionaries of servers before OPC UA 1.04, they have no definition at the data types. */
    private class Dictionaries(private val client: OpcUaClient) : Source() {
        private val manager = DefaultDataTypeManager.createAndInitialize(client.namespaceTable)
        private val codecs = BinaryDataTypeDictionaryReader(client).readDataTypeDictionaries(::DictionaryCodec)
            .onEach(manager::registerTypeDictionary).flatMap { it.types }.associate { it.encodingId to it.codec }

        override fun getCodec(encoding: NodeId): DataTypeCodec? = codecs[encoding]
        override fun createContext(mayRead: Boolean) = Context(client.staticEncodingContext, manager, mayRead)
    }

    /**
     * An enumeration is read as a number, because Milo refuses the whole structure if the number has no name.
     * A field with an abstract structure contains the type of its value, like one with an abstract number.
     */
    private class TypeTree(client: OpcUaClient) : LazyClientDataTypeTree(client, LazyClientDataTypeTreeSeed.createSeedTree()) {
        override fun isEnumType(dataTypeId: NodeId) = false

        override fun isStructType(dataTypeId: NodeId) = super.isStructType(dataTypeId) && getDataType(dataTypeId)?.isAbstract != true

        override fun getBuiltinType(dataTypeId: NodeId): OpcUaDataType = when {
            dataTypeId == NodeIds.Enumeration || super.isEnumType(dataTypeId) -> OpcUaDataType.Int32
            getDataType(dataTypeId) == null -> throw Exception("the data type [${dataTypeId.toParseableString()}] of a field is not known")
            else -> super.getBuiltinType(dataTypeId)
        }
    }

    /** With the names of the fields in the order of the dictionary. */
    private class DictionaryCodec(namespaceUri: String, dataTypeId: NodeId, encodingId: NodeId, structuredType: StructuredType) :
        AbstractBsdCodec<Map<String, Any?>, Any?>(namespaceUri, dataTypeId, encodingId, structuredType) {

        /** They only tell which of the other fields exist. */
        private val controlFields = structuredType.field.mapNotNull { it.switchField }.toSet().let { switches ->
            structuredType.field.filter {
                val isBit = it.typeName.localPart == "Bit"
                it.name in switches && (isBit || it.name == "SwitchField") || isBit && it.name.startsWith("Reserved")
            }.map { it.name }
        }

        private val lengthFields = structuredType.field.mapNotNull { it.lengthField }.toSet()

        /** Milo creates arrays of any length, also if the value doesn't fit the type. */
        override fun opcUaToMemberTypeScalar(name: String, value: Any?, typeName: String) = value.also {
            if (name in lengthFields && it is Number && it.toLong() > bodySize.get()) throw Exception("the array length $it of [$name] is too large")
        }

        override fun createStructure(name: String, members: LinkedHashMap<String, Any?>) = members - controlFields.toSet()
        override fun getMembers(value: Map<String, Any?>) = value
        override fun opcUaToMemberTypeArray(name: String, values: Any?, typeName: String) = values
        override fun memberTypeToOpcUaScalar(member: Any?, typeName: String) = member
        override fun memberTypeToOpcUaArray(member: Any?, typeName: String) = member
    }

    companion object {
        private const val MAX_DEPTH = 100
        private const val MAX_RETRY_DOUBLINGS = 6

        private val bodySize = ThreadLocal<Int>()

        private fun decodeBody(value: ExtensionObject, decoder: Decoder, mayRead: Boolean): UaStructuredType {
            val context = decoder.source.createContext(mayRead)
            val body = value.body as? ByteString ?: throw Exception("the encoding is not supported")
            val buffer = Unpooled.wrappedBuffer(body.bytesOrEmpty())
            bodySize.set(buffer.readableBytes())
            try {
                val structure = OpcUaBinaryDecoder(context).setBuffer(buffer).decodeStruct(null, decoder.codec)
                if (buffer.isReadable) throw Exception("the value is ${buffer.readableBytes()} bytes longer than its type")
                return structure
            } finally {
                bodySize.remove()
            }
        }

        /** A field that allows subtypes contains the type of its value, like one of the type Structure. */
        private fun withoutSubtypes(type: DataType, tree: DataTypeTree): DataType {
            val definition = type.dataTypeDefinition as? StructureDefinition ?: return type
            val kind = when (definition.structureType) {
                StructureType.StructureWithSubtypedValues -> StructureType.Structure
                StructureType.UnionWithSubtypedValues -> StructureType.Union
                else -> return type
            }
            val fields = definition.fields.orEmpty().map {
                if (!it.isOptional || !tree.isStructType(it.dataType)) it
                else StructureField(it.name, it.description, NodeIds.Structure, it.valueRank, it.arrayDimensions, it.maxStringLength, false)
            }
            return object : DataType by type {
                override fun getDataTypeDefinition() = StructureDefinition(definition.defaultEncodingId, definition.baseDataType, kind, fields.toTypedArray())
            }
        }
    }
}
