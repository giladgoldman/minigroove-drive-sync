package app.hush.core

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Small notes kept on the backup file itself (Drive's appProperties), one changed entry in each. Most saves
 * are then a few hundred bytes, and the whole file goes up only now and then.
 *
 * Each phone writes only its own notes, so two phones saving at the same moment can't overwrite each other.
 * A note goes only once the file has been seen to hold what it says.
 */
@OptIn(ExperimentalEncodingApi::class)
object DriveNotes {
    /** Google allows 30 on a file, so two phones get 15 each. */
    private const val ALL = 30
    private const val EACH = 15
    /** Google's limit for a note and its name together. */
    private const val LIMIT = 124
    private const val DAY = 24 * 3_600_000L
    /** How long a phone's name is. One more letter says which of its notes it is. */
    private const val KEY = 3
    private const val LETTERS = "abcdefghijklmnopqrstuvwxyz0123456789"
    /** Says how the rest is laid out, so that can change one day. */
    private const val LAYOUT = "1"

    /** A name for one phone's notes. */
    fun newKey(): String = List(KEY) { LETTERS.random() }.joinToString("")

    /** What one phone needs to know to save with notes. */
    class Phone(
        val key: String,
        /** The entries changed since they were last sent. */
        val waiting: Set<String>,
        /** The notes the file is known to hold already, as it was when this phone last matched it. */
        val held: Set<String>,
        val now: Long,
    )

    /** What each short name in a note stands for. Two ids that shorten to the same thing are both left out. */
    fun names(vararg files: BackupFile): Map<Int, String> =
        files.flatMap { file -> file.children.map { it.id } + file.trackers.map { it.id } }.distinct()
            .groupBy(::short).filterValues { it.size == 1 }.mapValues { it.value.single() }

    private fun short(id: String) = id.encodeToByteArray().fold(0x811C9DC5.toInt()) { h, b -> (h xor (b.toInt() and 0xFF)) * 16777619 }

    /** [entry] as a note, or null if it won't fit or wouldn't read back exactly the same. */
    fun write(entry: Entry, names: Map<Int, String>): String? {
        val out = Writer()
        val id = entry.id.replace("-", "")
        if (id.length != 32 || id.any { it !in "0123456789abcdef" }) return null
        id.chunked(2).forEach { out.byte(it.toInt(16)) }
        val extras = listOf(entry.endAt, entry.deletedAt, entry.pausedAt, entry.sideSince, entry.closedAt,
            entry.detail, entry.unit, entry.note, entry.side, entry.amount)
        out.number(extras.foldIndexed(0L) { i, bits, it -> if (it != null) bits or (1L shl i) else bits })
        out.fixed(short(entry.childId).toLong(), 4)
        out.fixed(short(entry.trackerId).toLong(), 4)
        out.number(entry.startAt)
        listOf(entry.lastChangedAt - entry.startAt, entry.pausedMs, entry.leftMs, entry.rightMs, entry.run.toLong()).forEach(out::number)
        for (it in extras) when (it) {
            is Long -> out.number(it - entry.startAt)
            is String -> out.text(it)
            is Double -> out.fixed(it.toRawBits(), 8)
        }
        val note = LAYOUT + Base64.UrlSafe.encode(out.bytes()).trimEnd('=')
        // reading it back also catches anything added to Entry later and forgotten here
        return note.takeIf { it.length + KEY + 1 <= LIMIT && read(it, names) == entry }
    }

    /** Null for a note this phone can't make sense of, such as one for a tracker it hasn't heard of. */
    fun read(note: String, names: Map<Int, String>): Entry? = try {
        if (!note.startsWith(LAYOUT)) null else {
            val packed = note.drop(LAYOUT.length)
            val from = Reader(Base64.UrlSafe.decode(packed + "=".repeat((4 - packed.length % 4) % 4)))
            val hex = List(16) { hex(from.byte().toByte()) }.joinToString("")
            val id = listOf(hex.take(8), hex.substring(8, 12), hex.substring(12, 16), hex.substring(16, 20), hex.drop(20)).joinToString("-")
            val bits = from.number()
            val child = names[from.fixed(4).toInt()]
            val tracker = names[from.fixed(4).toInt()]
            val start = from.number()
            val (changed, pausedMs, leftMs, rightMs, run) = List(5) { from.number() }
            fun has(i: Int) = bits and (1L shl i) != 0L
            fun time(i: Int) = if (has(i)) start + from.number() else null
            fun text(i: Int) = if (has(i)) from.text() else null
            val times = List(5, ::time)
            val texts = List(4) { text(it + 5) }
            val amount = if (has(9)) Double.fromBits(from.fixed(8)) else null
            if (child == null || tracker == null) null
            else Entry(id, child, tracker, start, endAt = times[0], detail = texts[0], amount = amount, unit = texts[1], note = texts[2],
                lastChangedAt = start + changed, deletedAt = times[1], pausedAt = times[2], pausedMs = pausedMs, side = texts[3],
                sideSince = times[3], leftMs = leftMs, rightMs = rightMs, closedAt = times[4], run = run.toInt())
        }
    } catch (_: IllegalArgumentException) { null } catch (_: IndexOutOfBoundsException) { null }

    /**
     * What the notes hold that [file] doesn't. Taken one at a time, as both parents can have a note about the
     * same entry, and the last in the list must not just win.
     */
    fun news(file: BackupFile, notes: Map<String, String>, names: Map<Int, String>): List<Entry> {
        if (notes.isEmpty()) return emptyList()
        val current = file.entries.associateBy { it.id }
        val better = mutableMapOf<String, Entry>()
        for (entry in notes.values.mapNotNull { read(it, names) }) {
            if (beats(entry, better[entry.id] ?: current[entry.id])) better[entry.id] = entry
        }
        return better.values.toList()
    }

    private fun beats(new: Entry, old: Entry?) = Backup.entries(listOfNotNull(old), listOf(new)).isNotEmpty()

    /** [file] brought up to date by its notes. */
    fun with(file: BackupFile, notes: Map<String, String>, names: Map<Int, String> = names(file)): BackupFile {
        val news = news(file, notes, names).associateBy { it.id }
        return if (news.isEmpty()) file else file.copy(entries = file.entries.filter { it.id !in news } + news.values)
    }

    /** The notes that say nothing [file] doesn't already hold. */
    fun held(file: BackupFile, notes: Map<String, String>, names: Map<Int, String>): Set<String> {
        if (notes.isEmpty()) return emptySet()
        val current = file.entries.associateBy { it.id }
        return notes.values.filter { note -> read(note, names)?.let { !beats(it, current[it.id]) } == true }.toSet()
    }

    /** True once a note has waited a day, so the file itself is never far behind. */
    fun overdue(phone: Phone, notes: Map<String, String>, held: Set<String>, names: Map<Int, String>) =
        notes.any { (slot, note) -> note !in held && old(phone, slot, note, names) }

    /** Another phone looks after its own, unless it hasn't for days: it may have been replaced. */
    private fun old(phone: Phone, slot: String, note: String, names: Map<Int, String>): Boolean {
        val entry = read(note, names) ?: return false
        return entry.lastChangedAt < phone.now - if (slot.startsWith(phone.key)) DAY else 2 * DAY
    }

    /** Notes that are no longer needed, as changes to make: null takes one away. */
    fun spent(phone: Phone, notes: Map<String, String>, held: Set<String>, names: Map<Int, String>): Map<String, String?> =
        notes.filter { (slot, note) -> note in held && (slot.startsWith(phone.key) || old(phone, slot, note, names)) }.mapValues { null }

    /** The notes to change so Drive has everything waiting, or null if the whole file has to go up instead. */
    fun plan(phone: Phone, mine: BackupFile, notes: Map<String, String>, held: Set<String>, names: Map<Int, String>): Map<String, String?>? {
        val changes = spent(phone, notes, held, names).toMutableMap()
        val own = notes.filterKeys { it.startsWith(phone.key) }
        val slots = own.mapNotNull { (slot, note) -> read(note, names)?.let { it.id to slot } }.toMap()
        val kept = phone.waiting.mapNotNull { slots[it] }.toSet()
        val free = LETTERS.take(EACH).map { phone.key + it }.filter { (it !in own || it in changes) && it !in kept }.toMutableList()
        val entries = mine.entries.associateBy { it.id }
        for (id in phone.waiting) {
            val note = write(entries[id] ?: return null, names) ?: return null
            if (own[slots[id]] == note) continue
            val slot = slots[id] ?: free.removeFirstOrNull() ?: return null
            changes[slot] = note
        }
        return changes.takeIf { (notes - changes.keys).size + changes.values.count { it != null } <= ALL }
    }

    private class Writer {
        private val out = mutableListOf<Byte>()
        fun bytes() = out.toByteArray()
        fun byte(value: Int) { out += value.toByte() }
        fun fixed(value: Long, size: Int) { for (i in size - 1 downTo 0) byte((value ushr (8 * i)).toInt()) }
        /** Small numbers take little room, below zero too. */
        fun number(value: Long) {
            var left = (value shl 1) xor (value shr 63)
            while (left and 0x7F.inv() != 0L) { byte((left and 0x7F).toInt() or 0x80); left = left ushr 7 }
            byte(left.toInt())
        }
        fun text(value: String) = value.encodeToByteArray().let { number(it.size.toLong()); out += it.toList() }
    }

    private class Reader(private val from: ByteArray) {
        private var at = 0
        fun byte() = from[at++].toInt() and 0xFF
        fun fixed(size: Int) = (0 until size).fold(0L) { value, _ -> (value shl 8) or byte().toLong() }
        fun number(): Long {
            var value = 0L
            for (shift in 0 until 64 step 7) {
                val next = byte()
                value = value or ((next and 0x7F).toLong() shl shift)
                if (next < 0x80) break
            }
            return (value ushr 1) xor -(value and 1)
        }
        fun text() = number().toInt().let { size -> from.copyOfRange(at, at + size).decodeToString().also { at += size } }
    }
}
