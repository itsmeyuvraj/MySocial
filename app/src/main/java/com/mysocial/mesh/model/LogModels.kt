package com.mysocial.mesh.model

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Deterministic JSON instance for canonical wire and hashing representations.
 */
val CanonicalJson = Json {
    encodeDefaults = true
    prettyPrint = false
    isLenient = false
    ignoreUnknownKeys = true
}

/**
 * Enumeration of allowable log entry action types.
 */
enum class ContentType {
    POST,
    REPLY,
    REACTION,
    PROFILE,
    FOLLOW,
    POST_EDIT,
    POST_DELETE,
    DIRECT_MESSAGE,
    DIRECT_MESSAGE_RECEIPT,
    GROUP_MESSAGE,
    PTT_VOICE_BURST,
    GATEWAY_DELIVERY_RECEIPT,
    STORY,
    VOICE_CALL_SIGNAL
}

// -----------------------------------------------------------------------------------------
// PAYLOAD SCHEMAS (contentJson)
// -----------------------------------------------------------------------------------------

@Serializable
data class MediaAttachment(
    val blobHash: String,
    val mimeType: String = "image/webp",
    val totalBytes: Long,
    val chunkCount: Int,
    val microPreviewBase64: String
)

@Serializable
data class LocationAttachment(
    val name: String,
    val latitude: Double? = null,
    val longitude: Double? = null
)

@Serializable
data class PostPayload(
    val text: String,
    val tags: List<String> = emptyList(),
    val media: MediaAttachment? = null,
    val isPublic: Boolean = true,
    val expiresAt: Long? = null,
    val isSos: Boolean = false,
    val pollOptions: List<String>? = null,
    val location: LocationAttachment? = null
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromJson(json: String): PostPayload = CanonicalJson.decodeFromString(json)
    }
}

@Serializable
data class PostEditPayload(
    val targetHash: String,
    val newText: String
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromJson(json: String): PostEditPayload = CanonicalJson.decodeFromString(json)
    }
}

@Serializable
data class PostDeletePayload(
    val targetHash: String
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromJson(json: String): PostDeletePayload = CanonicalJson.decodeFromString(json)
    }
}

@Serializable
data class ReplyPayload(
    val text: String,
    val rootHash: String,
    val parentHash: String
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromJson(json: String): ReplyPayload = CanonicalJson.decodeFromString(json)
    }
}

@Serializable
data class ReactionPayload(
    val targetHash: String,
    val emoji: String = "❤️",
    val pollOptionIndex: Int? = null,
    val active: Boolean = true
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromJson(json: String): ReactionPayload = CanonicalJson.decodeFromString(json)
    }
}

@Serializable
data class ProfilePayload(
    val displayName: String,
    val bio: String,
    val avatarSeed: String,
    val avatarBlobHash: String? = null,
    val avatarMimeType: String? = null,
    val avatarTotalBytes: Long? = null,
    val avatarChunkCount: Int? = null,
    val avatarMicroPreviewBase64: String? = null
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromJson(json: String): ProfilePayload = CanonicalJson.decodeFromString(json)
    }
}

@Serializable
data class FollowPayload(
    val targetAuthorId: String,
    val following: Boolean
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromJson(json: String): FollowPayload = CanonicalJson.decodeFromString(json)
    }
}

@Serializable
data class DirectMessageReceiptPayload(
    val messageId: String,
    val originalSenderId: String, // Original sender who should receive this receipt
    val recipientId: String,      // Recipient delivering/reading the message
    val status: Int,              // 2 = DELIVERED, 3 = READ
    val timestamp: Long
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromJson(json: String): DirectMessageReceiptPayload = CanonicalJson.decodeFromString(json)
    }
}

@Serializable
data class GatewayDeliveryReceiptPayload(
    val targetHash: String,
    val gatewayAuthorId: String,
    val relayedAt: Long = System.currentTimeMillis(),
    val gatewaySignature: String = ""
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromJson(json: String): GatewayDeliveryReceiptPayload = CanonicalJson.decodeFromString(json)
    }
}

@Serializable
data class PttVoiceBurstPayload(
    val burstId: String,
    val senderAuthorId: String,
    val senderDisplayName: String,
    val channel: String = "#emergency-sos",
    val durationMs: Long,
    val audioBase64: String,
    val timestamp: Long = System.currentTimeMillis()
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromJson(json: String): PttVoiceBurstPayload = CanonicalJson.decodeFromString(json)
    }
}

@Serializable
data class VoiceCallSignalPayload(
    val callId: String,
    val signalType: String, // "INVITE", "ACCEPT", "REJECT", "HANGUP"
    val callerAuthorId: String,
    val callerDisplayName: String,
    val recipientAuthorId: String,
    val l2capPsm: Int = 0,
    val ephemeralPublicKeyBase64: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val audioPort: Int = 0,
    val hostAddress: String = ""
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromJson(json: String): VoiceCallSignalPayload = CanonicalJson.decodeFromString(json)
    }
}

// -----------------------------------------------------------------------------------------
// IMMUTABLE RAW LOG ENTRY (Domain & Network Model)
// -----------------------------------------------------------------------------------------

@Serializable
data class LogEntry(
    val authorId: String,
    val sequence: Long,
    val previousHash: String?,
    val timestamp: Long,
    val contentType: ContentType,
    val contentJson: String,
    val signature: String,
    val entryHash: String,
    val powNonce: Long = 0L
) {
    fun toEntity(
        hopDistance: Int = 0,
        hopCount: Int = 0,
        transportSource: String = "LOCAL"
    ): LogEntryEntity = LogEntryEntity(
        entryHash = entryHash,
        authorId = authorId,
        sequence = sequence,
        previousHash = previousHash,
        timestamp = timestamp,
        contentType = contentType,
        contentJson = contentJson,
        signature = signature,
        hopDistance = hopDistance,
        hopCount = hopCount,
        transportSource = transportSource,
        powNonce = powNonce
    )
}

// -----------------------------------------------------------------------------------------
// ROOM DATABASE ENTITIES (Ledger Layer & Materialized Projection Layer)
// -----------------------------------------------------------------------------------------

/**
 * Ledger Layer: Immutable Raw Log Store
 */
@Entity(
    tableName = "log_entries",
    indices = [
        Index(value = ["authorId", "sequence"], unique = true),
        Index(value = ["entryHash"], unique = true),
        Index(value = ["timestamp"])
    ]
)
data class LogEntryEntity(
    @PrimaryKey
    val entryHash: String,
    val authorId: String,
    val sequence: Long,
    val previousHash: String?,
    val timestamp: Long,
    val contentType: ContentType,
    val contentJson: String,
    val signature: String,
    val hopDistance: Int = 0, // 0 = self/local, 1 = 1-hop direct, >=2 = mule
    val hopCount: Int = 0,
    val transportSource: String = "LOCAL", // LOCAL, BLE, WIFI
    val powNonce: Long = 0L
) {
    fun toDomain(): LogEntry = LogEntry(
        authorId = authorId,
        sequence = sequence,
        previousHash = previousHash,
        timestamp = timestamp,
        contentType = contentType,
        contentJson = contentJson,
        signature = signature,
        entryHash = entryHash,
        powNonce = powNonce
    )
}

/**
 * Materialized Projection Layer: User Profiles
 */
@Entity(tableName = "profiles_view")
data class ProfileViewEntity(
    @PrimaryKey
    val authorId: String,
    val displayName: String,
    val bio: String,
    val avatarSeed: String,
    val updatedAtSeq: Long,
    val isVerifiedInPerson: Boolean = false,
    val avatarBlobHash: String? = null,
    val avatarMicroPreviewBase64: String? = null
)

/**
 * Materialized Projection Layer: Posts & Replies
 */
@Entity(
    tableName = "posts_view",
    indices = [
        Index(value = ["timestamp"]),
        Index(value = ["authorId"]),
        Index(value = ["replyToHash"]),
        Index(value = ["rootHash"]),
        Index(value = ["expiresAt"]),
        Index(value = ["isSos"]),
        Index(value = ["mediaBlobHash"]),
        Index(value = ["replyToHash", "isSos", "timestamp"]),
        Index(value = ["authorId", "replyToHash", "timestamp"])
    ]
)
data class PostViewEntity(
    @PrimaryKey
    val entryHash: String,
    val authorId: String,
    val text: String,
    val tagsJson: String = "[]",
    val timestamp: Long,
    val replyToHash: String?,
    val rootHash: String?,
    val likeCount: Int = 0,
    val replyCount: Int = 0,
    val hopDistance: Int = 0,
    val mediaBlobHash: String? = null,
    val mediaMimeType: String? = null,
    val mediaTotalBytes: Long? = null,
    val mediaChunkCount: Int? = null,
    val microPreviewBase64: String? = null,
    val isPublic: Boolean = true,
    val hopCount: Int = 0,
    val transportSource: String = "LOCAL",
    val expiresAt: Long? = null,
    val isSos: Boolean = false,
    val pollOptionsJson: String? = null,
    val gatewayRelayedAt: Long? = null,
    val locationName: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null
)

/**
 * Materialized Projection Layer: Reactions (De-duplicating likes per author)
 */
@Entity(
    tableName = "reactions_view",
    primaryKeys = ["targetHash", "authorId", "emoji"],
    indices = [
        Index(value = ["targetHash"]),
        Index(value = ["authorId"]),
        Index(value = ["authorId", "pollOptionIndex"])
    ]
)
data class ReactionEntity(
    val targetHash: String,
    val authorId: String,
    val emoji: String,
    val timestamp: Long,
    val pollOptionIndex: Int? = null
)

/**
 * Materialized Projection Layer: Follow Relationships
 */
@Entity(
    tableName = "follows_view",
    primaryKeys = ["followerId", "followeeId"],
    indices = [
        Index(value = ["followerId"]),
        Index(value = ["followeeId"])
    ]
)
data class FollowViewEntity(
    val followerId: String,
    val followeeId: String,
    val isFollowing: Boolean,
    val updatedAtSeq: Long,
    val isVerifiedInPerson: Boolean = false
)

/**
 * Materialized Projection Layer: Peer Sync State & Vector Clock Tracking
 */
@Entity(tableName = "peer_sync_state")
data class PeerSyncStateEntity(
    @PrimaryKey
    val authorId: String,
    val highestSequence: Long,
    val lastHash: String,
    val lastSyncedAt: Long
)

// -----------------------------------------------------------------------------------------
// QUERY PROJECTIONS
// -----------------------------------------------------------------------------------------

/**
 * Combined Post View with author profile information for Compose UI rendering.
 */
data class PostWithAuthor(
    @Embedded val post: PostViewEntity,
    @Relation(
        parentColumn = "authorId",
        entityColumn = "authorId"
    )
    val authorProfile: ProfileViewEntity?
) {
    val isAuthorVerifiedInPerson: Boolean
        get() = authorProfile?.isVerifiedInPerson == true
}

/**
 * Vector Clock tuple representation.
 */
data class AuthorSequenceTuple(
    val authorId: String,
    val highestSequence: Long
)

/**
 * Decrypted content of a 1-on-1 private message.
 * Supports plain text, encrypted photos, and voice notes.
 */
@Serializable
data class DirectMessageContent(
    val text: String = "",
    val mediaType: String? = null, // "IMAGE", "AUDIO"
    val mediaBlobHash: String? = null,
    val mediaMimeType: String? = null, // "image/webp", "audio/m4a"
    val mediaTotalBytes: Long? = null,
    val mediaChunkCount: Int? = null,
    val mediaDurationMs: Long? = null,
    val mediaMicroPreviewBase64: String? = null
) {
    fun toJson(): String = CanonicalJson.encodeToString(this)

    companion object {
        fun fromDecryptedString(raw: String): DirectMessageContent {
            return try {
                CanonicalJson.decodeFromString(raw)
            } catch (_: Exception) {
                DirectMessageContent(text = raw)
            }
        }
    }
}

/**
 * Local Room Entity for decrypted 1-on-1 direct messages.
 */
@Entity(
    tableName = "direct_messages",
    indices = [
        Index(value = ["conversationPeerId"]),
        Index(value = ["timestamp"]),
        Index(value = ["isRead"]),
        Index(value = ["conversationPeerId", "timestamp"]),
        Index(value = ["isRead", "isOutgoing"])
    ]
)
data class DirectMessageEntity(
    @PrimaryKey
    val messageId: String,
    val conversationPeerId: String,
    val senderId: String,
    val recipientId: String,
    val text: String,
    val timestamp: Long,
    val isOutgoing: Boolean,
    val isRead: Boolean = false,
    val status: Int = 1, // 0 = SENDING, 1 = SENT, 2 = DELIVERED, 3 = READ
    val mediaType: String? = null, // "IMAGE", "AUDIO"
    val mediaBlobHash: String? = null,
    val mediaMimeType: String? = null,
    val mediaChunkCount: Int? = null,
    val mediaDurationMs: Long? = null,
    val mediaMicroPreviewBase64: String? = null
)

/**
 * Summary representation of a 1-on-1 conversation thread with a peer.
 */
data class ConversationSummary(
    val peerId: String,
    val peerDisplayName: String?,
    val peerAvatarSeed: String?,
    val lastMessageText: String,
    val lastMessageTimestamp: Long,
    val unreadCount: Int,
    val isPeerOnline: Boolean = false,
    val isVerified: Boolean = false
)
