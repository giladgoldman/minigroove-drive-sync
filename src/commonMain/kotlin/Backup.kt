package app.hush.core

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BackupFile(
    @EncodeDefault val app: String = "minigroove",
    @EncodeDefault val version: Int = 2,
    val exportedAt: Long,
    val children: List<Child>,
    val trackers: List<Tracker>,
    val entries: List<Entry>,
    /** What each parent's own phone has its alarms set to, only for the other parent to see. */
    val alarms: List<PhoneAlarms> = emptyList(),
    /** Everything above, compressed. The lists beside it are then empty. */
    val packed: String? = null,
)

/** When one phone's alarms go off. How they alert is left out, as that stays private to each phone. */
@Serializable
data class PhoneAlarms(
    /** The parent whose Drive holds the file, or the one who joined it. This outlasts a change of phone. */
    val owner: Boolean,
    val timings: List<AlarmTiming>,
    val lastChangedAt: Long,
    /** The newest file version that phone can read. Phones from before this don't say, and can read 2. */
    val reads: Int = 2,
)

@Serializable
data class AlarmTiming(
    val trackerId: String, val on: Boolean, val intervalMinutes: Int, val countFrom: CountFrom,
    val dailyAt: Int? = null, val sinceLogged: Boolean? = null,
) {
    fun matches(alarm: AlarmConfig, mode: LogMode) = dailyAt == alarm.dailyAt && sinceLogged == alarm.sinceLogged &&
        // a set time has no interval, and only "after the last one" chooses between start and end
        (dailyAt != null || intervalMinutes == alarm.intervalMinutes &&
            (mode != LogMode.TIMER || sinceLogged == true || countFrom == alarm.countFrom))
}

/** What a saved file holds, to show a parent before any of it is brought in. */
data class Preview(val children: List<Child>, val entries: Int, val lastFeed: Long?) {
    companion object {
        fun of(files: List<BackupFile>): Preview {
            // the same record can be in more than one file, so the latest version of each counts
            val children = files.flatMap { it.children }.groupBy { it.id }.values.map { same -> same.maxBy { it.lastChangedAt } }
                .filter { it.deletedAt == null }
            val shown = children.map { it.id }.toSet()
            val entries = files.flatMap { it.entries }.groupBy { it.id }.values.map { same -> same.maxBy { it.lastChangedAt } }
                .filter { it.deletedAt == null && it.childId in shown }
            return Preview(children, entries.size, entries.filter { it.trackerId == BuiltIn.FEED }.maxOfOrNull { it.startAt })
        }
    }
}

@OptIn(ExperimentalEncodingApi::class)
object Backup {
    /** What this app can read, told to the phones sharing the file: 3 is a compressed file, 4 is notes beside it too. */
    const val READS = 4
    /** The newest layout of the file itself. */
    private const val NEWEST = 3

    // blanks are left out, and every version fills them in again when reading
    private val json = Json { ignoreUnknownKeys = true }

    fun write(file: BackupFile): String = json.encodeToString(BackupFile.serializer(), file)

    /**
     * About a fifth of the size once there is some history. It is still a JSON file, so an app too old to
     * read it sees the version, says it is out of date, and leaves the file alone.
     */
    fun pack(file: BackupFile): String {
        return write(BackupFile(version = 3, exportedAt = file.exportedAt, children = emptyList(), trackers = emptyList(),
            entries = emptyList(), packed = Base64.encode(gzip(write(file).encodeToByteArray()))))
    }

    /** True when every phone sharing the file is known to read a compressed one. */
    fun canPack(file: BackupFile, joined: Boolean, invited: Boolean) = allRead(3, file, joined, invited)

    /** True when they are all known to look at the [DriveNotes] beside it as well. */
    fun canNote(file: BackupFile, joined: Boolean, invited: Boolean) = allRead(4, file, joined, invited)

    /**
     * [joined] is a phone using its partner's file. [invited] is a partner who may not have synced yet.
     */
    private fun allRead(version: Int, file: BackupFile, joined: Boolean, invited: Boolean): Boolean {
        val partnerSeen = file.alarms.any { it.owner == joined }
        return file.alarms.all { it.reads >= version } && (partnerSeen || !joined && !invited)
    }

    fun read(text: String): BackupFile {
        val file = open(text)
        val packed = file.packed ?: return file
        return open(gunzip(Base64.decode(packed)).decodeToString())
    }

    private fun open(text: String): BackupFile {
        val file = json.decodeFromString(BackupFile.serializer(), text)
        // "hush" is what versions before 0.5 wrote
        require(file.app == "minigroove" || file.app == "hush") { "This is not a MiniGroove backup file" }
        require(file.version <= NEWEST) { "This backup was made by a newer version of MiniGroove" }
        return file
    }

    /** True when this phone holds something the shared file lacks, so it needs writing back. */
    fun hasNews(mine: BackupFile, theirs: BackupFile): Boolean =
        entries(theirs.entries, mine.entries).isNotEmpty() ||
            merge(theirs.children, mine.children, { it.id }, { it.lastChangedAt }).isNotEmpty() ||
            merge(theirs.trackers, mine.trackers, { it.id }, { it.lastChangedAt }).isNotEmpty() ||
            // an older phone drops what a phone can read each time it saves. Putting that back can wait for the next save
            alarms(theirs.alarms, mine.alarms).map { it.copy(reads = 0) }.toSet() != theirs.alarms.map { it.copy(reads = 0) }.toSet()

    /** The latest from each parent. */
    fun alarms(mine: List<PhoneAlarms>, theirs: List<PhoneAlarms>): Set<PhoneAlarms> =
        (mine + theirs).groupBy { it.owner }.values.map { same -> same.maxWith(compareBy({ it.lastChangedAt }, { it.reads })) }.toSet()

    /** Like [merge], but the first person to finish a timer wins, so a phone that had not caught up can't undo that. */
    fun entries(mine: List<Entry>, theirs: List<Entry>): List<Entry> {
        val current = mine.associateBy { it.id }
        return theirs.filter { item -> current[item.id]?.let { replaces(item, it) } ?: true }
    }

    private fun replaces(new: Entry, old: Entry): Boolean {
        val later = new.lastChangedAt > old.lastChangedAt
        return when {
            finishedFirst(new, old) && (new.deletedAt != null || old.deletedAt == null) -> true
            finishedFirst(old, new) && (old.deletedAt != null || new.deletedAt == null) -> false
            // a delete on purpose, and bringing something back, both go by time
            new.deletedAt == null && old.deletedAt == null && new.run != old.run -> new.run > old.run
            else -> later
        }
    }

    /** True when [a] was finished before [b] was, or while [b] was still going. */
    fun finishedFirst(a: Entry, b: Entry): Boolean {
        val closed = a.closedAt ?: return false
        val other = b.closedAt
        return a.run == b.run && if (other != null) closed < other else b.endAt == null
    }

    /** Restore never loses newer data: for each id the latest change wins, deletes included. */
    fun <T> merge(mine: List<T>, theirs: List<T>, id: (T) -> String, changed: (T) -> Long): List<T> {
        val current = mine.associateBy(id)
        return theirs.filter { item -> current[id(item)]?.let { changed(item) > changed(it) } ?: true }
    }

    /** Only what a parent can still see: nothing deleted, and nothing belonging to a baby who was removed. */
    fun live(file: BackupFile): BackupFile {
        val babies = file.children.filter { it.deletedAt == null }
        val ids = babies.map { it.id }.toSet()
        return file.copy(children = babies, trackers = file.trackers.filter { it.deletedAt == null },
            entries = file.entries.filter { it.deletedAt == null && it.childId in ids })
    }

    /** True for records that were all deleted on purpose, not for a phone nobody has used yet. */
    fun isCleared(file: BackupFile): Boolean {
        val left = live(file)
        return left.entries.isEmpty() && left.children.none { it.lastChangedAt > 0 } &&
            file.children.any { it.deletedAt != null && it.lastChangedAt > 0 }
    }

    /**
     * [file] ready to restore over [mine] after a big delete. Deletes normally win over older copies, so what
     * went with a removed baby or a full clear is marked as changed [at] now, or it would vanish again.
     * Entries deleted one at a time stay deleted. [clearedAt] is when this phone last forgot everything.
     */
    fun bringBack(file: BackupFile, mine: BackupFile, clearedAt: Long, at: Long): BackupFile {
        val babies = mine.children.associateBy { it.id }
        val trackers = mine.trackers.associateBy { it.id }
        val entries = mine.entries.associateBy { it.id }
        fun cleared(changed: Long) = changed <= clearedAt
        return file.copy(
            children = file.children.map { old ->
                val now = babies[old.id]
                val gone = if (now == null) cleared(old.lastChangedAt) else now.deletedAt != null
                if (old.deletedAt == null && gone) old.copy(lastChangedAt = maxOf(at, (now?.lastChangedAt ?: 0) + 1)) else old
            },
            trackers = file.trackers.map { old ->
                val now = trackers[old.id]
                // a full clear takes the name out; one the parent removed keeps it, and stays removed
                val gone = if (now == null || now.lastChangedAt == 0L) old.lastChangedAt > 0 && cleared(old.lastChangedAt)
                    else now.deletedAt != null && now.name.isEmpty()
                if (old.deletedAt == null && gone) old.copy(lastChangedAt = maxOf(at, (now?.lastChangedAt ?: 0) + 1)) else old
            },
            entries = file.entries.map { old ->
                val now = entries[old.id]
                val gone = if (now == null) cleared(old.lastChangedAt)
                    else now.deletedAt != null && (now.childId.isEmpty() || babies[now.childId]?.deletedAt != null)
                // counts as started again, or one finished before the delete would stay deleted
                if (old.deletedAt == null && gone) old.copy(lastChangedAt = maxOf(at, (now?.lastChangedAt ?: 0) + 1),
                    run = maxOf(old.run, now?.run ?: 0) + 1) else old
            })
    }

    /**
     * [keep], plus everything else in [known] marked deleted with its details taken out. The ids have to
     * stay, or another phone that still has a record would add it back.
     */
    fun keepOnly(keep: BackupFile, known: List<BackupFile>, at: Long): BackupFile {
        fun <T> rest(kept: List<T>, all: List<T>, id: (T) -> String, changed: (T) -> Long): Map<String, Long> {
            val ids = kept.map(id).toSet()
            // later than any change to it, even if another phone's clock runs fast
            return all.filter { id(it) !in ids }.groupBy(id).mapValues { (_, same) -> maxOf(at, same.maxOf(changed) + 1) }
        }
        val children = rest(keep.children, known.flatMap { it.children }, { it.id }, { it.lastChangedAt })
        val entries = rest(keep.entries, known.flatMap { it.entries }, { it.id }, { it.lastChangedAt })
        val trackers = rest(keep.trackers, known.flatMap { it.trackers }, { it.id }, { it.lastChangedAt })
        return keep.copy(exportedAt = at,
            children = keep.children + children.map { (id, time) -> Child(id, "", lastChangedAt = time, deletedAt = time) },
            trackers = keep.trackers + trackers.map { (id, time) ->
                // feed, sleep and nappy are always there, so they go back to how they started
                BuiltIn.defaults.firstOrNull { it.id == id }?.copy(lastChangedAt = time)
                    ?: Tracker(id, "", LogMode.ONE_TAP, "other", lastChangedAt = time, deletedAt = time)
            },
            entries = keep.entries + entries.map { (id, time) -> Entry(id, "", "", 0, 0, lastChangedAt = time, deletedAt = time) })
    }
}
