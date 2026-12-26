package com.mysocial.mesh

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mysocial.mesh.crypto.CryptoManager
import com.mysocial.mesh.data.LogProjector
import com.mysocial.mesh.data.MeshDatabase
import com.mysocial.mesh.data.MeshRepository
import com.mysocial.mesh.model.ContentType
import com.mysocial.mesh.model.LogEntry
import com.mysocial.mesh.model.PostDeletePayload
import com.mysocial.mesh.model.PostEditPayload
import com.mysocial.mesh.model.ReactionPayload
import com.mysocial.mesh.protocol.GossipSyncEngine
import kotlinx.coroutines.flow.first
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LikeUnlikeAndCommentEditDeleteTest {

    private lateinit var context: Context
    private lateinit var db: MeshDatabase
    private lateinit var crypto: CryptoManager
    private lateinit var otherCrypto: CryptoManager
    private lateinit var syncEngine: GossipSyncEngine
    private lateinit var repo: MeshRepository

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = MeshDatabase.buildInMemory(context)
        crypto = CryptoManager.createInMemory(seed = ByteArray(32) { 31 })
        otherCrypto = CryptoManager.createInMemory(seed = ByteArray(32) { 62 })
        db.cryptoManager = crypto
        syncEngine = GossipSyncEngine(db, crypto, "Alice", context = context)
        repo = MeshRepository(db, crypto, syncEngine)
    }

    @After
    fun teardown() {
        db.close()
    }

    private fun signEntry(
        signer: CryptoManager,
        seq: Long,
        prevHash: String?,
        timestamp: Long,
        contentType: ContentType,
        contentJson: String
    ): LogEntry {
        val sig = signer.signEntry(seq, prevHash, timestamp, contentType.name, contentJson)
        val hash = CryptoManager.computeEntryHash(
            authorId = signer.authorId,
            sequence = seq,
            previousHash = prevHash,
            timestamp = timestamp,
            contentType = contentType.name,
            contentJson = contentJson,
            signature = sig
        )
        return LogEntry(
            authorId = signer.authorId,
            sequence = seq,
            previousHash = prevHash,
            timestamp = timestamp,
            contentType = contentType,
            contentJson = contentJson,
            signature = sig,
            entryHash = hash
        )
    }

    @Test
    fun testReactionPayloadBackwardCompatAndActiveFlag() {
        val legacy = ReactionPayload.fromJson("""{"targetHash":"abc","emoji":"❤️"}""")
        assertTrue(legacy.active)

        val unlike = ReactionPayload(targetHash = "abc", emoji = "❤️", active = false)
        val decoded = ReactionPayload.fromJson(unlike.toJson())
        assertFalse(decoded.active)
    }

    @Test
    fun testLikeUnlikeRelikePostTogglesCountAndLikedSet(): Unit = runBlocking {
        val postEntry = repo.createPost("Hello mesh!", isPublic = true).getOrThrow()
        val postHash = postEntry.entryHash

        // Like
        repo.reactToPost(postHash).getOrThrow()
        assertEquals(1, db.postViewDao().getPost(postHash)?.likeCount)
        assertTrue(postHash in repo.observeUserLikedPostHashes(crypto.authorId).first())

        // Unlike
        repo.reactToPost(postHash).getOrThrow()
        assertEquals(0, db.postViewDao().getPost(postHash)?.likeCount)
        assertFalse(postHash in repo.observeUserLikedPostHashes(crypto.authorId).first())

        // Re-like
        repo.reactToPost(postHash).getOrThrow()
        assertEquals(1, db.postViewDao().getPost(postHash)?.likeCount)
        assertTrue(postHash in repo.observeUserLikedPostHashes(crypto.authorId).first())
    }

    @Test
    fun testUnlikeWithoutExistingLikeDoesNotUnderflow(): Unit = runBlocking {
        val postEntry = repo.createPost("No likes yet", isPublic = true).getOrThrow()
        val postHash = postEntry.entryHash

        val bogusUnlike = signEntry(
            signer = otherCrypto,
            seq = 1L,
            prevHash = null,
            timestamp = 1000L,
            contentType = ContentType.REACTION,
            contentJson = ReactionPayload(targetHash = postHash, emoji = "❤️", active = false).toJson()
        )
        LogProjector.project(bogusUnlike, db)
        assertEquals(0, db.postViewDao().getPost(postHash)?.likeCount)
    }

    @Test
    fun testEditAndDeleteOwnCommentUpdatesTextAndDecrementsReplyCount(): Unit = runBlocking {
        val postEntry = repo.createPost("Parent post", isPublic = true).getOrThrow()
        val postHash = postEntry.entryHash

        val commentEntry = repo.createReply("First comment", rootHash = postHash, parentHash = postHash).getOrThrow()
        val commentHash = commentEntry.entryHash
        assertEquals(1, db.postViewDao().getPost(postHash)?.replyCount)

        // Spoofed edit/delete from another author must be ignored
        val spoofEdit = signEntry(
            signer = otherCrypto,
            seq = 1L,
            prevHash = null,
            timestamp = 2000L,
            contentType = ContentType.POST_EDIT,
            contentJson = PostEditPayload(targetHash = commentHash, newText = "Hacked").toJson()
        )
        LogProjector.project(spoofEdit, db)
        assertEquals("First comment", db.postViewDao().getPost(commentHash)?.text)

        val spoofDelete = signEntry(
            signer = otherCrypto,
            seq = 2L,
            prevHash = spoofEdit.entryHash,
            timestamp = 2500L,
            contentType = ContentType.POST_DELETE,
            contentJson = PostDeletePayload(targetHash = commentHash).toJson()
        )
        LogProjector.project(spoofDelete, db)
        assertNotNull(db.postViewDao().getPost(commentHash))

        // Author edits own comment
        assertTrue(repo.editPost(commentHash, "Edited comment"))
        assertEquals("Edited comment", db.postViewDao().getPost(commentHash)?.text)
        assertEquals(1, db.postViewDao().getPost(postHash)?.replyCount)

        // Author deletes own comment
        assertTrue(repo.deletePost(commentHash))
        assertNull(db.postViewDao().getPost(commentHash))
        assertEquals(0, db.postViewDao().getPost(postHash)?.replyCount)
    }
}
