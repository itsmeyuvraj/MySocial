package com.mysocial.mesh

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.mysocial.mesh.crypto.CryptoManager
import com.mysocial.mesh.data.BlobChunkEntity
import com.mysocial.mesh.data.BlobManifestEntity
import com.mysocial.mesh.data.MediaProcessor
import com.mysocial.mesh.data.MeshDatabase
import com.mysocial.mesh.model.ContentType
import com.mysocial.mesh.model.MediaAttachment
import com.mysocial.mesh.model.PostPayload
import com.mysocial.mesh.protocol.BlobBitfieldHelper
import com.mysocial.mesh.protocol.GossipMessage
import com.mysocial.mesh.protocol.GossipSyncEngine
import com.mysocial.mesh.protocol.MemoryPeerConnection
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class BlobTransferEngineTest {

    private lateinit var context: Context
    private lateinit var dbA: MeshDatabase
    private lateinit var dbB: MeshDatabase

    private lateinit var cryptoA: CryptoManager
    private lateinit var cryptoB: CryptoManager

    private lateinit var engineA: GossipSyncEngine
    private lateinit var engineB: GossipSyncEngine

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        dbA = MeshDatabase.buildInMemory(context)
        dbB = MeshDatabase.buildInMemory(context)

        cryptoA = CryptoManager.createInMemory(seed = ByteArray(32) { 10 })
        cryptoB = CryptoManager.createInMemory(seed = ByteArray(32) { 20 })

        engineA = GossipSyncEngine(
            db = dbA,
            cryptoManager = cryptoA,
            myDisplayName = "NodeA",
            openMeshMode = true,
            context = context
        )

        engineB = GossipSyncEngine(
            db = dbB,
            cryptoManager = cryptoB,
            myDisplayName = "NodeB",
            openMeshMode = true,
            context = context
        )
    }

    @After
    fun tearDown() {
        dbA.close()
        dbB.close()
    }

    @Test
    fun testMediaProcessorImageCompressionAndMicroPreview() = runBlocking {
        // Create an uncompressed 1600x1200 test bitmap
        val testBitmap = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888)
        val bos = ByteArrayOutputStream()
        testBitmap.compress(Bitmap.CompressFormat.PNG, 100, bos)
        val rawBytes = bos.toByteArray()

        val processed = MediaProcessor.processImageBytes(context, rawBytes)

        assertNotNull(processed)
        assertNotNull(processed.blobHash)
        assertEquals(64, processed.blobHash.length) // SHA-256 hex string
        assertTrue(processed.totalBytes > 0)
        assertTrue(processed.chunkCount >= 1)

        // Verify micro-preview is valid and small (~200 bytes)
        assertTrue(processed.microPreviewBase64.isNotBlank())
        val decodedThumb = MediaProcessor.decodeMicroPreview(processed.microPreviewBase64)
        assertNotNull(decodedThumb)
        assertEquals(24, decodedThumb!!.width)
        assertEquals(24, decodedThumb.height)

        // Verify local blob file was written and can be read in 16 KB chunks
        assertTrue(processed.localFile.exists())
        assertEquals(processed.totalBytes, processed.localFile.length())

        val firstChunk = MediaProcessor.readChunkFromFile(processed.localFile, 0)
        assertNotNull(firstChunk)
        assertTrue(firstChunk!!.size <= MediaProcessor.CHUNK_SIZE)
    }

    @Test
    fun testBlobBitfieldHelperEncodingAndDecoding() {
        val totalChunks = 20
        val missing = listOf(0, 1, 4, 7, 12, 19)

        val bitfield = BlobBitfieldHelper.encodeMissingIndices(missing, totalChunks)
        assertNotNull(bitfield)
        assertTrue(bitfield.isNotBlank())

        val decoded = BlobBitfieldHelper.decodeMissingIndices(bitfield, totalChunks)
        assertEquals(missing, decoded)
    }

    @Test
    fun testBlobDaoManifestAndChunkStorage() = runBlocking {
        val blobHash = "abc1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef"
        val manifest = BlobManifestEntity(
            blobHash = blobHash,
            totalBytes = 32768,
            chunkCount = 2,
            mimeType = "image/webp",
            isComplete = false
        )

        dbA.blobDao().upsertManifest(manifest)

        val retrieved = dbA.blobDao().getManifest(blobHash)
        assertNotNull(retrieved)
        assertFalse(retrieved!!.isComplete)
        assertEquals(2, retrieved.chunkCount)

        // Insert chunk 0
        val chunk0 = BlobChunkEntity(blobHash, 0, ByteArray(16384) { 1 })
        dbA.blobDao().upsertChunk(chunk0)

        assertEquals(1, dbA.blobDao().getReceivedChunksCount(blobHash))
        assertEquals(listOf(0), dbA.blobDao().getReceivedChunkIndices(blobHash))

        // Insert chunk 1
        val chunk1 = BlobChunkEntity(blobHash, 1, ByteArray(16384) { 2 })
        dbA.blobDao().upsertChunk(chunk1)

        assertEquals(2, dbA.blobDao().getReceivedChunksCount(blobHash))
        assertEquals(listOf(0, 1), dbA.blobDao().getReceivedChunkIndices(blobHash))

        // Mark complete
        dbA.blobDao().markComplete(blobHash, "/path/to/blob")
        val completed = dbA.blobDao().getManifest(blobHash)
        assertTrue(completed!!.isComplete)
        assertEquals("/path/to/blob", completed.localFilePath)
    }

    @Test
    fun testPriorityMultiplexingTextSyncThenBlobTransfer() = runBlocking {
        // 1. Node A publishes a post with media
        val testBitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val bos = ByteArrayOutputStream()
        testBitmap.compress(Bitmap.CompressFormat.PNG, 100, bos)
        val rawBytes = bos.toByteArray()
        val processed = MediaProcessor.processImageBytes(context, rawBytes)

        // Register Node A as completed holder of this blob
        dbA.blobDao().upsertManifest(
            BlobManifestEntity(
                blobHash = processed.blobHash,
                totalBytes = processed.totalBytes,
                chunkCount = processed.chunkCount,
                mimeType = processed.mimeType,
                isComplete = true,
                localFilePath = processed.localFile.absolutePath
            )
        )

        val media = MediaAttachment(
            blobHash = processed.blobHash,
            mimeType = processed.mimeType,
            totalBytes = processed.totalBytes,
            chunkCount = processed.chunkCount,
            microPreviewBase64 = processed.microPreviewBase64
        )
        val payload = PostPayload(text = "Check out this photo!", media = media).toJson()
        val entry = engineA.createAndPublishLocalEntry(ContentType.POST, payload).getOrThrow()
        assertNotNull(entry)

        // 2. Perform Gossip Sync between Node A and Node B
        val (connA, connB) = MemoryPeerConnection.createPaired(
            peerAId = cryptoA.authorId,
            peerAName = "NodeA",
            peerBId = cryptoB.authorId,
            peerBName = "NodeB"
        )

        val jobA = async { engineA.syncWithPeer(connA) }
        val jobB = async { engineB.syncWithPeer(connB) }

        val resA = jobA.await()
        val resB = jobB.await()

        assertTrue(resA.isSuccess)
        assertTrue(resB.isSuccess)

        // 3. Verify Node B received the post in Priority 0
        val nodeBPosts = dbB.postViewDao().getTotalPostsCount()
        assertEquals(1, nodeBPosts)

        val postInB = dbB.postViewDao().getPost(entry.entryHash)
        assertNotNull(postInB)
        assertEquals(processed.blobHash, postInB!!.mediaBlobHash)
        assertEquals(processed.microPreviewBase64, postInB.microPreviewBase64)

        // 4. Verify Node B automatically transferred the blob in Priority 1 and verified SHA-256
        val manifestInB = dbB.blobDao().getManifest(processed.blobHash)
        assertNotNull(manifestInB)
        assertTrue(manifestInB!!.isComplete)
        assertNotNull(manifestInB.localFilePath)

        val receivedFile = File(manifestInB.localFilePath!!)
        assertTrue(receivedFile.exists())
        assertEquals(processed.totalBytes, receivedFile.length())
    }

    @Test
    fun testBlobHashValidationAndPathTraversalDefense() {
        // Valid 64-char sha256 hex
        val validSha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        assertTrue(MediaProcessor.isValidBlobHash(validSha256))

        // Valid 32-char hex
        val valid32Hex = "0123456789abcdef0123456789abcdef"
        assertTrue(MediaProcessor.isValidBlobHash(valid32Hex))

        // Invalid: path traversal characters
        assertFalse(MediaProcessor.isValidBlobHash("../../databases/mesh.db"))
        assertFalse(MediaProcessor.isValidBlobHash("../secret.txt"))
        assertFalse(MediaProcessor.isValidBlobHash("/etc/passwd"))
        assertFalse(MediaProcessor.isValidBlobHash("abc/def"))
        assertFalse(MediaProcessor.isValidBlobHash("abc\\def"))
        assertFalse(MediaProcessor.isValidBlobHash(""))
        assertFalse(MediaProcessor.isValidBlobHash(null))
        assertFalse(MediaProcessor.isValidBlobHash("not_hex_chars_!!!"))

        // Verify getBlobFile rejects path traversal attempts
        var securityExceptionThrown = false
        try {
            MediaProcessor.getBlobFile(context, "../../malicious.blob")
        } catch (e: IllegalArgumentException) {
            securityExceptionThrown = true
        } catch (e: SecurityException) {
            securityExceptionThrown = true
        }
        assertTrue("Expected exception for path traversal blobHash", securityExceptionThrown)

        // Verify getBlobFile succeeds for valid hex hash
        val blobFile = MediaProcessor.getBlobFile(context, validSha256)
        assertNotNull(blobFile)
        assertTrue(blobFile.name.endsWith(".blob"))
    }

    @Test
    fun testPeerIdentifiedListenerAddAndRemove() {
        var callCount = 0
        val listener: (String, String, String) -> Unit = { _, _, _ ->
            callCount++
        }

        engineA.addPeerIdentifiedListener(listener)
        engineA.notifyPeerIdentified("conn1", "author1", "Alice")
        assertEquals(1, callCount)

        engineA.removePeerIdentifiedListener(listener)
        engineA.notifyPeerIdentified("conn2", "author2", "Bob")
        assertEquals("Listener should not be invoked after removal", 1, callCount)
    }

    @Test
    fun testUnsolicitedAndCorruptBlobChunksHandledSafely() = runBlocking {
        // 1. Unsolicited chunk with no manifest must be ignored
        val fakeHash = "1111111111111111111111111111111111111111111111111111111111111111"
        val (connA, connB) = MemoryPeerConnection.createPaired(
            peerAId = cryptoA.authorId,
            peerAName = "NodeA",
            peerBId = cryptoB.authorId,
            peerBName = "NodeB"
        )
        val unsolicitedChunk = GossipMessage.BlobChunk(
            blobHash = fakeHash,
            chunkIndex = 0,
            totalChunks = 1,
            bytesBase64 = android.util.Base64.encodeToString(byteArrayOf(1, 2, 3), android.util.Base64.NO_WRAP)
        )
        connA.send(unsolicitedChunk)
        connA.close()
        engineB.syncBlobsWithPeer(connB)
        assertEquals("Unsolicited blob chunk without manifest must not be stored", 0, dbB.blobDao().getReceivedChunksCount(fakeHash))

        // 2. Corrupt chunk for an active manifest must be cleared on SHA-256 mismatch so retry is possible
        val expectedHash = "2222222222222222222222222222222222222222222222222222222222222222"
        dbB.blobDao().upsertManifest(
            BlobManifestEntity(
                blobHash = expectedHash,
                totalBytes = 3,
                chunkCount = 1,
                mimeType = "image/webp",
                isComplete = false
            )
        )
        val (connA2, connB2) = MemoryPeerConnection.createPaired(
            peerAId = cryptoA.authorId,
            peerAName = "NodeA",
            peerBId = cryptoB.authorId,
            peerBName = "NodeB"
        )
        connA2.send(
            GossipMessage.BlobChunk(
                blobHash = expectedHash,
                chunkIndex = 0,
                totalChunks = 1,
                bytesBase64 = android.util.Base64.encodeToString(byteArrayOf(9, 9, 9), android.util.Base64.NO_WRAP)
            )
        )
        connA2.close()
        engineB.syncBlobsWithPeer(connB2)
        assertFalse("Corrupt blob must remain incomplete", dbB.blobDao().getManifest(expectedHash)?.isComplete == true)
        assertEquals("Corrupt chunks must be cleared so subsequent syncs retry", 0, dbB.blobDao().getReceivedChunksCount(expectedHash))
    }
}
