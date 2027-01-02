package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.auth.isFromOtherSite
import at.rocworks.gateway.core.config.ConfigFile
import at.rocworks.gateway.core.config.ConfigLogin
import at.rocworks.gateway.core.dashboard.ComponentEndpoint
import io.vertx.core.AbstractVerticle
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpServerRequest
import io.vertx.ext.web.Router
import io.vertx.ext.web.RoutingContext
import java.util.Base64
import java.util.logging.Logger

/** A page to replace the configuration file, also if there is none yet. */
class WebConfig(
    private val login: ConfigLogin,
    private val port: Int,
    private val host: String = "127.0.0.1",
    private val getFile: () -> ConfigFile
) : AbstractVerticle() {
    private val logger = Logger.getLogger(javaClass.simpleName)
    private var listener: ComponentEndpoint.Listener? = null

    companion object {
        const val MAX_FILE_SIZE = 2 * 1024 * 1024 // the YAML parser accepts 3 MB at most
        private const val MAX_REQUEST_SIZE = MAX_FILE_SIZE + 64 * 1024 // with the other parts of the form

        private val INDEX = """
        <!DOCTYPE html>
        <html lang="en">
        <head>
            <meta charset="UTF-8">
            <title>File Upload</title>
        </head>
        <body>
            <h1>Upload Config File</h1>
            <form action="/upload" method="post" enctype="multipart/form-data">
                <input type="file" name="file" accept=".yaml,.yml,.json">
                <button type="submit">Upload</button>
            </form>
        </body>
        </html>
        """.trimIndent()
    }

    override fun start(startPromise: Promise<Void>) {
        try {
            listener = ComponentHandler.reservePort("the upload page", host, port)
            vertx.createHttpServer().requestHandler(createRouter()).listen(port, host)
        } catch (e: IllegalStateException) {
            Future.failedFuture(e)
        }.onSuccess {
            logger.info("Upload page listening on $host:$port")
            startPromise.complete()
        }.onFailure {
            listener?.let(ComponentHandler::releasePort)
            logger.severe("The upload page can't listen on $host:$port: ${it.message}")
            startPromise.fail(it)
        }
    }

    override fun stop() {
        listener?.let(ComponentHandler::releasePort)
    }

    private fun createRouter(): Router {
        val router = Router.router(vertx)
        router.route().handler(::checkLogin)
        router.get("/").handler { send(it, 200, INDEX) }
        // The browser sends the login also for forms of other sites
        router.post("/upload").handler { if (it.request().isFromOtherSite()) sendText(it, 403, "Uploads from other web sites are not allowed") else receive(it) }
        return router
    }

    private fun checkLogin(context: RoutingContext) {
        val request = context.request()
        val credentials = getCredentials(request) ?: return sendLogin(context)
        request.pause() // nothing is read before the login is checked
        login.login(request.remoteAddress().hostAddress() ?: "", credentials.first, credentials.second).onComplete { result ->
            val error = result.cause()
            when {
                error == null -> context.next()
                (error as? ComponentException)?.error == ComponentException.Error.TooManyLogins -> sendText(context, 429, error.message)
                else -> sendLogin(context)
            }
            request.resume()
        }
    }

    private fun getCredentials(request: HttpServerRequest): Pair<String, String>? {
        val header = request.getHeader("Authorization")?.takeIf { it.startsWith("Basic ", ignoreCase = true) } ?: return null
        val text = try {
            String(Base64.getDecoder().decode(header.substring(6).trim()))
        } catch (e: IllegalArgumentException) {
            return null
        }
        return if (':' in text) text.substringBefore(':') to text.substringAfter(':') else null
    }

    private fun sendLogin(context: RoutingContext) {
        context.response().putHeader("WWW-Authenticate", "Basic realm=\"Automation Gateway\", charset=\"UTF-8\"")
        sendText(context, 401, "Sign in with the user admin")
    }

    /** The file is only kept in the memory until it is checked. */
    private fun receive(context: RoutingContext) {
        val request = context.request()
        val response = context.response()
        var fileName: String? = null
        val content = Buffer.buffer()

        fun refuse(status: Int, text: String) {
            if (response.ended()) return
            response.putHeader("Connection", "close")
            sendText(context, status, text)
        }

        fun refuseSize() = refuse(413, "The file is larger than ${MAX_FILE_SIZE / 1024 / 1024} MB")
        if ((request.getHeader("Content-Length")?.toLongOrNull() ?: 0) > MAX_REQUEST_SIZE) return refuseSize()

        request.exceptionHandler { refuse(400, "The upload is not valid") }
        try {
            request.isExpectMultipart = true
        } catch (e: RuntimeException) { // no form
            return refuse(400, "The upload is not valid")
        }
        request.uploadHandler { upload ->
            if (fileName != null) return@uploadHandler // only the first one is used
            fileName = upload.filename() ?: ""
            upload.handler { if (content.length() + it.length() <= MAX_FILE_SIZE) content.appendBuffer(it) else refuseSize() }
        }
        request.endHandler {
            if (response.ended()) return@endHandler
            if (fileName.isNullOrBlank()) refuse(400, "No file selected") else replace(context, content)
        }
    }

    private fun replace(context: RoutingContext, content: Buffer) {
        val file = getFile()
        file.replace(vertx, content).onSuccess {
            logger.info("Configuration file ${file.path} replaced by an upload")
            sendText(context, 200, "File uploaded to ${file.path.toAbsolutePath()}")
        }.onFailure { error ->
            if (error is ConfigFile.InvalidException) return@onFailure sendText(context, 400, error.message ?: "")
            logger.severe("The uploaded configuration can't be written to ${file.path}: $error")
            sendText(context, 500, "The file can't be written: ${ConnectionStatus.textOf(error)}")
        }
    }

    private fun sendText(context: RoutingContext, status: Int, text: String) {
        val visible = text.replace("&", "&amp;").replace("<", "&lt;")
        send(context, status, """
            <!DOCTYPE html>
            <html lang="en">
            <head><meta charset="UTF-8"><title>File Upload</title></head>
            <body>
                <h1>$visible</h1>
                <a href="/">Return to Upload Page</a>
            </body>
            </html>
        """.trimIndent())
    }

    private fun send(context: RoutingContext, status: Int, page: String) {
        context.response()
            .setStatusCode(status)
            .putHeader("Content-Type", "text/html; charset=utf-8")
            .putHeader("Cache-Control", "no-store")
            .putHeader("Content-Security-Policy", "default-src 'none'; form-action 'self'; frame-ancestors 'none'")
            .end(page)
    }
}
