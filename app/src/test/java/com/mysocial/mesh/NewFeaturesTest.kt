package com.mysocial.mesh

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mysocial.mesh.crypto.CryptoManager
import com.mysocial.mesh.crypto.IdentityBackupManager
import com.mysocial.mesh.data.MeshDatabase
import com.mysocial.mesh.data.MeshRepository
import com.mysocial.mesh.group.GroupManager
import com.mysocial.mesh.model.ContentType
import com.mysocial.mesh.model.PttVoiceBurstPayload
import com.mysocial.mesh.protocol.GossipSyncEngine
import com.mysocial.mesh.ui.radio.WalkieTalkieViewModel
import com.mysocial.mesh.ui.settings.SettingsViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NewFeaturesTest {

    private lateinit var context: Context
    private lateinit var db: MeshDatabase
    private lateinit var crypto: CryptoManager
    private lateinit var syncEngine: GossipSyncEngine
    private lateinit var repo: MeshRepository
    private lateinit var groupManager: GroupManager

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = MeshDatabase.buildInMemory(context)
        crypto = CryptoManager.createInMemory(seed = ByteArray(32) { 42 })
        db.cryptoManager = crypto
        syncEngine = GossipSyncEngine(db, crypto, "Alice", context = context)
        repo = MeshRepository(db, crypto, syncEngine)
        groupManager = repo.groupManager
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun testIdentityBackupExportImportRoundTripAndTamperDefense() {
        val seed = crypto.exportPrivateSeed()
        val exportResult = IdentityBackupManager.exportBackup(
            privateSeed = seed,
            authorId = crypto.authorId,
            displayName = "Alice Offgrid",
            passphrase = "correct-horse-battery"
        )
        assertTrue(exportResult.isSuccess)
        val json = exportResult.getOrThrow()

        val restored = IdentityBackupManager.importBackup(json, "correct-horse-battery").getOrThrow()
        assertArrayEquals(seed, restored.privateSeed)
        assertEquals(crypto.authorId, restored.authorId)
        assertEquals("Alice Offgrid", restored.displayName)

        assertTrue(IdentityBackupManager.importBackup(json, "wrong-passphrase").isFailure)
        assertTrue(IdentityBackupManager.exportBackup(seed, crypto.authorId, "Alice", "123").isFailure)

        val tampered = json.replace("\"ct\":\"", "\"ct\":\"AA")
        assertTrue(IdentityBackupManager.importBackup(tampered, "correct-horse-battery").isFailure)
    }

    @Test
    fun testGroupDeleteRetryAndLeaveGroup() = runBlocking {
        val group = groupManager.createGroup("Relief Team", "Sector 4", "Alice")
        val msg = groupManager.sendGroupMessage(group.groupId, "First check-in", "Alice").getOrThrow()
        assertEquals(1, db.groupDao().getMessagesForGroup(group.groupId).size)

        // Simulate failed state and retry
        db.groupDao().updateMessageStatus(msg.messageId, -1)
        val retried = groupManager.retryGroupMessage(msg.messageId, "Alice").getOrThrow()
        assertEquals(1, retried.status)
        assertEquals("First check-in", retried.plaintextSnippet)
        assertEquals(1, db.groupDao().getMessagesForGroup(group.groupId).size)

        // Delete single message
        groupManager.deleteGroupMessage(retried.messageId)
        assertEquals(0, db.groupDao().getMessagesForGroup(group.groupId).size)

        // Leave & delete group cleans group, members, and messages
        groupManager.sendGroupMessage(group.groupId, "Goodbye", "Alice").getOrThrow()
        groupManager.leaveAndDeleteGroup(group.groupId)
        assertNull(db.groupDao().getGroup(group.groupId))
        assertTrue(db.groupDao().getGroupMembers(group.groupId).isEmpty())
        assertTrue(db.groupDao().getMessagesForGroup(group.groupId).isEmpty())
    }

    @Test
    fun testDeleteSinglePttVoiceBurstAndChannelFiltering() = runBlocking {
        val b1 = PttVoiceBurstPayload(
            burstId = "burst-sos-1",
            senderAuthorId = crypto.authorId,
            senderDisplayName = "Alice",
            channel = "#emergency-sos",
            durationMs = 1200L,
            audioBase64 = "AAAA",
            timestamp = 1000L
        )
        val b2 = PttVoiceBurstPayload(
            burstId = "burst-med-2",
            senderAuthorId = crypto.authorId,
            senderDisplayName = "Alice",
            channel = "#medical-aid",
            durationMs = 1500L,
            audioBase64 = "BBBB",
            timestamp = 2000L
        )
        syncEngine.createAndPublishLocalEntry(ContentType.PTT_VOICE_BURST, b1.toJson()).getOrThrow()
        syncEngine.createAndPublishLocalEntry(ContentType.PTT_VOICE_BURST, b2.toJson()).getOrThrow()

        val initial = repo.observePttVoiceBursts().first()
        assertEquals(2, initial.size)

        assertTrue(repo.deletePttVoiceBurst("burst-sos-1"))
        val remaining = repo.observePttVoiceBursts().first()
        assertEquals(1, remaining.size)
        assertEquals("burst-med-2", remaining.first().burstId)
    }

    @Test
    fun testWalkieTalkieChannelSelectionAndSettingsManualSync() {
        val wtVm = WalkieTalkieViewModel(repo)
        wtVm.setChannel("#medical-aid")
        assertEquals("#medical-aid", wtVm.selectedChannel.value)
        wtVm.setChannelFilter("#medical-aid")
        assertEquals("#medical-aid", wtVm.channelFilter.value)
        wtVm.setChannelFilter(null)
        assertNull(wtVm.channelFilter.value)

        val settingsVm = SettingsViewModel(repo)
        assertNull(settingsVm.lastManualSyncMs.value)
        var synced = false
        settingsVm.triggerManualSync { synced = true }
        assertTrue(synced)
        assertNotNull(settingsVm.lastManualSyncMs.value)
    }
}
