package com.example.offline_first.sync

import com.example.offline_first.data.local.ReportDao
import com.example.offline_first.data.model.Report
import com.example.offline_first.data.model.SyncStatus
import dev.gitlive.firebase.Firebase
import dev.gitlive.firebase.auth.auth
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SyncManager(
    private val dao: ReportDao,
    private val photoUploader: PhotoUploader,
    private val remote: RemoteReportStore = FirestoreReportStore(),
    // whose reports the pull half mirrors; null (not signed in to Firebase, e.g. an offline-only
    // login, or Firebase absent under test) skips the pull, since the rules would refuse the read
    private val currentOwner: () -> String? = { runCatching { Firebase.auth.currentUser?.email }.getOrNull() }
) {

    // the home screen, the detail screen and a manual sync can all fire at once; without this two
    // passes could both see a remote-only report as missing locally and insert it twice
    private val mutex = Mutex()

    /** Returns the number of reports successfully uploaded. */
    suspend fun sync(): Int = mutex.withLock {
        // PENDING *and* FAILED: a report the server refused is still ours to retry, it is only
        // labelled differently while it waits
        val pending = dao.getUnsynced()
        val owner = currentOwner()
        println("SyncManager.sync: pending=${pending.size}, authedAs=${owner ?: "null (not signed in)"}")
        val uploaded = uploadPending(pending)
        deleteRemotePending()
        if (owner != null) pullRemoteChanges(owner)
        uploaded
    }

    suspend fun syncDeletes() = mutex.withLock {
        deleteRemotePending()
    }

    private suspend fun uploadPending(pending: List<Report>): Int {
        var count = 0
        for (report in pending) {
            // tracks the newest version of the row, so a failure is recorded on the copy that
            // already carries the photo URL rather than overwriting it with the stale one
            var current = report
            try {
                val documentId = current.remoteId ?: current.localId

                // Last write wins. Only a report that has been on the server before (remoteId set)
                // can have been edited there; a brand-new one skips the extra round trip. On a tie
                // the local copy wins, which is harmless: both sides hold the same edit time.
                if (current.remoteId != null) {
                    val serverCopy = remote.get(documentId)
                    if (serverCopy != null && serverCopy.updatedAt > current.updatedAt) {
                        dao.update(current.mirroring(serverCopy, documentId))
                        println("SyncManager: conflict on ${current.localId}, server copy is newer -> kept server")
                        continue
                    }
                }

                // Upload photo to Firebase Storage if not yet uploaded
                val photoPath = current.photoPath
                if (photoPath != null && current.remotePhotoUrl == null) {
                    val url = photoUploader.uploadPhoto(current.localId, photoPath)
                    if (url != null) {
                        current = current.copy(remotePhotoUrl = url)
                        dao.update(current)
                    }
                }

                println("SyncManager: uploading ${current.localId} owner='${current.owner}'")
                val storedId = remote.upsert(documentId, current.toRemote())
                // The text is on the server, but a photo that did not make it means the report is
                // not done: it stays PENDING so the next sync retries the photo and re-upserts the
                // same document. Marking it SYNCED here would show a green badge for a report
                // whose photo never left the device, and getUnsynced() would never look at it again.
                val photoStillOwed = current.photoPath != null && current.remotePhotoUrl == null
                // updatedAt is deliberately NOT touched here: it records when the *user* last
                // edited the report, and last-write-wins compares exactly that. Stamping the sync
                // time over it would make a report look edited at the moment it was uploaded.
                dao.update(
                    current.copy(
                        remoteId = storedId,
                        syncStatus = if (photoStillOwed) SyncStatus.PENDING else SyncStatus.SYNCED
                    )
                )
                if (photoStillOwed) {
                    println("SyncManager: uploaded ${current.localId} without its photo, kept PENDING")
                    continue
                }
                println("SyncManager: uploaded ${current.localId} OK")
                count++
            } catch (e: Exception) {
                val status = statusAfterFailure(e)
                // Only the status changes: no remoteId is invented and updatedAt is left alone, so
                // a failed attempt never makes the row look newer than the content actually is.
                if (current.syncStatus != status) {
                    dao.update(current.copy(syncStatus = status))
                }
                println(
                    "SyncManager: upload failed for ${current.localId} -> $status: " +
                        "${e::class.simpleName}: ${e.message}"
                )
            }
        }
        return count
    }

    /**
     * Brings changes made *on the server* down to the device, so the local table mirrors it.
     *
     * Runs after the upload pass, so anything the user changed locally is already on the server or
     * has just lost a last-write-wins comparison. Only `SYNCED` rows are touched here: a row still
     * `PENDING`/`FAILED` carries an edit that has not reached the server yet and is resolved by
     * [uploadPending] next time, and a `DELETED_PENDING` row is on its way out.
     */
    private suspend fun pullRemoteChanges(owner: String) {
        val serverDocs = try {
            remote.listByOwner(owner)
        } catch (e: Exception) {
            // nothing local is changed on a failed read — above all, nothing is deleted because
            // it merely looked missing from a list that never arrived
            println("SyncManager: pull failed: ${e::class.simpleName}: ${e.message}")
            return
        }

        for ((documentId, serverCopy) in serverDocs) {
            val local = dao.getByLocalId(serverCopy.localId)
            when {
                // created elsewhere (another device, or the console) — take it as it is
                local == null -> dao.insert(serverCopy.toLocal(documentId))

                local.syncStatus == SyncStatus.SYNCED && serverCopy.updatedAt > local.updatedAt ->
                    dao.update(local.mirroring(serverCopy, documentId))
            }
        }

        // a synced report whose document is gone was deleted elsewhere; mirror the deletion
        val serverIds = serverDocs.keys
        for (local in dao.getByOwner(owner)) {
            val documentId = local.remoteId ?: continue
            if (local.syncStatus == SyncStatus.SYNCED && documentId !in serverIds) {
                dao.delete(local)
            }
        }
    }

    /**
     * Turns the exception an upload died of into the status the user should see.
     *
     * Only "we never reached the server" keeps a report `PENDING`. Everything else — a refused
     * write, or an error this layer did not anticipate — becomes `FAILED`, because the device is
     * online and simply waiting will not fix it. Either way the report stays in the queue and the
     * next sync tries again; the status is what tells the two situations apart on screen.
     */
    private fun statusAfterFailure(error: Exception): SyncStatus = when (error) {
        is NetworkUnavailableException -> SyncStatus.PENDING
        else -> SyncStatus.FAILED
    }

    private suspend fun deleteRemotePending() {
        for (report in dao.getDeletedPending()) {
            try {
                val docId = report.remoteId ?: report.localId
                remote.delete(docId)
                if (report.remotePhotoUrl != null) {
                    photoUploader.deletePhoto(report.localId)
                }
                dao.delete(report)
            } catch (e: Exception) {
                println("SyncManager: delete FAILED for ${report.localId}: ${e::class.simpleName}: ${e.message}")
            }
        }
    }
}

/**
 * This row overwritten with the server's version — the losing side of last-write-wins. The local
 * photo file is kept only if the server still points at the same uploaded photo; if the photo
 * changed remotely, the old local file no longer shows what the report says.
 */
private fun Report.mirroring(serverCopy: RemoteReport, documentId: String) = copy(
    remoteId = documentId,
    title = serverCopy.title,
    description = serverCopy.description,
    category = serverCopy.category,
    location = serverCopy.location,
    photoPath = if (serverCopy.remotePhotoUrl == remotePhotoUrl) photoPath else null,
    remotePhotoUrl = serverCopy.remotePhotoUrl,
    createdAt = serverCopy.createdAt,
    updatedAt = serverCopy.updatedAt,
    syncStatus = SyncStatus.SYNCED
)

/** A report that exists only on the server, as a new local row. No local photo file exists for it. */
private fun RemoteReport.toLocal(documentId: String) = Report(
    localId = localId,
    remoteId = documentId,
    title = title,
    description = description,
    category = category,
    location = location,
    photoPath = null,
    remotePhotoUrl = remotePhotoUrl,
    owner = owner,
    createdAt = createdAt,
    updatedAt = updatedAt,
    syncStatus = SyncStatus.SYNCED
)
