package app.hush.data

import android.accounts.Account
import android.content.Context
import android.content.Intent
import androidx.work.*
import app.hush.core.Backup
import app.hush.core.BackupFile
import app.hush.core.DriveBackup
import app.hush.core.DriveError
import app.hush.core.DriveNotes
import app.hush.core.DriveRound
import app.hush.core.Preview
import app.hush.repo
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Keeps one Drive file in step with this phone: the parent's own backup, or one a partner
 * shared with them and they picked. The app can see no other files.
 */
object DriveSync {
    private const val SOON = "drive-soon"
    private const val OPEN = "drive-open"
    private const val REGULAR = "drive-daily"
    private val changes = AtomicInteger()
    private val running = Mutex()
    private val offs = AtomicInteger()

    /**
     * One at a time. Never held by the main thread, as a sync started from a screen would then need that
     * thread to let go, and could keep every later one waiting.
     */
    private suspend fun <T> alone(work: suspend () -> T): T = withContext(Dispatchers.IO) { running.withLock { work() } }

    /** With [pick], Google's own screen also asks the parent to choose a file. */
    private fun request(pick: Boolean, account: String?) = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive.file")))
        .apply {
            if (pick) {
                setOptOutIncludingGrantedScopes(true)
                // a phone can hold several accounts, and the file is only shared with one of them
                setPrompt(AuthorizationRequest.Prompt.CONSENT or AuthorizationRequest.Prompt.SELECT_ACCOUNT)
                addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER, "true")
                addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_MIMETYPES, "application/json")
            }
            // once joined, stay on the account the file was shared with
            else if (account != null) setAccount(Account(account, "com.google"))
        }
        .build()

    suspend fun authorize(context: Context, pick: Boolean = false): AuthorizationResult = suspendCancellableCoroutine { wait ->
        Identity.getAuthorizationClient(context).authorize(request(pick, context.repo.prefs.flow.value.sharedAccount))
            .addOnSuccessListener { wait.resume(it) }
            .addOnFailureListener { wait.resumeWithException(it) }
    }

    /** Throws if the parent closed Google's screen or said no. */
    fun finishConsent(context: Context, data: Intent?): AuthorizationResult =
        Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)

    /** Records seen in Drive but not brought in yet. [file] is null for the parent's own backup. */
    class Found(val account: String?, val file: String?, val preview: Preview)

    /** The account that was chosen has no MiniGroove file shared with it. */
    class NotShared(val account: String?) : Exception("That account hasn't been given a MiniGroove file. Nothing was changed.")

    /** Reads the file a partner just picked, and changes nothing. */
    suspend fun lookAtPicked(context: Context, picked: AuthorizationResult): Found {
        val (account, id, _) = whichFile(picked)
        return withContext(Dispatchers.IO) {
            val drive = DriveBackup(picked.accessToken ?: error("Google sign-in did not finish"))
            val file = try { drive.file(id) } catch (gone: DriveError) {
                throw if (gone.status == 404) NotShared(account) else gone
            }
            file.name?.let { if (it != DriveBackup.NAME) throw DriveRound.WrongFile(it) }
            look(account, id, listOf(drive.records(file)))
        }
    }

    /** Reads a parent's own backups, and changes nothing. */
    suspend fun lookAtOwn(granted: AuthorizationResult): Found = withContext(Dispatchers.IO) {
        val drive = DriveBackup(granted.accessToken ?: error("Google sign-in did not finish"))
        look(drive.account(), null, drive.all().filter { it.mine }.map(drive::records))
    }

    private fun look(account: String?, id: String?, files: List<BackupFile>): Found {
        val preview = Preview.of(files.filter(DriveRound::worthSaving))
        // records that were all deleted leave a file with nothing to show
        if (preview.children.isEmpty()) throw DriveRound.NothingToRestore()
        return Found(account, id, preview)
    }

    /** The parent said yes to what was found: bring it in and keep it in step. */
    suspend fun accept(context: Context, found: Found) {
        try {
            if (found.file != null) joinFile(context, found.account, found.file) else turnOn(context, restoring = true)
        } catch (lost: java.io.IOException) {
            // once the records are in, only saving back is left, and that tries again by itself
            if (!context.repo.prefs.flow.value.drive) throw lost
            now(context)
        }
        context.repo.prefs.update { it.copy(setupDone = true, chooseReminder = true, wasCleared = false) }
    }

    /**
     * Switches this phone to the file just picked. Nothing changes unless it can be read.
     * Without [keepMine], what was on this phone is dropped rather than copied into the partner's records.
     */
    suspend fun join(context: Context, picked: AuthorizationResult, keepMine: Boolean = true): String {
        val (account, id, named) = whichFile(picked)
        if (!keepMine) {
            val theirs = withContext(Dispatchers.IO) { DriveRound.read(DriveBackup(picked.accessToken.orEmpty()), id) }
            if (Backup.live(theirs).children.isEmpty()) throw DriveRound.NothingToRestore()
            context.repo.replaceWith(theirs)
        }
        joinFile(context, account, id)
        return if (named) "Joined the shared records" else "Joined the shared records (found by owner)"
    }

    /** The account, the file, and whether Google said which file it was. */
    private suspend fun whichFile(picked: AuthorizationResult): Triple<String?, String, Boolean> {
        val named = picked.tokenResponseParams?.getString("picked_file_ids")
            ?.split(",", " ")?.firstOrNull { it.isNotBlank() }
        // if Google does not say which, the one belonging to someone else is the partner's
        val token = picked.accessToken ?: error("Google sign-in did not finish")
        val (account, id) = withContext(Dispatchers.IO) {
            val drive = DriveBackup(token)
            drive.account() to (named ?: drive.all().firstOrNull { !it.mine }?.id)
        }
        return Triple(account, id ?: throw NotShared(account), named != null)
    }

    private suspend fun joinFile(context: Context, account: String?, id: String) {
        val before = context.repo.prefs.flow.value.sharedAccount
        context.repo.prefs.update { it.copy(sharedAccount = account) }
        runCatching { sync(context, restoring = true, join = id) }
            .onFailure { context.repo.prefs.update { if (it.sharedFile == id) it else it.copy(sharedAccount = before) } }
            .getOrThrow()
        keepChecking(context)
    }

    /** Gives a partner this phone's own backup file. Returns what to tell the parent. */
    suspend fun share(context: Context, email: String): String {
        check(context.repo.prefs.flow.value.sharedFile == null) { "This phone uses your partner's file, so only they can share it" }
        // the file has to exist, with everything on this phone in it
        sync(context)
        return withContext(Dispatchers.IO) {
            val token = authorize(context).accessToken ?: error("Google sign-in has expired. Tap Sync now.")
            val drive = DriveBackup(token)
            val file = drive.all().firstOrNull { it.mine } ?: error("Log something first, then share")
            if (file.passable) drive.keepPrivate(file.id)
            try {
                drive.share(file.id, email, "I've shared our MiniGroove baby records with you. Install MiniGroove, " +
                    "tap Yes, my partner is, choose this Google account and pick ${DriveBackup.NAME}.")
            } catch (refused: DriveError) {
                if (refused.status != 400) throw refused
                error("Google could not share with that address. Use the email of their Google account.")
            }
            context.repo.prefs.update { it.copy(sharedWith = email, shareLost = false) }
            // until the partner's phone says what it can read, the file has to suit an older app too
            soon(context)
            "Shared with $email. Google has emailed them."
        }
    }

    /**
     * Brings in anything Drive has that this phone does not, then saves. So a new or
     * second phone can never wipe an older backup, and an empty one writes nothing.
     */
    suspend fun sync(context: Context, restoring: Boolean = false, join: String? = null, remake: Boolean = false): DriveRound.Result {
        val asked = offs.get()
        return alone {
            // turned off while waiting: carrying on could refill a phone that was just cleared
            if (offs.get() != asked) throw CancellationException("Syncing was turned off")
            round(context, restoring, join, remake)
        }
    }

    private suspend fun open(context: Context): DriveBackup {
        // without a limit, one answer that never came would stop all syncing until the app restarted
        val auth = withTimeoutOrNull(60_000) { authorize(context) } ?: error("Google did not answer. It will try again.")
        return DriveBackup(auth.accessToken.takeUnless { auth.hasResolution() }
            ?: error("Google sign-in has expired. Tap Sync now."))
    }

    /** Only while [running] is held. */
    private suspend fun round(context: Context, restoring: Boolean, join: String?, remake: Boolean): DriveRound.Result =
        withContext(Dispatchers.IO) {
            val drive = open(context)
            val prefs = context.repo.prefs
            var result: DriveRound.Result
            val only = join ?: prefs.flow.value.sharedFile
            var fresh = join != null
            val started = offs.get()
            do {
                val seen = changes.get()
                val dirty = prefs.flow.value.driveDirty
                val key = prefs.flow.value.driveKey ?: DriveNotes.newKey().also { new -> prefs.update { it.copy(driveKey = new) } }
                val sending = prefs.flow.value.driveWaiting
                result = DriveRound.run(drive, prefs.flow.value.driveStamp.takeUnless { fresh }, dirty, restoring,
                    local = { context.repo.backup() }, bringIn = {
                        context.repo.restore(it, upload = false, joining = join != null)
                        // if the internet drops now, these records must not be left out of step with Drive
                        if (restoring && offs.get() == started) prefs.update { p -> p.copy(drive = true, sharedFile = only, driveDirty = true) }
                    },
                    only = only, remake = remake, invited = prefs.flow.value.sharedWith != null,
                    notes = DriveNotes.Phone(key, sending, prefs.flow.value.driveHeld, System.currentTimeMillis()))
                fresh = false
                // turned off while this was running: do not switch it back on
                if (offs.get() != started) break
                val saved = result.saved
                val stamp = result.stamp
                val held = result.held
                // a new file is not the one the partner was given
                val replaced = result.files == 0 && result.uploaded
                prefs.update {
                    it.copy(sharedWith = it.sharedWith.takeUnless { replaced },
                        shareLost = it.shareLost || replaced && it.sharedWith != null,
                        drive = true, driveProblem = null, driveStamp = stamp, sharedFile = only,
                        driveBackupAt = if (saved) System.currentTimeMillis() else it.driveBackupAt,
                        // something logged after this round looked still has to go up
                        driveDirty = it.driveDirty && (!dirty || changes.get() != seen),
                        driveWaiting = if (changes.get() == seen) it.driveWaiting - sending else it.driveWaiting,
                        driveHeld = held)
                }
            } while (changes.get() != seen)
            if (Backup.isCleared(context.repo.backup())) {
                // someone sharing these records deleted them all, so this phone starts again too
                forget(context, byAnotherPhone = true)
                if (join != null || restoring) error("The records in that file have been deleted. Nothing was brought in.")
            }
            result
        }

    /** Turning off cancels background work, which may be what is running this, so it must not stop half way. */
    private suspend fun forget(context: Context, byAnotherPhone: Boolean = false) = withContext(NonCancellable) {
        context.repo.eraseThisPhone()
        context.repo.prefs.update { it.copy(wasCleared = byAnotherPhone, clearedAt = System.currentTimeMillis()) }
        turnOff(context)
    }

    /** Clears this phone only. Drive, and anyone sharing it, keep everything. */
    suspend fun deleteHere(context: Context) {
        if (context.repo.prefs.flow.value.drive) turnOff(context)
        alone { context.repo.eraseThisPhone() }
    }

    /** Clears Drive first, then this phone. If Drive can't be reached, this phone is left as it was. */
    suspend fun deleteEverywhere(context: Context) = alone {
        withContext(Dispatchers.IO) {
            check(context.repo.prefs.flow.value.sharedFile == null) { "Only the parent whose Google Drive holds the file can delete it" }
            val mine = context.repo.backup()
            val nothing = BackupFile(exportedAt = 0, children = emptyList(), trackers = emptyList(), entries = emptyList())
            DriveRound.replace(open(context), mine, nothing, System.currentTimeMillis()) { Thread.sleep(5_000) }
            forget(context)
        }
    }

    /** What an older backup in this Google account would add to this phone. */
    suspend fun oldRecords(context: Context): BackupFile = alone {
        withContext(Dispatchers.IO) { DriveRound.extras(open(context), context.repo.backup()) }
    }

    /** Turns Drive on with only this phone's records, deleting the older ones it holds. */
    suspend fun startFresh(context: Context): String {
        alone {
            withContext(Dispatchers.IO) {
                val mine = context.repo.backup()
                DriveRound.replace(open(context), mine, mine, System.currentTimeMillis()) { Thread.sleep(5_000) }
            }
        }
        return turnOn(context)
    }

    /** Returns what to tell the parent. */
    suspend fun turnOn(context: Context, restoring: Boolean = false, remake: Boolean = false): String {
        val result = sync(context, restoring, remake = remake)
        keepChecking(context)
        return when {
            restoring -> "Restored from Google Drive"
            result.saved -> "Backed up to Google Drive"
            else -> "Google Drive is on. It saves once you log something."
        }
    }

    /** A look for the partner's news while the app is on screen. Failure shows on the backup card. */
    suspend fun check(context: Context) {
        // a look booked before syncing was stopped must not switch it back on
        if (!context.repo.prefs.flow.value.drive) return
        runCatching { sync(context) }.onFailure { problem ->
            if (problem is CancellationException) throw problem
            context.repo.prefs.update { it.copy(driveProblem = explain(problem)) }
        }
    }

    /** Android allows background checks no more often than every 15 minutes. */
    private fun keepChecking(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            REGULAR, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<DriveWorker>(15, TimeUnit.MINUTES).setConstraints(online).build())
    }

    /** Straight away: when the app is opened, or the parent asks to try again. */
    fun now(context: Context) {
        keepChecking(context)
        WorkManager.getInstance(context).enqueueUniqueWork(OPEN, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<DriveWorker>().setConstraints(online).build())
    }

    fun turnOff(context: Context) {
        offs.incrementAndGet()
        WorkManager.getInstance(context).cancelUniqueWork(REGULAR)
        WorkManager.getInstance(context).cancelUniqueWork(SOON)
        WorkManager.getInstance(context).cancelUniqueWork(OPEN)
        context.repo.prefs.update { it.copy(drive = false, driveProblem = null, driveStamp = null, sharedFile = null, sharedAccount = null, sharedWith = null, shareLost = false,
            driveWaiting = emptySet(), driveHeld = emptySet(), alarms = emptyList(), sharedTimings = null) }
    }

    /**
     * Seconds after something is logged. Logs made close together share the one upload.
     * [straightAway] also tries this moment; the job stays as a backstop in case Android stops the app first.
     * [entry] is the one that changed, if that is all that did.
     */
    fun soon(context: Context, straightAway: Boolean = false, entry: String? = null) {
        // counted first, or a save finishing just now could take this change for one it sent
        changes.incrementAndGet()
        context.repo.prefs.update { if (entry != null) it.copy(driveWaiting = it.driveWaiting + entry) else it.copy(driveDirty = true) }
        WorkManager.getInstance(context).enqueueUniqueWork(SOON, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<DriveWorker>().setInitialDelay(10, TimeUnit.SECONDS).setConstraints(online).build())
        if (straightAway) context.repo.scope.launch { check(context) }
    }

    private val online get() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun offline(problem: Throwable) = problem is ApiException && problem.statusCode == CommonStatusCodes.NETWORK_ERROR ||
        problem is java.net.UnknownHostException || problem is java.net.ConnectException || problem is java.net.SocketTimeoutException

    fun explain(problem: Throwable): String = when {
        offline(problem) -> "No internet. It will try again."
        // Google does not recognise this app yet: code 10, or code 8 with this wording
        problem is ApiException && (problem.statusCode == 10 || "UNREGISTERED_ON_API_CONSOLE" in problem.message.orEmpty()) -> "Google has not been set up for this app yet. See the Drive setup steps."
        problem is ApiException -> "Google sign-in did not finish (code ${problem.statusCode})"
        problem is DriveError && problem.status == 404 -> "The shared file can't be opened. Check it is still shared with you."
        problem is kotlinx.serialization.SerializationException -> "That isn't a MiniGroove backup file. Nothing was changed."
        problem is DriveError && problem.status == 403 -> "Google Drive refused. Check the Drive API is turned on."
        else -> problem.message ?: "Google Drive backup did not work"
    }
}

class DriveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repo = applicationContext.repo
        if (!repo.prefs.flow.value.drive) return Result.success()
        return runCatching { DriveSync.sync(applicationContext) }.fold({ Result.success() }) { problem ->
            // Android stopping the job is not a Drive problem to tell the parent about
            if (problem is CancellationException) throw problem
            repo.prefs.update { it.copy(driveProblem = DriveSync.explain(problem)) }
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}
