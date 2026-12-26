package com.mysocial.mesh.ui.components

import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mysocial.mesh.data.MediaProcessor
import com.mysocial.mesh.model.ProfileViewEntity
import com.mysocial.mesh.ui.theme.FbGreen
import com.mysocial.mesh.ui.theme.FbSurface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import kotlin.math.absoluteValue

val AvatarPastelColors = listOf(
    Color(0xFF1877F2), // Facebook Blue
    Color(0xFF00A400), // Vibrant Green
    Color(0xFF6B4EE6), // Violet
    Color(0xFFFA383E), // Rose Red
    Color(0xFFF7821B), // Orange
    Color(0xFF0099B8)  // Teal
)

data class AvatarMeta(
    val blobHash: String?,
    val microPreviewBase64: String?
)

/**
 * Lightweight process-wide cache mapping authorId -> synced avatar blob / micro-preview,
 * so every AvatarView across Feed, Stories, Comments, Radar, Chats, Calls, and Profile
 * automatically renders real synced profile photos without prop-drilling.
 */
object AvatarCache {
    private val _avatars = MutableStateFlow<Map<String, AvatarMeta>>(emptyMap())
    val avatars: StateFlow<Map<String, AvatarMeta>> = _avatars.asStateFlow()

    private val _blobRevision = MutableStateFlow(0)
    val blobRevision: StateFlow<Int> = _blobRevision.asStateFlow()

    private val bitmapCache = LruCache<String, ImageBitmap>(128)

    @Volatile
    private var blobsDir: File? = null

    fun setBlobsDir(dir: File) {
        blobsDir = dir
    }

    fun updateProfiles(profiles: List<ProfileViewEntity>) {
        val next = HashMap<String, AvatarMeta>(profiles.size * 2)
        for (p in profiles) {
            if (!p.avatarBlobHash.isNullOrBlank() || !p.avatarMicroPreviewBase64.isNullOrBlank()) {
                val meta = AvatarMeta(
                    blobHash = p.avatarBlobHash,
                    microPreviewBase64 = p.avatarMicroPreviewBase64
                )
                next[p.authorId] = meta
                next[p.authorId.lowercase()] = meta
                if (p.avatarSeed.isNotBlank() && p.avatarSeed != p.authorId) {
                    next[p.avatarSeed] = meta
                    next[p.avatarSeed.lowercase()] = meta
                }
            }
        }
        _avatars.value = next
    }

    fun onBlobAvailable(blobHash: String) {
        bitmapCache.remove("blob:$blobHash")
        _blobRevision.value = _blobRevision.value + 1
    }

    fun clearForTesting() {
        _avatars.value = emptyMap()
        bitmapCache.evictAll()
        _blobRevision.value = 0
        blobsDir = null
    }

    fun resolveBitmap(
        meta: AvatarMeta?,
        fallbackBlobsDir: File?
    ): ImageBitmap? {
        if (meta == null) return null

        val hash = meta.blobHash
        if (hash != null && MediaProcessor.isValidBlobHash(hash)) {
            val cacheKey = "blob:$hash"
            bitmapCache.get(cacheKey)?.let { return it }

            val candidateDirs = listOfNotNull(blobsDir, fallbackBlobsDir).distinctBy { it.absolutePath }
            for (dir in candidateDirs) {
                val file = File(dir, "$hash.blob")
                if (file.exists() && file.length() > 0L) {
                    val canonicalDir = try { dir.canonicalPath + File.separator } catch (_: Exception) { null }
                    val canonicalFile = try { file.canonicalPath } catch (_: Exception) { null }
                    if (canonicalDir != null && canonicalFile != null && canonicalFile.startsWith(canonicalDir)) {
                        val decoded = try {
                            BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap()
                        } catch (_: Exception) {
                            null
                        }
                        if (decoded != null) {
                            bitmapCache.put(cacheKey, decoded)
                            return decoded
                        }
                    }
                }
            }
        }

        val thumb = meta.microPreviewBase64
        if (!thumb.isNullOrBlank()) {
            val cacheKey = "thumb:${hash ?: thumb.hashCode()}"
            bitmapCache.get(cacheKey)?.let { return it }
            val decoded = try {
                val bytes = Base64.decode(thumb, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            } catch (_: Exception) {
                null
            }
            if (decoded != null) {
                bitmapCache.put(cacheKey, decoded)
                return decoded
            }
        }

        return null
    }
}

@Composable
fun AvatarView(
    seed: String,
    displayName: String,
    size: Dp = 44.dp,
    showOnlineBadge: Boolean = false,
    modifier: Modifier = Modifier,
    avatarBlobHash: String? = null,
    avatarMicroPreviewBase64: String? = null
) {
    val context = LocalContext.current
    val avatarMap by AvatarCache.avatars.collectAsState()
    val revision by AvatarCache.blobRevision.collectAsState()

    val effectiveMeta = if (!avatarBlobHash.isNullOrBlank() || !avatarMicroPreviewBase64.isNullOrBlank()) {
        AvatarMeta(avatarBlobHash, avatarMicroPreviewBase64)
    } else {
        avatarMap[seed] ?: avatarMap[seed.lowercase()]
    }

    val avatarBitmap = remember(effectiveMeta, revision) {
        if (effectiveMeta == null) null
        else AvatarCache.resolveBitmap(effectiveMeta, File(context.filesDir, "blobs"))
    }

    val hash = seed.hashCode().absoluteValue
    val bgColor = AvatarPastelColors[hash % AvatarPastelColors.size]
    val initial = displayName.trim().firstOrNull()?.uppercase() ?: "U"

    Box(modifier = modifier.size(size)) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(bgColor)
                .border(1.dp, Color.White.copy(alpha = 0.2f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (avatarBitmap != null) {
                Image(
                    bitmap = avatarBitmap,
                    contentDescription = "$displayName avatar",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Text(
                    text = initial,
                    color = Color.White,
                    fontSize = (size.value * 0.44f).sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        if (showOnlineBadge) {
            val badgeSize = (size.value * 0.28f).coerceAtLeast(10f).dp
            Box(
                modifier = Modifier
                    .size(badgeSize)
                    .align(Alignment.BottomEnd)
                    .offset(x = 1.dp, y = 1.dp)
                    .clip(CircleShape)
                    .background(FbGreen)
                    .border(2.dp, FbSurface, CircleShape)
            )
        }
    }
}
