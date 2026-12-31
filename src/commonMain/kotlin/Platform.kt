package app.hush.core

/** A call over the internet that did not work. On Android this is Java's own. */
expect open class IOException(message: String) : Exception

/** What the shared rules need the phone to do for them. One small piece per platform. */
fun interface Http {
    /** Blocks until the reply is in, so call it off the main thread. */
    fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply
}

class HttpReply(val status: Int, val body: String)

expect fun platformHttp(): Http

/** Standard gzip, so a file compressed on one kind of phone opens on the other. */
expect fun gzip(data: ByteArray): ByteArray

/** Throws if [data] is damaged or cut short. */
expect fun gunzip(data: ByteArray): ByteArray

/** Percent-encoding for one value in a web address. */
fun encodeUrl(text: String): String = text.encodeToByteArray().joinToString("") { byte ->
    val c = (byte.toInt() and 0xFF).toChar()
    if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-_.~") c.toString() else "%" + hex(byte).uppercase()
}

fun hex(byte: Byte): String = (byte.toInt() and 0xFF).toString(16).padStart(2, '0')

/** SHA-1, used only to give an imported row the same id every time, on every platform. Not for secrets. */
fun sha1(data: ByteArray): ByteArray {
    val h = intArrayOf(0x67452301, 0xEFCDAB89.toInt(), 0x98BADCFE.toInt(), 0x10325476, 0xC3D2E1F0.toInt())
    val bits = data.size * 8L
    val padded = ByteArray((data.size + 8) / 64 * 64 + 64)
    data.copyInto(padded)
    padded[data.size] = 0x80.toByte()
    for (i in 0 until 8) padded[padded.size - 1 - i] = (bits ushr (8 * i)).toByte()
    val w = IntArray(80)
    for (chunk in padded.indices step 64) {
        for (i in 0 until 16) w[i] = (0 until 4).fold(0) { v, j -> (v shl 8) or (padded[chunk + i * 4 + j].toInt() and 0xFF) }
        for (i in 16 until 80) w[i] = (w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]).rotateLeft(1)
        var (a, b, c, d) = h
        var e = h[4]
        for (i in 0 until 80) {
            val (f, k) = when {
                i < 20 -> ((b and c) or (b.inv() and d)) to 0x5A827999
                i < 40 -> (b xor c xor d) to 0x6ED9EBA1
                i < 60 -> ((b and c) or (b and d) or (c and d)) to 0x8F1BBCDC.toInt()
                else -> (b xor c xor d) to 0xCA62C1D6.toInt()
            }
            val next = a.rotateLeft(5) + f + e + k + w[i]
            e = d; d = c; c = b.rotateLeft(30); b = a; a = next
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e
    }
    return ByteArray(20) { (h[it / 4] ushr (24 - 8 * (it % 4))).toByte() }
}
