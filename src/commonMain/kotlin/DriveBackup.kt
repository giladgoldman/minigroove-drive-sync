package app.hush.core

import kotlinx.serialization.json.*

/** A file on Drive. The stamp changes whenever its contents do. */
data class DriveFile(val id: String, val stamp: String?, val mine: Boolean = true, val name: String? = null,
    /** Anyone it is shared with could share it on. */
    val passable: Boolean = false,
    /** See [DriveNotes]. Changing one leaves the stamp as it is. */
    val notes: Map<String, String> = emptyMap())

class DriveError(val status: Int, message: String) : IOException(message)

/**
 * The Google Drive calls a backup needs. With the drive.file permission the app only ever
 * sees files it made itself, plus any the parent picked for it.
 */
class DriveBackup(
    private val token: String,
    private val base: String = "https://www.googleapis.com",
    private val http: Http = platformHttp(),
) {
    companion object {
        const val NAME = "MiniGroove backup.json"
    }

    /** The newest backup file, or null. */
    fun find(): DriveFile? = all().firstOrNull()

    /** Every backup file this app can see, newest first. There can be more than one. */
    fun all(): List<DriveFile> {
        val query = encodeUrl("name = '$NAME' and trashed = false")
        val reply = call("GET", "/drive/v3/files?q=$query&orderBy=modifiedTime%20desc&fields=files(id,md5Checksum,ownedByMe,writersCanShare,appProperties)&spaces=drive")
        return Json.parseToJsonElement(reply).jsonObject["files"]?.jsonArray.orEmpty().map {
            read(it.jsonObject)
        }
    }

    /** One chosen file. Throws if it has gone, so nothing new is ever made in its place. */
    fun file(id: String): DriveFile {
        val reply = Json.parseToJsonElement(call("GET", "/drive/v3/files/$id?fields=id,name,md5Checksum,ownedByMe,trashed,appProperties")).jsonObject
        if (reply["trashed"]?.jsonPrimitive?.booleanOrNull == true) throw DriveError(404, "That Drive file is in the bin")
        return read(reply)
    }

    /** The email of the Google account this token belongs to. */
    fun account(): String? = Json.parseToJsonElement(call("GET", "/drive/v3/about?fields=user(emailAddress)"))
        .jsonObject["user"]?.jsonObject?.get("emailAddress")?.jsonPrimitive?.content

    /** From now on only the owner can choose who sees the file. */
    fun keepPrivate(id: String) {
        call("PATCH", "/drive/v3/files/$id?fields=id", buildJsonObject { put("writersCanShare", false) }.toString(), "application/json")
    }

    /** Lets one Google account read and change the file, and has Google email them [note]. */
    fun share(id: String, email: String, note: String) {
        val message = encodeUrl(note)
        call("POST", "/drive/v3/files/$id/permissions?sendNotificationEmail=true&emailMessage=$message",
            buildJsonObject { put("type", "user"); put("role", "writer"); put("emailAddress", email) }.toString(),
            "application/json")
    }

    private fun read(file: JsonObject) = DriveFile(file.getValue("id").jsonPrimitive.content,
        file["md5Checksum"]?.jsonPrimitive?.content, file["ownedByMe"]?.jsonPrimitive?.booleanOrNull != false,
        file["name"]?.jsonPrimitive?.content, file["writersCanShare"]?.jsonPrimitive?.booleanOrNull == true,
        (file["appProperties"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.content })

    fun download(id: String): String = call("GET", "/drive/v3/files/$id?alt=media")

    /** Everything [file] holds, its notes included. */
    fun records(file: DriveFile): BackupFile = DriveNotes.with(Backup.read(download(file.id)), file.notes)

    /** Changes only the notes named in [changes]. Null takes one away. */
    fun note(id: String, changes: Map<String, String?>) {
        call("PATCH", "/drive/v3/files/$id?fields=id", buildJsonObject {
            putJsonObject("appProperties") { changes.forEach { (slot, note) -> put(slot, note) } }
        }.toString(), "application/json")
    }

    /** Saves, and returns the new stamp if Google sent one. */
    fun upload(id: String?, text: String): String? {
        val reply = if (id != null) {
            call("PATCH", "/upload/drive/v3/files/$id?uploadType=media&fields=md5Checksum", text, "application/json")
        } else {
            val edge = "minigroove-backup-boundary"
            val body = "--$edge\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n" +
                buildJsonObject { put("name", NAME); put("mimeType", "application/json") } +
                "\r\n--$edge\r\nContent-Type: application/json\r\n\r\n$text\r\n--$edge--"
            call("POST", "/upload/drive/v3/files?uploadType=multipart&fields=md5Checksum", body, "multipart/related; boundary=$edge")
        }
        return runCatching { Json.parseToJsonElement(reply).jsonObject["md5Checksum"]?.jsonPrimitive?.content }.getOrNull()
    }

    private fun call(method: String, path: String, body: String? = null, type: String? = null): String {
        val headers = buildMap {
            put("Authorization", "Bearer $token")
            if (type != null) put("Content-Type", type)
        }
        val reply = http.send(method, base + path, headers, body)
        if (reply.status !in 200..299) throw DriveError(reply.status, "Google Drive said no (error ${reply.status})")
        return reply.body
    }
}
