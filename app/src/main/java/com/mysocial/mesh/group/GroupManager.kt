package com.mysocial.mesh.group

import android.net.Uri
import android.util.Base64
import android.util.Log
import com.mysocial.mesh.crypto.CryptoManager
import com.mysocial.mesh.data.MeshDatabase
import com.mysocial.mesh.model.ContentType
import com.mysocial.mesh.model.GroupEntity
import com.mysocial.mesh.model.GroupMemberEntity
import com.mysocial.mesh.model.GroupMessageEntity
import com.mysocial.mesh.model.GroupMessagePayload
import com.mysocial.mesh.model.GroupPlaintextContent
import com.mysocial.mesh.protocol.GossipSyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Manages decentralized private multi-party mesh group spaces.
 * Messages within a group are encrypted with an AES-256-GCM symmetric sender key
 * shared among group members out-of-band or via QR/invite links.
 */
class GroupManager(
    private val db: MeshDatabase,
    private val cryptoManager: CryptoManager,
    private val syncEngine: GossipSyncEngine,
    private val onContentPublished: (() -> Unit)? = null
) {
    private val secureRandom = SecureRandom()

    fun observeGroups(): Flow<List<GroupEntity>> = db.groupDao().observeAllGroups()

    fun observeGroupMessages(groupId: String): Flow<List<GroupMessageEntity>> =
        db.groupDao().observeMessagesForGroup(groupId)

    fun observeGroupMembers(groupId: String): Flow<List<GroupMemberEntity>> =
        db.groupDao().observeGroupMembers(groupId)

    suspend fun createGroup(
        name: String,
        description: String = "",
        myDisplayName: String = "Admin"
    ): GroupEntity = withContext(Dispatchers.IO) {
        val groupId = UUID.randomUUID().toString()
        val keyBytes = ByteArray(32)
        secureRandom.nextBytes(keyBytes)
        val keyBase64 = Base64.encodeToString(keyBytes, Base64.NO_WRAP)

        val group = GroupEntity(
            groupId = groupId,
            groupName = name.trim(),
            creatorAuthorId = cryptoManager.authorId,
            senderKeyBase64 = keyBase64,
            createdAt = System.currentTimeMillis(),
            memberCount = 1,
            description = description.trim()
        )
        db.groupDao().upsertGroup(group)

        val member = GroupMemberEntity(
            groupId = groupId,
            authorId = cryptoManager.authorId,
            displayName = myDisplayName,
            role = "ADMIN",
            joinedAt = System.currentTimeMillis()
        )
        db.groupDao().upsertMember(member)

        group
    }

    fun generateInviteUri(group: GroupEntity): String {
        return "mysocial://group_invite?gid=${Uri.encode(group.groupId)}&name=${Uri.encode(group.groupName)}&key=${Uri.encode(group.senderKeyBase64)}"
    }

    suspend fun joinGroupFromInvite(
        inviteUri: String,
        myDisplayName: String = "Member"
    ): GroupEntity? = withContext(Dispatchers.IO) {
        try {
            val uri = Uri.parse(inviteUri)
            val groupId = uri.getQueryParameter("gid")?.takeIf { it.isNotBlank() } ?: return@withContext null
            val groupName = uri.getQueryParameter("name")?.takeIf { it.isNotBlank() } ?: "Joined Group"
            val keyBase64 = uri.getQueryParameter("key")?.takeIf { it.isNotBlank() } ?: return@withContext null

            val keyBytes = try {
                Base64.decode(keyBase64, Base64.NO_WRAP)
            } catch (e: IllegalArgumentException) {
                Log.w("GroupManager", "Invalid Base64 sender key in group invite: ${e.message}")
                return@withContext null
            }
            if (keyBytes.size != 32) {
                Log.w("GroupManager", "Invalid sender key length in group invite: expected 32 bytes, got ${keyBytes.size}")
                return@withContext null
            }

            val existing = db.groupDao().getGroup(groupId)
            if (existing != null) {
                return@withContext existing
            }

            val group = GroupEntity(
                groupId = groupId,
                groupName = groupName,
                creatorAuthorId = "REMOTE",
                senderKeyBase64 = keyBase64,
                createdAt = System.currentTimeMillis(),
                memberCount = 1,
                description = "Joined via invite"
            )
            db.groupDao().upsertGroup(group)

            val member = GroupMemberEntity(
                groupId = groupId,
                authorId = cryptoManager.authorId,
                displayName = myDisplayName,
                role = "MEMBER",
                joinedAt = System.currentTimeMillis()
            )
            db.groupDao().upsertMember(member)

            // Retroactively decrypt any existing group messages received via epidemic gossip before joining
            try {
                val entries = db.logEntryDao().getEntriesByContentType(ContentType.GROUP_MESSAGE)
                val myAuthorId = cryptoManager.authorId
                for (entry in entries) {
                    try {
                        val payload = GroupMessagePayload.fromJson(entry.contentJson)
                        if (payload.groupId == groupId) {
                            var decryptedSnippet: String? = null
                            try {
                                val ivBytes = Base64.decode(payload.ivBase64, Base64.NO_WRAP)
                                val cipherBytes = Base64.decode(payload.ciphertextBase64, Base64.NO_WRAP)
                                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                                val spec = GCMParameterSpec(128, ivBytes)
                                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), spec)
                                val plainBytes = cipher.doFinal(cipherBytes)
                                val plainText = String(plainBytes, Charsets.UTF_8)
                                val content = GroupPlaintextContent.fromJson(plainText)
                                decryptedSnippet = content.text
                            } catch (e: Exception) {
                                Log.w("GroupManager", "Failed to retroactively decrypt message ${payload.messageId}: ${e.message}")
                            }
                            val isOutgoing = (entry.authorId == myAuthorId)
                            val resolvedSenderName = db.profileDao().getProfile(entry.authorId)?.displayName
                                ?.takeIf { it.isNotBlank() }
                                ?: payload.senderDisplayName.ifBlank { "Member" }
                            db.groupDao().insertMessage(
                                GroupMessageEntity(
                                    messageId = payload.messageId,
                                    groupId = payload.groupId,
                                    senderAuthorId = entry.authorId,
                                    senderDisplayName = resolvedSenderName,
                                    ciphertextBase64 = payload.ciphertextBase64,
                                    plaintextSnippet = decryptedSnippet,
                                    mediaBlobHash = payload.mediaBlobHash,
                                    mediaType = payload.mediaType,
                                    timestamp = payload.timestamp,
                                    isOutgoing = isOutgoing,
                                    status = if (isOutgoing) 1 else 0
                                )
                            )
                        }
                    } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                Log.w("GroupManager", "Failed to decrypt historical group messages on join: ${e.message}")
            }

            group
        } catch (e: Exception) {
            Log.e("GroupManager", "Failed to parse group invite URI", e)
            null
        }
    }

    suspend fun sendGroupMessage(
        groupId: String,
        text: String,
        myDisplayName: String = "Me",
        mediaBlobHash: String? = null,
        mediaType: String? = null
    ): Result<GroupMessageEntity> = withContext(Dispatchers.IO) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() && mediaBlobHash == null) {
            return@withContext Result.failure(IllegalArgumentException("Message content cannot be blank"))
        }

        val group = db.groupDao().getGroup(groupId)
            ?: return@withContext Result.failure(IllegalStateException("Group not found: $groupId"))

        try {
            val keyBytes = Base64.decode(group.senderKeyBase64, Base64.NO_WRAP)
            val ivBytes = ByteArray(12)
            secureRandom.nextBytes(ivBytes)

            val plainJson = GroupPlaintextContent(
                text = trimmed,
                mediaBlobHash = mediaBlobHash,
                mediaType = mediaType
            ).toJson()

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, ivBytes))
            val cipherBytes = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))

            val messageId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val ciphertextBase64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
            val ivBase64 = Base64.encodeToString(ivBytes, Base64.NO_WRAP)

            val payload = GroupMessagePayload(
                messageId = messageId,
                groupId = groupId,
                senderAuthorId = cryptoManager.authorId,
                senderDisplayName = myDisplayName,
                ciphertextBase64 = ciphertextBase64,
                ivBase64 = ivBase64,
                timestamp = now,
                mediaBlobHash = mediaBlobHash,
                mediaType = mediaType
            )

            // Local outgoing entity
            val entity = GroupMessageEntity(
                messageId = messageId,
                groupId = groupId,
                senderAuthorId = cryptoManager.authorId,
                senderDisplayName = myDisplayName,
                ciphertextBase64 = ciphertextBase64,
                plaintextSnippet = trimmed,
                mediaBlobHash = mediaBlobHash,
                mediaType = mediaType,
                timestamp = now,
                isOutgoing = true,
                status = 0
            )
            db.groupDao().insertMessage(entity)

            // Publish to mesh log
            val result = syncEngine.createAndPublishLocalEntry(
                ContentType.GROUP_MESSAGE,
                payload.toJson()
            )

            if (result.isSuccess) {
                db.groupDao().updateMessageStatus(messageId, 1) // 1 = Sent
                onContentPublished?.invoke()
                Result.success(entity.copy(status = 1))
            } else {
                db.groupDao().updateMessageStatus(messageId, -1) // -1 = Failed
                Result.failure(result.exceptionOrNull() ?: IllegalStateException("Failed to publish group message"))
            }
        } catch (e: Exception) {
            Log.e("GroupManager", "Failed to encrypt/send group message", e)
            Result.failure(e)
        }
    }

    suspend fun deleteGroupMessage(messageId: String) = withContext(Dispatchers.IO) {
        db.groupDao().deleteMessage(messageId)
    }

    suspend fun retryGroupMessage(messageId: String, myDisplayName: String = "Me"): Result<GroupMessageEntity> =
        withContext(Dispatchers.IO) {
            val existing = db.groupDao().getMessageById(messageId)
                ?: return@withContext Result.failure(IllegalArgumentException("Message not found: $messageId"))
            if (!existing.isOutgoing) {
                return@withContext Result.failure(IllegalStateException("Cannot retry an incoming message"))
            }
            val text = existing.plaintextSnippet ?: ""
            db.groupDao().deleteMessage(messageId)
            sendGroupMessage(
                groupId = existing.groupId,
                text = text,
                myDisplayName = myDisplayName,
                mediaBlobHash = existing.mediaBlobHash,
                mediaType = existing.mediaType
            )
        }

    suspend fun leaveAndDeleteGroup(groupId: String) = withContext(Dispatchers.IO) {
        db.groupDao().deleteMessagesForGroup(groupId)
        db.groupDao().deleteMembersForGroup(groupId)
        db.groupDao().deleteGroup(groupId)
    }
}

