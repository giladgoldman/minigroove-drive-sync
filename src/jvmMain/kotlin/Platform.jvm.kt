package app.hush.core

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

actual typealias IOException = java.io.IOException

/** Tests put a pretend website or Drive here. */
var openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }

actual fun platformHttp(): Http = Http { method, url, headers, body ->
    val connection = openConnection(URL(url))
    try {
        // HttpURLConnection has no PATCH, and Google accepts the override header
        connection.requestMethod = if (method == "PATCH") "POST" else method
        if (method == "PATCH") connection.setRequestProperty("X-HTTP-Method-Override", "PATCH")
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        if (body != null) {
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toByteArray()) }
        }
        val status = connection.responseCode
        HttpReply(status, if (status in 200..299) connection.inputStream.use { it.readBytes().decodeToString() } else "")
    } finally {
        connection.disconnect()
    }
}

actual fun gzip(data: ByteArray): ByteArray =
    ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(data) } }.toByteArray()

actual fun gunzip(data: ByteArray): ByteArray = GZIPInputStream(data.inputStream()).use { it.readBytes() }
