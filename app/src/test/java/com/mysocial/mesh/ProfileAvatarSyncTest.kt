package com.mysocial.mesh

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.mysocial.mesh.crypto.CryptoManager
import com.mysocial.mesh.data.BlobManifestEntity
import com.mysocial.mesh.data.LogProjector
import com.mysocial.mesh.data.MediaProcessor
import com.mysocial.mesh.data.MeshDatabase
import com.mysocial.mesh.data.MeshRepository
import com.mysocial.mesh.model.ContentType
import com.mysocial.mesh.model.LogEntry
import com.mysocial.mesh.model.PostViewEntity
import com.mysocial.mesh.model.ProfilePayload
import com.mysocial.mesh.model.ProfileViewEntity
import com.mysocial.mesh.protocol.GossipSyncEngine
import com.mysocial.mesh.ui.components.AvatarCache
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProfileAvatarSyncTest {

    private lateinit var context: Context
    private lateinit var db: MeshDatabase
    private lateinit var crypto: CryptoManager
    private lateinit var peerCrypto: CryptoManager
    private lateinit var syncEngine: GossipSyncEngine
    private lateinit var repo: MeshRepository

    @Before
    fun setup() {
        AvatarCache.clearForTesting()
        context = ApplicationProvider.getApplicationContext()
        db = MeshDatabase.buildInMemory(context)
        crypto = CryptoManager.createInMemory(seed = ByteArray(32) { 11 })
        peerCrypto = CryptoManager.createInMemory(seed = ByteArray(32) { 22 })
        db.cryptoManager = crypto
        syncEngine = GossipSyncEngine(db, crypto, "Alice", context = context)
        repo = MeshRepository(db, crypto, syncEngine)
    }

    @After
    fun teardown() {
        AvatarCache.clearForTesting()
        db.close()
    }

    private fun makeSignedProfileEntry(
        signer: CryptoManager,
        sequence: Long,
        previousHash: String?,
        timestamp: Long,
        payload: ProfilePayload
    ): LogEntry {
        val json = payload.toJson()
        val sig = signer.signEntry(
            sequence = sequence,
            previousHash = previousHash,
            timestamp = timestamp,
            contentType = ContentType.PROFILE.name,
            contentJson = json
        )
        val entryHash = CryptoManager.computeEntryHash(
            authorId = signer.authorId,
            sequence = sequence,
            previousHash = previousHash,
            timestamp = timestamp,
            contentType = ContentType.PROFILE.name,
            contentJson = json,
            signature = sig
        )
        return LogEntry(
            authorId = signer.authorId,
            sequence = sequence,
            previousHash = previousHash,
            timestamp = timestamp,
            contentType = ContentType.PROFILE,
            contentJson = json,
            signature = sig,
            entryHash = entryHash
        )
    }

    @Test
    fun testProfilePayloadBackwardCompatAndAvatarRoundTrip() {
        val legacyJson = """{"displayName":"Alice","bio":"Hi","avatarSeed":"@alice"}"""
        val legacy = ProfilePayload.fromJson(legacyJson)
        assertEquals("Alice", legacy.displayName)
        assertNull(legacy.avatarBlobHash)
        assertNull(legacy.avatarMicroPreviewBase64)

        val hash = "a".repeat(64)
        val withAvatar = ProfilePayload(
            displayName = "Alice",
            bio = "Offline mesh",
            avatarSeed = "@alice",
            avatarBlobHash = hash,
            avatarMimeType = "image/webp",
            avatarTotalBytes = 12345L,
            avatarChunkCount = 1,
            avatarMicroPreviewBase64 = "UklGRg=="
        )
        val decoded = ProfilePayload.fromJson(withAvatar.toJson())
        assertEquals(hash, decoded.avatarBlobHash)
        assertEquals("image/webp", decoded.avatarMimeType)
        assertEquals(12345L, decoded.avatarTotalBytes)
        assertEquals(1, decoded.avatarChunkCount)
        assertEquals("UklGRg==", decoded.avatarMicroPreviewBase64)
    }

    @Test
    fun testProjectRemoteProfileWithAvatarRegistersManifestAndDiscoversBlob() = runBlocking {
        val discovered = mutableListOf<String>()
        db.onBlobDiscovered = { discovered.add(it) }

        val validHash = "b".repeat(64)
        val entry = makeSignedProfileEntry(
            signer = peerCrypto,
            sequence = 1L,
            previousHash = null,
            timestamp = 1000L,
            payload = ProfilePayload(
                displayName = "Bob",
                bio = "Mesh neighbor",
                avatarSeed = peerCrypto.authorId,
                avatarBlobHash = validHash,
                avatarMimeType = "image/webp",
                avatarTotalBytes = 8192L,
                avatarChunkCount = 1,
                avatarMicroPreviewBase64 = "dGh1bWI="
            )
        )
        LogProjector.project(entry, db)

        val profile = db.profileDao().getProfile(peerCrypto.authorId)
        assertNotNull(profile)
        assertEquals(validHash, profile?.avatarBlobHash)
        assertEquals("dGh1bWI=", profile?.avatarMicroPreviewBase64)

        val manifest = db.blobDao().getManifest(validHash)
        assertNotNull(manifest)
        assertEquals(8192L, manifest?.totalBytes)
        assertEquals(1, manifest?.chunkCount)
        assertFalse(manifest?.isComplete ?: true)
        assertTrue(discovered.contains(validHash))

        // Invalid path-traversal hash must be rejected
        val badEntry = makeSignedProfileEntry(
            signer = peerCrypto,
            sequence = 2L,
            previousHash = entry.entryHash,
            timestamp = 2000L,
            payload = ProfilePayload(
                displayName = "Bob",
                bio = "Bad hash",
                avatarSeed = peerCrypto.authorId,
                avatarBlobHash = "../../etc/passwd",
                avatarMimeType = "image/webp",
                avatarTotalBytes = 100L,
                avatarChunkCount = 1,
                avatarMicroPreviewBase64 = "YmFk"
            )
        )
        LogProjector.project(badEntry, db)
        val afterBad = db.profileDao().getProfile(peerCrypto.authorId)
        assertNull(afterBad?.avatarBlobHash)
        assertNull(afterBad?.avatarMicroPreviewBase64)
    }

    @Test
    fun testAvatarBlobIsProtectedFromExpiredBlobPruning(): Unit = runBlocking {
        val blobsDir = MediaProcessor.getBlobsDirectory(context)
        val avatarHash = "c".repeat(64)
        val avatarFile = File(blobsDir, "$avatarHash.blob")
        avatarFile.writeBytes(ByteArray(2048) { 7 })

        db.blobDao().upsertManifest(
            BlobManifestEntity(
                blobHash = avatarHash,
                totalBytes = 2048L,
                chunkCount = 1,
                mimeType = "image/webp",
                isComplete = true,
                localFilePath = avatarFile.absolutePath
            )
        )
        db.profileDao().upsert(
            ProfileViewEntity(
                authorId = peerCrypto.authorId,
                displayName = "Stranger With Pic",
                bio = "",
                avatarSeed = peerCrypto.authorId,
                updatedAtSeq = 1L,
                avatarBlobHash = avatarHash,
                avatarMicroPreviewBase64 = "dGh1bWI="
            )
        )
        // Add an expired post referencing the same blob hash
        db.postViewDao().upsert(
            PostViewEntity(
                entryHash = "expired_post_hash",
                authorId = peerCrypto.authorId,
                text = "Expired post",
                mediaBlobHash = avatarHash,
                tagsJson = "[]",
                replyToHash = null,
                rootHash = null,
                timestamp = 1000L,
                expiresAt = 2000L
            )
        )
        assertEquals(1, db.profileDao().isAvatarBlob(avatarHash))

        syncEngine.pruneExpiredPostsAndBlobs()
        assertTrue("Avatar blob must not be evicted by expired post pruning", avatarFile.exists())
        assertNotNull("Avatar manifest must remain after pruning", db.blobDao().getManifest(avatarHash))

        avatarFile.delete()
    }

    @Test
    fun testUpdateProfilePreservesAvatarAndRemoveProfilePhotoClearsIt() = runBlocking {
        val avatarHash = "d".repeat(64)
        db.blobDao().upsertManifest(
            BlobManifestEntity(
                blobHash = avatarHash,
                totalBytes = 4096L,
                chunkCount = 1,
                mimeType = "image/webp",
                isComplete = true,
                localFilePath = "/tmp/$avatarHash.blob"
            )
        )

        repo.updateProfile(
            displayName = "Alice",
            bio = "Initial bio",
            avatarSeed = crypto.authorId,
            avatarBlobHash = avatarHash,
            avatarMimeType = "image/webp",
            avatarTotalBytes = 4096L,
            avatarChunkCount = 1,
            avatarMicroPreviewBase64 = "cHJldmlldw==",
            updateAvatar = true
        ).getOrThrow()

        // Edit display name & bio without touching avatar
        val editedEntry = repo.updateProfile(
            displayName = "Alice Updated",
            bio = "New bio",
            avatarSeed = crypto.authorId
        ).getOrThrow()

        val editedPayload = ProfilePayload.fromJson(editedEntry.contentJson)
        assertEquals("Alice Updated", editedPayload.displayName)
        assertEquals(avatarHash, editedPayload.avatarBlobHash)
        assertEquals("image/webp", editedPayload.avatarMimeType)
        assertEquals(4096L, editedPayload.avatarTotalBytes)
        assertEquals(1, editedPayload.avatarChunkCount)
        assertEquals("cHJldmlldw==", editedPayload.avatarMicroPreviewBase64)

        val storedAfterEdit = db.profileDao().getProfile(crypto.authorId)
        assertEquals(avatarHash, storedAfterEdit?.avatarBlobHash)

        // Remove photo explicitly
        val removedEntry = repo.removeProfilePhoto().getOrThrow()
        val removedPayload = ProfilePayload.fromJson(removedEntry.contentJson)
        assertEquals("Alice Updated", removedPayload.displayName)
        assertEquals("New bio", removedPayload.bio)
        assertNull(removedPayload.avatarBlobHash)
        assertNull(removedPayload.avatarMicroPreviewBase64)

        val storedAfterRemove = db.profileDao().getProfile(crypto.authorId)
        assertNull(storedAfterRemove?.avatarBlobHash)
        assertNull(storedAfterRemove?.avatarMicroPreviewBase64)
    }

    @Test
    fun testUpsertFriendProfilePreservesExistingAvatar() = runBlocking {
        val avatarHash = "e".repeat(64)
        db.profileDao().upsert(
            ProfileViewEntity(
                authorId = peerCrypto.authorId,
                displayName = "Old Name",
                bio = "Hello",
                avatarSeed = peerCrypto.authorId,
                updatedAtSeq = 3L,
                isVerifiedInPerson = true,
                avatarBlobHash = avatarHash,
                avatarMicroPreviewBase64 = "ZnJpZW5k"
            )
        )

        repo.upsertFriendProfile(peerCrypto.authorId, "Bob Verified")
        val updated = db.profileDao().getProfile(peerCrypto.authorId)
        assertNotNull(updated)
        assertEquals("Bob Verified", updated?.displayName)
        assertEquals(avatarHash, updated?.avatarBlobHash)
        assertEquals("ZnJpZW5k", updated?.avatarMicroPreviewBase64)
    }

    @Test
    fun testAvatarCacheUpdatesAndClearsRemovedProfiles() {
        val hash = "f".repeat(64)
        AvatarCache.updateProfiles(
            listOf(
                ProfileViewEntity(
                    authorId = "@alice",
                    displayName = "Alice",
                    bio = "",
                    avatarSeed = "seed-alice",
                    updatedAtSeq = 1L,
                    avatarBlobHash = hash,
                    avatarMicroPreviewBase64 = "YWxpY2U="
                )
            )
        )
        assertEquals(hash, AvatarCache.avatars.value["@alice"]?.blobHash)
        assertEquals(hash, AvatarCache.avatars.value["seed-alice"]?.blobHash)

        AvatarCache.updateProfiles(
            listOf(
                ProfileViewEntity(
                    authorId = "@alice",
                    displayName = "Alice",
                    bio = "",
                    avatarSeed = "seed-alice",
                    updatedAtSeq = 2L,
                    avatarBlobHash = null,
                    avatarMicroPreviewBase64 = null
                )
            )
        )
        assertNull(AvatarCache.avatars.value["@alice"])
        assertNull(AvatarCache.avatars.value["seed-alice"])
    }

    @Test
    fun testProcessAvatarBytesCreatesBlobAndMicroPreview(): Unit = runBlocking {
        val bmp = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.BLUE)
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        bmp.recycle()

        val processed = MediaProcessor.processAvatarBytes(context, bos.toByteArray())
        assertTrue(MediaProcessor.isValidBlobHash(processed.blobHash))
        assertEquals("image/webp", processed.mimeType)
        assertTrue(processed.localFile.exists())
        processed.localFile.delete()
    }
}
