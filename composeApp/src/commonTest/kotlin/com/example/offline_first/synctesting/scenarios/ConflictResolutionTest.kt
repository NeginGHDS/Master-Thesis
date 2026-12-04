package com.example.offline_first.synctesting.scenarios

import com.example.offline_first.data.model.Report
import com.example.offline_first.data.model.SyncStatus
import com.example.offline_first.sync.toRemote
import com.example.offline_first.synctesting.fakes.NetworkCondition
import com.example.offline_first.synctesting.support.SyncTestHarness
import com.example.offline_first.synctesting.support.TestReports
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * **Conflict test: the same report edited locally and remotely.** Resolution is last-write-wins on
 * `updatedAt`, and whichever side wins, the device and the server must end up holding the same
 * version — the loser is overwritten, never merged.
 *
 * "Remotely" is played by [com.example.offline_first.synctesting.fakes.SimulatedRemoteReportStore.editRemotely],
 * standing in for a second device or an edit in the Firebase console.
 */
class ConflictResolutionTest {

    private val minute = 60_000L

    /** One report, uploaded once, so both sides start from the same SYNCED version. */
    private suspend fun syncedReport(harness: SyncTestHarness): Report {
        val created = harness.enqueuePending(count = 1).single()
        harness.syncManager.sync()
        val synced = assertNotNull(harness.dao.getById(created.id))
        assertEquals(SyncStatus.SYNCED, synced.syncStatus)
        return synced
    }

    /** What the user saving the edit screen does: new content, new edit time, back to PENDING. */
    private suspend fun SyncTestHarness.editLocally(report: Report, title: String, at: Long) {
        dao.update(report.copy(title = title, updatedAt = at, syncStatus = SyncStatus.PENDING))
    }

    private fun SyncTestHarness.editOnServer(report: Report, title: String, at: Long) {
        remote.editRemotely(report.remoteId!!, report.toRemote().copy(title = title, updatedAt = at))
    }

    @Test
    fun localEditNewerThanRemoteEditWins() = runTest {
        val harness = SyncTestHarness(signedInAs = TestReports.OWNER)
        val report = syncedReport(harness)

        harness.editOnServer(report, "Edited on server", at = report.updatedAt + 1 * minute)
        harness.editLocally(report, "Edited on phone", at = report.updatedAt + 2 * minute)
        harness.syncManager.sync()

        val local = assertNotNull(harness.dao.getById(report.id))
        assertEquals("Edited on phone", local.title)
        assertEquals(SyncStatus.SYNCED, local.syncStatus)
        assertEquals("Edited on phone", harness.remote.documents.getValue(report.remoteId!!).title)
    }

    @Test
    fun remoteEditNewerThanLocalEditWins() = runTest {
        val harness = SyncTestHarness(signedInAs = TestReports.OWNER)
        val report = syncedReport(harness)

        harness.editLocally(report, "Edited on phone", at = report.updatedAt + 1 * minute)
        harness.editOnServer(report, "Edited on server", at = report.updatedAt + 2 * minute)
        val uploadsBefore = harness.remote.upsertAttempts
        harness.syncManager.sync()

        val local = assertNotNull(harness.dao.getById(report.id))
        assertEquals("Edited on server", local.title, "the older local edit must be replaced")
        assertEquals(report.updatedAt + 2 * minute, local.updatedAt)
        assertEquals(SyncStatus.SYNCED, local.syncStatus)
        assertEquals("Edited on server", harness.remote.documents.getValue(report.remoteId!!).title)
        assertEquals(uploadsBefore, harness.remote.upsertAttempts, "the losing edit must not be uploaded")
    }

    @Test
    fun remoteEditToASyncedReportIsPulledDown() = runTest {
        val harness = SyncTestHarness(signedInAs = TestReports.OWNER)
        val report = syncedReport(harness)

        harness.editOnServer(report, "Edited on server", at = report.updatedAt + 1 * minute)
        harness.syncManager.sync()

        val local = assertNotNull(harness.dao.getById(report.id))
        assertEquals("Edited on server", local.title)
        assertEquals(SyncStatus.SYNCED, local.syncStatus)
    }

    @Test
    fun reportCreatedOnAnotherDeviceAppearsLocally() = runTest {
        val harness = SyncTestHarness(signedInAs = TestReports.OWNER)
        val elsewhere = TestReports.pending(index = 42)
        harness.remote.editRemotely(elsewhere.localId, elsewhere.toRemote())

        harness.syncManager.sync()

        val local = assertNotNull(harness.dao.getByLocalId(elsewhere.localId))
        assertEquals(elsewhere.title, local.title)
        assertEquals(SyncStatus.SYNCED, local.syncStatus)
        assertEquals(1, harness.localRowCount())
    }

    @Test
    fun reportDeletedOnServerIsRemovedLocally() = runTest {
        val harness = SyncTestHarness(signedInAs = TestReports.OWNER)
        val report = syncedReport(harness)

        harness.remote.deleteRemotely(report.remoteId!!)
        harness.syncManager.sync()

        assertNull(harness.dao.getById(report.id))
    }

    @Test
    fun anUnsentLocalEditSurvivesTheServerDeletingTheReport() = runTest {
        // the user's edit is newer than anything the server knows about, so it is re-uploaded
        // rather than thrown away with the remote deletion
        val harness = SyncTestHarness(signedInAs = TestReports.OWNER)
        val report = syncedReport(harness)

        harness.remote.deleteRemotely(report.remoteId!!)
        harness.editLocally(report, "Edited on phone", at = report.updatedAt + 1 * minute)
        harness.syncManager.sync()

        assertEquals(SyncStatus.SYNCED, assertNotNull(harness.dao.getById(report.id)).syncStatus)
        assertEquals("Edited on phone", harness.remote.documents.getValue(report.remoteId!!).title)
    }

    @Test
    fun aFailedPullChangesNothingLocally() = runTest {
        val harness = SyncTestHarness(signedInAs = TestReports.OWNER)
        val report = syncedReport(harness)

        harness.remote.deleteRemotely(report.remoteId!!)
        harness.network = NetworkCondition.AirplaneMode()
        harness.syncManager.sync()

        // the list never arrived, so the report must not be treated as deleted elsewhere
        assertEquals(SyncStatus.SYNCED, assertNotNull(harness.dao.getById(report.id)).syncStatus)
    }

    @Test
    fun conflictCheckFailingOfflineKeepsTheEditQueued() = runTest {
        val harness = SyncTestHarness(signedInAs = TestReports.OWNER)
        val report = syncedReport(harness)

        harness.editLocally(report, "Edited on phone", at = report.updatedAt + 1 * minute)
        harness.network = NetworkCondition.AirplaneMode()
        harness.syncManager.sync()

        val local = assertNotNull(harness.dao.getById(report.id))
        assertEquals("Edited on phone", local.title)
        assertEquals(SyncStatus.PENDING, local.syncStatus)
    }
}
