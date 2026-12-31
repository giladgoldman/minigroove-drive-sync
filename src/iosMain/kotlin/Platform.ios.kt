@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package app.hush.core

import kotlinx.cinterop.*
import platform.Foundation.*
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.zlib.*

actual open class IOException actual constructor(message: String) : Exception(message)

actual fun platformHttp(): Http = Http { method, url, headers, body ->
    val request = NSMutableURLRequest.requestWithURL(NSURL.URLWithString(url)!!)
    request.setHTTPMethod(method)
    request.setTimeoutInterval(30.0)
    headers.forEach { (name, value) -> request.setValue(value, forHTTPHeaderField = name) }
    if (body != null) request.setHTTPBody(NSString.create(string = body).dataUsingEncoding(NSUTF8StringEncoding))

    val done = dispatch_semaphore_create(0)
    var status = 0
    var text = ""
    var failed: String? = null
    NSURLSession.sharedSession.dataTaskWithRequest(request) { data, response, error ->
        status = (response as? NSHTTPURLResponse)?.statusCode?.toInt() ?: 0
        text = data?.let { NSString.create(data = it, encoding = NSUTF8StringEncoding) as String? }.orEmpty()
        failed = error?.localizedDescription
        dispatch_semaphore_signal(done)
    }.resume()
    dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER)
    failed?.let { throw IOException(it) }
    HttpReply(status, text)
}

/** Tells zlib to use the gzip wrapping, with its largest window. */
private const val GZIP = 15 + 16

actual fun gzip(data: ByteArray): ByteArray = zlib(data, {
    deflateInit2_(it, Z_DEFAULT_COMPRESSION, Z_DEFLATED, GZIP, 8, Z_DEFAULT_STRATEGY, zlibVersion()?.toKString(), sizeOf<z_stream>().toInt())
}, { deflate(it, Z_FINISH) }, { deflateEnd(it) })

actual fun gunzip(data: ByteArray): ByteArray = zlib(data, {
    inflateInit2_(it, GZIP, zlibVersion()?.toKString(), sizeOf<z_stream>().toInt())
}, { inflate(it, Z_NO_FLUSH) }, { inflateEnd(it) })

private fun zlib(data: ByteArray, start: (CPointer<z_stream>) -> Int, step: (CPointer<z_stream>) -> Int, end: (CPointer<z_stream>) -> Int): ByteArray = memScoped {
    if (data.isEmpty()) throw IOException("There is nothing to read")
    val stream = alloc<z_stream>()
    if (start(stream.ptr) != Z_OK) throw IOException("Could not start zlib")
    try {
        val parts = mutableListOf<ByteArray>()
        val room = ByteArray(64 * 1024)
        data.usePinned { from ->
            room.usePinned { to ->
                stream.next_in = from.addressOf(0).reinterpret()
                stream.avail_in = data.size.convert()
                do {
                    stream.next_out = to.addressOf(0).reinterpret()
                    stream.avail_out = room.size.convert()
                    val result = step(stream.ptr)
                    // anything else means damaged, or cut short
                    if (result != Z_OK && result != Z_STREAM_END) throw IOException("The compressed data is damaged")
                    parts += room.copyOf(room.size - stream.avail_out.toInt())
                } while (result != Z_STREAM_END)
            }
        }
        val all = ByteArray(parts.sumOf { it.size })
        var at = 0
        parts.forEach { it.copyInto(all, at); at += it.size }
        all
    } finally {
        end(stream.ptr)
    }
}
