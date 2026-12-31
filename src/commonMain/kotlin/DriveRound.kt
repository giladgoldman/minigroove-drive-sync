package app.hush.core

/** One pass between this phone and Drive: bring in first, then save. */
object DriveRound {
    /**
     * [files] is how many backup files Drive had; [stamp] is null when there is still nothing there.
     * [uploaded] is true when the whole file went up. [held] is what to give [DriveNotes.Phone] next time.
     */
    data class Result(val files: Int, val stamp: String?, val uploaded: Boolean, val saved: Boolean, val held: Set<String> = emptySet())

    class NothingToRestore : Exception(
        "No saved records in this Google account. Try the one your other phone uses.")

    class WrongFile(name: String) : Exception(
        "$name is a one-off copy that doesn't sync. Pick ${DriveBackup.NAME} instead.")

    /** The backup this phone was using has gone. Remaking it could bring back what someone meant to delete. */
    class FileGone : Exception(
        "Your backup file is no longer in Google Drive, so nothing is being saved there. Tap Sync now to choose what to do.")

    /** False for a phone that has only the defaults. Such a phone must never write to Drive. */
    fun worthSaving(file: BackupFile) = file.entries.isNotEmpty() ||
        file.children.any { it.lastChangedAt > 0 } || file.trackers.any { it.lastChangedAt > 0 }

    /**
     * [lastStamp] is null until this phone has matched Drive once, so every backup file is read then.
     * [restoring] is for a parent asking for their old records: finding none is a failure.
     * [only] is a file the parent chose, often a partner's. It is then the one file read and written.
     * [remake] is the parent's yes to a new file where the one used before has gone.
     * [invited] is true once this phone's file has been shared, so a partner's phone may read it.
     * [notes] says which entries have changed. [dirty] then means something else has, which needs the whole file.
     */
    inline fun run(
        drive: DriveBackup,
        lastStamp: String?,
        dirty: Boolean,
        restoring: Boolean,
        local: () -> BackupFile,
        bringIn: (BackupFile) -> Unit,
        only: String? = null,
        remake: Boolean = false,
        invited: Boolean = false,
        notes: DriveNotes.Phone? = null,
    ): Result {
        val files = if (only != null) listOf(drive.file(only))
            // a partner's file, once picked, stays visible. Only joining may write to that one
            else drive.all().filter { it.mine }
        if (files.isEmpty() && lastStamp != null && !remake) throw FileGone()
        val newest = files.firstOrNull()
        // files shared before the app did this itself. A refusal must not stop the backup; the next round tries again
        for (file in files) if (file.mine && file.passable) try { drive.keepPrivate(file.id) } catch (_: IOException) {}
        if (only != null) checkName(files.first())
        val unread = when {
            lastStamp == null -> files
            newest != null && (newest.stamp == null || newest.stamp != lastStamp) -> listOf(newest)
            else -> emptyList()
        }
        var write = newest == null || dirty
        var found = false
        val waiting = notes?.waiting.orEmpty()
        var held = notes?.held.orEmpty()
        // oldest first, so the newest has the last word
        for (file in unread.asReversed()) {
            val saved = Backup.read(drive.download(file.id))
            val names = DriveNotes.names(saved, local())
            val theirs = DriveNotes.with(saved, file.notes, names)
            if (file == newest) held = DriveNotes.held(saved, file.notes, names)
            // a baby set up but nothing logged yet still counts: a partner is often invited that early
            found = found || worthSaving(theirs)
            // a file with only the defaults would add a second, empty baby
            if (worthSaving(theirs)) bringIn(theirs)
            // what is waiting is on its way already, so it doesn't mean the file has lost something
            if (file == newest) write = write || Backup.hasNews(local().let { mine -> mine.copy(entries = mine.entries.filter { it.id !in waiting }) }, theirs)
            else write = write || Backup.hasNews(theirs, local())
        }
        if (restoring && !found) throw NothingToRestore()
        if (newest != null && newest !in unread && newest.notes.isNotEmpty()) {
            val before = local()
            val news = DriveNotes.news(before, newest.notes, DriveNotes.names(before))
            if (news.isNotEmpty()) bringIn(BackupFile(exportedAt = before.exportedAt, children = emptyList(), trackers = emptyList(), entries = news))
        }
        val mine = local()
        val names = DriveNotes.names(mine)
        if (newest != null && notes != null && !write) {
            val changes = if (Backup.canNote(mine, joined = only != null, invited)) DriveNotes.plan(notes, mine, newest.notes, held, names) else null
            write = DriveNotes.overdue(notes, newest.notes, held, names) || changes == null && waiting.isNotEmpty()
            if (!write && !changes.isNullOrEmpty()) try {
                drive.note(newest.id, changes)
                val left = newest.notes - changes.keys
                return Result(files.size, newest.stamp, uploaded = false, saved = true, held = held.intersect(left.values.toSet()))
            } catch (refused: DriveError) {
                // no room, perhaps. The whole file does the same job
                if (refused.status != 400 && refused.status != 403) throw refused
                write = waiting.isNotEmpty()
            }
        }
        if (write && worthSaving(mine)) {
            val text = if (Backup.canPack(mine, joined = only != null, invited)) Backup.pack(mine) else Backup.write(mine)
            val stamp = drive.upload(newest?.id, text)
            // cleared next time, once the file is seen to be this one: another phone may be saving over it now
            return Result(files.size, stamp, uploaded = true, saved = true, held = DriveNotes.held(mine, newest?.notes.orEmpty(), names))
        }
        return Result(files.size, newest?.stamp, uploaded = false, saved = newest != null, held = held.intersect(newest?.notes.orEmpty().values.toSet()))
    }

    fun checkName(file: DriveFile) {
        if (file.name != null && file.name != DriveBackup.NAME) throw WrongFile(file.name)
    }

    /** A file the parent picked, read without changing anything. */
    fun read(drive: DriveBackup, id: String): BackupFile {
        val file = drive.file(id)
        checkName(file)
        return drive.records(file)
    }

    /** What this Google account's own backups hold that the phone does not. Reads only. */
    fun extras(drive: DriveBackup, mine: BackupFile): BackupFile {
        val babies = mine.children.map { it.id }.toSet()
        val entries = mine.entries.map { it.id }.toSet()
        val files = drive.all().filter { it.mine }.map(drive::records)
        // an older file can still show something the newest one has deleted
        val theirs = Backup.live(mine.copy(
            trackers = files.flatMap { it.trackers }.groupBy { it.id }.values.map { same -> same.maxBy { it.lastChangedAt } },
            children = files.flatMap { it.children }.groupBy { it.id }.values.map { same -> same.maxBy { it.lastChangedAt } },
            entries = files.flatMap { it.entries }.groupBy { it.id }.values.map { same -> same.maxBy { it.lastChangedAt } }))
        return theirs.copy(children = theirs.children.filter { it.id !in babies && it.lastChangedAt > 0 },
            entries = theirs.entries.filter { it.id !in entries })
    }

    /**
     * Leaves only [keep] in every backup this Google account owns, and marks the rest deleted so other
     * phones drop it too. Checks again after [wait], as another phone may have been saving at the same moment.
     */
    fun replace(drive: DriveBackup, local: BackupFile, keep: BackupFile, at: Long, wait: () -> Unit) {
        val allowed = keep.entries.map { it.id }.toSet() + keep.children.map { it.id }
        repeat(3) { round ->
            if (round > 0) wait()
            val files = drive.all().filter { it.mine }
            val contents = files.map(drive::records)
            val clean = round > 0 && files.all { it.notes.isEmpty() } && contents.all { file ->
                val left = Backup.live(file)
                left.entries.all { it.id in allowed } && left.children.all { it.id in allowed }
            }
            if (clean) return
            val text = Backup.write(Backup.keepOnly(keep, contents + local, at))
            files.forEach { file ->
                drive.upload(file.id, text)
                if (file.notes.isNotEmpty()) drive.note(file.id, file.notes.mapValues { null })
            }
            if (files.isEmpty()) return
        }
        wait()
        if (drive.all().filter { it.mine }.any { Backup.live(drive.records(it)).entries.any { e -> e.id !in allowed } })
            error("Another phone keeps saving to this backup. Close MiniGroove on it, then try again.")
    }
}
