package com.mysocial.mesh

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mysocial.mesh.crypto.CryptoManager
import com.mysocial.mesh.data.MeshDatabase
import com.mysocial.mesh.data.MeshRepository
import com.mysocial.mesh.protocol.GossipSyncEngine
import com.mysocial.mesh.ui.identity.IdentityViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FriendAdditionSecurityTest {

    private lateinit var db: MeshDatabase
    private lateinit var crypto: CryptoManager
    private lateinit var syncEngine: GossipSyncEngine
    private lateinit var repository: MeshRepository
    private lateinit var identityViewModel: IdentityViewModel
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = MeshDatabase.buildInMemory(context)
        crypto = CryptoManager.createInMemory(seed = ByteArray(32) { 42 })
        syncEngine = GossipSyncEngine(
            db = db,
            cryptoManager = crypto,
            myDisplayName = "SecurityTester",
            openMeshMode = true
        )
        repository = MeshRepository(
            db = db,
            cryptoManager = crypto,
            syncEngine = syncEngine
        )
        identityViewModel = IdentityViewModel(repository)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        db.close()
    }

    @Test
    fun testQrScan_withUnsignedFollowUrlRejected() = runBlocking {
        val deferred = CompletableDeferred<Pair<Boolean, String>>()

        val job = identityViewModel.processScannedQr("mysocial://follow?authorId=@alice1234&name=Alice") { success, msg ->
            deferred.complete(Pair(success, msg))
        }
        job.join()

        val (callbackSuccess, callbackMsg) = deferred.await()
        assertFalse("Unsigned mysocial://follow? link must be rejected", callbackSuccess)
        assertTrue("Expected invalid QR message, got: $callbackMsg", callbackMsg.contains("Invalid"))

        val followed = repository.observeFollowedAuthorIds().first()
        assertFalse("Unsigned author must not be followed", followed.contains("@alice1234"))
    }

    @Test
    fun testQrScan_withManualFriendCodeRejected() = runBlocking {
        val deferred = CompletableDeferred<Pair<Boolean, String>>()

        val job = identityViewModel.processScannedQr("bob5678") { success, msg ->
            deferred.complete(Pair(success, msg))
        }
        job.join()

        val (callbackSuccess, callbackMsg) = deferred.await()
        assertFalse("Raw manual friend code must be rejected", callbackSuccess)
        assertTrue("Expected invalid QR message, got: $callbackMsg", callbackMsg.contains("Invalid"))

        val followed = repository.observeFollowedAuthorIds().first()
        assertFalse("Raw friend code must not be followed", followed.contains("@bob5678"))
    }

    @Test
    fun testQrScan_withValidSignedTrustQrSucceeds() = runBlocking {
        val peerCrypto = CryptoManager.createInMemory(seed = ByteArray(32) { 77 })
        val validQr = com.mysocial.mesh.utils.TrustQrUtils.createTrustPayload(
            authorId = peerCrypto.authorId,
            displayName = "Alice",
            crypto = peerCrypto
        )

        val deferred = CompletableDeferred<Pair<Boolean, String>>()
        val job = identityViewModel.processScannedQr(validQr) { success, msg ->
            deferred.complete(Pair(success, msg))
        }
        job.join()

        val (callbackSuccess, msg) = deferred.await()
        assertTrue("Valid signed trust QR must succeed, got: $msg", callbackSuccess)
        assertTrue("Expected verified friend message, got: $msg", msg.contains("verified friend"))

        val followed = repository.observeFollowedAuthorIds().filter { it.contains(peerCrypto.authorId) }.first()
        assertTrue("Valid signed peer must be followed", followed.contains(peerCrypto.authorId))
        val isVerified = repository.isVerifiedInPerson(peerCrypto.authorId)
        assertTrue("Valid signed peer must be marked verified", isVerified)
    }

    @Test
    fun testQrScan_invalidBlankCodeFails() = runBlocking {
        val deferred = CompletableDeferred<Pair<Boolean, String>>()

        val job = identityViewModel.processScannedQr("   ") { success, msg ->
            deferred.complete(Pair(success, msg))
        }
        job.join()

        val (callbackSuccess, errorMessage) = deferred.await()
        assertFalse(callbackSuccess)
        assertEquals("Unrecognized QR code", errorMessage)
    }

    @Test
    fun testQrScan_tamperedTrustSignatureRejected() = runBlocking {
        val peerCrypto = CryptoManager.createInMemory(seed = ByteArray(32) { 99 })
        val validQr = com.mysocial.mesh.utils.TrustQrUtils.createTrustPayload(
            authorId = peerCrypto.authorId,
            displayName = "Alice",
            crypto = peerCrypto
        )
        // Tamper with display name so Ed25519 signature no longer matches
        val tamperedQr = validQr.replace("name=Alice", "name=Mallory")

        val deferred = CompletableDeferred<Pair<Boolean, String>>()
        val job = identityViewModel.processScannedQr(tamperedQr) { success, msg ->
            deferred.complete(Pair(success, msg))
        }
        job.join()

        val (callbackSuccess, msg) = deferred.await()
        assertFalse("Tampered mysocial://trust? QR must be rejected", callbackSuccess)
        assertTrue("Expected invalid signature message, got: $msg", msg.contains("Invalid"))
        val followed = repository.observeFollowedAuthorIds().first()
        assertFalse("Tampered author must not be followed", followed.contains(peerCrypto.authorId))
    }
}
