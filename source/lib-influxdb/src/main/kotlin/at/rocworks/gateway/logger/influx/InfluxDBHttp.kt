package at.rocworks.gateway.logger.influx

import io.vertx.core.json.DecodeException
import io.vertx.core.json.JsonObject
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit

/** Values were not written. The status is 0 when there was no response. */
internal class WriteFailure(
    val status: Int,
    message: String,
    cause: Throwable? = null,
    private val isInfluxDB: Boolean = false, // the response was not created by something else, for example a proxy
    private val isSent: Boolean = true,
    val retryAfterMs: Long = 0
) : IOException(message, cause) {

    /** The server does not accept the content of the request. */
    val isRejection get() = status == 413 || (isInfluxDB && (status == 400 || status == 422))

    /** The values can not be the reason. */
    val isUnavailable get() = !isSent || status in listOf(401, 404, 429, 503)

    /** The number of values which were not written, if the server reports it. */
    val droppedPoints: Int? get() =
        DROPPED_POINTS.find(message ?: "")?.let { (it.groups[1] ?: it.groups[2])?.value?.toIntOrNull() }

    companion object {
        private val DROPPED_POINTS = Regex("""\bdropped(?: (\d+) points\b|=(\d+)$)""")
    }
}

/** The HTTP client for one InfluxDB client. Failed writes end with a [WriteFailure] as the cause of the exception. */
internal class InfluxDBHttp {
    companion object {
        private const val READ_TIMEOUT_SECONDS = 30L
        private const val SIGN_OUT_TIMEOUT_SECONDS = 2
        private const val MAX_ERROR_BYTES = 1_000_000L
        private const val MAX_MESSAGE_LENGTH = 400
    }

    private val dispatcher = Dispatcher()
    private val connectionPool = ConnectionPool()

    @Volatile private var canceled = false
    @Volatile private var signedIn = false
    @Volatile private var writeSent = false // only one thread writes

    fun clientBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .dispatcher(dispatcher)
        .connectionPool(connectionPool)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .addInterceptor(::intercept)
        .addNetworkInterceptor { chain ->
            writeSent = true
            chain.proceed(chain.request())
        }

    /** Ends the current requests and refuses new ones. */
    fun cancel() {
        canceled = true
        dispatcher.cancelAll()
    }

    fun close() {
        cancel()
        dispatcher.executorService.shutdown()
        connectionPool.evictAll()
    }

    private fun intercept(chain: Interceptor.Chain): Response {
        val path = chain.request().url.encodedPath
        if (path.endsWith("/api/v2/signout")) return signOut(chain)
        if (canceled) throw IOException("Canceled")
        if (path.endsWith("/write")) return write(chain)
        val response = chain.proceed(chain.request())
        if (path.endsWith("/api/v2/signin") && response.isSuccessful) signedIn = true
        return response
    }

    // The client signs out when it is closed, which must not take long when the server is not reachable
    private fun signOut(chain: Interceptor.Chain): Response {
        if (!signedIn) throw IOException("Not signed in")
        return chain
            .withConnectTimeout(SIGN_OUT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .withWriteTimeout(SIGN_OUT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .withReadTimeout(SIGN_OUT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .proceed(chain.request())
    }

    private fun write(chain: Interceptor.Chain): Response {
        writeSent = false
        try {
            val response = chain.proceed(chain.request())
            if (response.isSuccessful) return response
            throw response.use(::failureOf)
        } catch (e: WriteFailure) {
            throw e
        } catch (e: IOException) {
            throw WriteFailure(0, shorten(e.toString()), e, isSent = writeSent)
        }
    }

    private fun failureOf(response: Response): WriteFailure {
        val body = response.peekBody(MAX_ERROR_BYTES).string()
        val json = try { JsonObject(body) } catch (e: DecodeException) { null }
        val error = (json?.getValue("message") ?: json?.getValue("error") ?: response.header("X-Influxdb-Error"))?.toString()
        return WriteFailure(
            response.code,
            "HTTP ${response.code} ${shorten(error ?: body.ifBlank { response.message })}",
            isInfluxDB = error != null,
            retryAfterMs = response.header("Retry-After")?.let(::millisecondsOf) ?: 0
        )
    }

    // A message can contain the whole value, with the reason at the end
    private fun shorten(message: String): String {
        val text = message.replace(Regex("\\s+"), " ").trim()
        return if (text.length <= MAX_MESSAGE_LENGTH) text
        else text.take(MAX_MESSAGE_LENGTH / 2) + "..." + text.takeLast(MAX_MESSAGE_LENGTH / 2)
    }

    private fun millisecondsOf(retryAfter: String): Long? =
        retryAfter.trim().toLongOrNull()?.let { TimeUnit.SECONDS.toMillis(it) } ?: try {
            Duration.between(Instant.now(), ZonedDateTime.parse(retryAfter.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)).toMillis()
        } catch (e: DateTimeParseException) {
            null
        }
}
