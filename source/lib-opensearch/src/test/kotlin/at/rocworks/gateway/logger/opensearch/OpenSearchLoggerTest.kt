package at.rocworks.gateway.logger.opensearch

import com.sun.net.httpserver.HttpServer
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

class OpenSearchLoggerTest {
    @Volatile private var status = 200
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also {
        it.createContext("/") { exchange ->
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        it.start()
    }

    @AfterEach
    fun close() {
        server.stop(0)
    }

    @Test
    fun `a refused login or a failing server is not a connection`() {
        val logger = OpenSearchLogger(
            JsonObject().put("Id", "test").put("Host", "http://127.0.0.1").put("Port", server.address.port)
                .put("Username", "u").put("Password", "wrong")
        )
        // 403: the user can be allowed to write only
        mapOf(200 to true, 401 to false, 403 to true, 404 to true, 503 to false).forEach { (code, connected) ->
            status = code
            assertEquals(connected, logger.open().succeeded()) { "$code" }
            assertEquals(connected, logger.isEnabled()) { "$code" }
            logger.close()
        }
    }
}
