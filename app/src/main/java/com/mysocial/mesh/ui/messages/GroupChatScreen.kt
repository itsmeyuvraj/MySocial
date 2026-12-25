package com.mysocial.mesh.ui.messages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mysocial.mesh.data.MeshRepository
import com.mysocial.mesh.model.GroupEntity
import com.mysocial.mesh.model.GroupMessageEntity
import com.mysocial.mesh.ui.components.AvatarView
import com.mysocial.mesh.ui.components.formatRelativeTime
import com.mysocial.mesh.ui.qr.QrCodeGenerator
import com.mysocial.mesh.ui.theme.FacebookBlue
import com.mysocial.mesh.ui.theme.FbBackground
import com.mysocial.mesh.ui.theme.FbBorder
import com.mysocial.mesh.ui.theme.FbDivider
import com.mysocial.mesh.ui.theme.FbRed
import com.mysocial.mesh.ui.theme.FbSurface
import com.mysocial.mesh.ui.theme.FbSurfaceElevated
import com.mysocial.mesh.ui.theme.FbTextPrimary
import com.mysocial.mesh.ui.theme.FbTextSecondary
import com.mysocial.mesh.ui.theme.FbTextTertiary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GroupChatScreen(
    group: GroupEntity,
    repository: MeshRepository,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val groupManager = repository.groupManager

    val messages by groupManager.observeGroupMessages(group.groupId).collectAsState(initial = emptyList())
    val members by groupManager.observeGroupMembers(group.groupId).collectAsState(initial = emptyList())

    var inputText by remember { mutableStateOf("") }
    var showInviteDialog by remember { mutableStateOf(false) }
    var showInfoDialog by remember { mutableStateOf(false) }
    var showLeaveConfirmDialog by remember { mutableStateOf(false) }
    var selectedMessageForActions by remember { mutableStateOf<GroupMessageEntity?>(null) }
    val listState = rememberLazyListState()

    val inviteUri = remember(group) { groupManager.generateInviteUri(group) }
    var inviteQrBitmap by remember { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(showInviteDialog, showInfoDialog) {
        if ((showInviteDialog || showInfoDialog) && inviteQrBitmap == null) {
            inviteQrBitmap = withContext(Dispatchers.Default) {
                QrCodeGenerator.generateQrBitmap(inviteUri, size = 400)
            }
        }
    }

    BackHandler {
        onNavigateBack()
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }

    Scaffold(
        topBar = {
            Surface(
                color = FbSurface,
                shadowElevation = 0.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = onNavigateBack,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                                tint = FbTextPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Spacer(modifier = Modifier.width(6.dp))

                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(FacebookBlue.copy(alpha = 0.15f))
                                .clickable { showInfoDialog = true },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Group,
                                contentDescription = null,
                                tint = FacebookBlue,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Spacer(modifier = Modifier.width(10.dp))

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clickable { showInfoDialog = true }
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = group.groupName,
                                    color = FbTextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Icon(
                                    imageVector = Icons.Filled.Lock,
                                    contentDescription = "Group Encrypted",
                                    tint = FacebookBlue,
                                    modifier = Modifier.size(12.dp)
                                )
                            }
                            Text(
                                text = "${members.size} members • AES-256-GCM Space",
                                color = FbTextSecondary,
                                fontSize = 11.sp
                            )
                        }

                        IconButton(
                            onClick = { showInviteDialog = true },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Share,
                                contentDescription = "Invite to Group",
                                tint = FbTextPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        IconButton(
                            onClick = { showInfoDialog = true },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Info,
                                contentDescription = "Group Info",
                                tint = FbTextPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    HorizontalDivider(color = FbDivider, thickness = 0.5.dp)
                }
            }
        },
        bottomBar = {
            Surface(
                color = FbSurface,
                shadowElevation = 0.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
            ) {
                Column {
                    HorizontalDivider(color = FbDivider, thickness = 0.5.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = inputText,
                            onValueChange = { inputText = it },
                            placeholder = { Text("Message group...", color = FbTextTertiary, fontSize = 14.sp) },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(24.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = FbSurfaceElevated,
                                unfocusedContainerColor = FbSurfaceElevated,
                                focusedBorderColor = FacebookBlue,
                                unfocusedBorderColor = FbBorder,
                                focusedTextColor = FbTextPrimary,
                                unfocusedTextColor = FbTextPrimary
                            ),
                            singleLine = true
                        )

                        Spacer(modifier = Modifier.width(8.dp))

                        IconButton(
                            onClick = {
                                if (inputText.isNotBlank()) {
                                    val textToSend = inputText
                                    inputText = ""
                                    coroutineScope.launch {
                                        groupManager.sendGroupMessage(
                                            groupId = group.groupId,
                                            text = textToSend,
                                            myDisplayName = repository.syncEngine.myDisplayName.ifBlank { "Me" }
                                        )
                                    }
                                }
                            },
                            enabled = inputText.isNotBlank(),
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(if (inputText.isNotBlank()) FacebookBlue else FbSurfaceElevated)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = "Send",
                                tint = if (inputText.isNotBlank()) Color.White else FbTextTertiary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = modifier
                .fillMaxSize()
                .background(FbBackground)
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(messages, key = { it.messageId }) { msg ->
                val isOutgoing = msg.isOutgoing
                Row(
                    modifier = Modifier
                        .animateItem()
                        .fillMaxWidth(),
                    horizontalArrangement = if (isOutgoing) Arrangement.End else Arrangement.Start
                ) {
                    if (!isOutgoing) {
                        AvatarView(
                            seed = msg.senderAuthorId,
                            displayName = msg.senderDisplayName,
                            size = 32.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }

                    Column(
                        horizontalAlignment = if (isOutgoing) Alignment.End else Alignment.Start,
                        modifier = Modifier.fillMaxWidth(0.8f)
                    ) {
                        if (!isOutgoing) {
                            Text(
                                text = msg.senderDisplayName,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = FacebookBlue,
                                modifier = Modifier.padding(bottom = 2.dp)
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (isOutgoing) FacebookBlue else FbSurfaceElevated,
                            modifier = Modifier.combinedClickable(
                                onClick = {
                                    if (isOutgoing && msg.status == -1) {
                                        selectedMessageForActions = msg
                                    }
                                },
                                onLongClick = { selectedMessageForActions = msg }
                            )
                        ) {
                            Text(
                                text = msg.plaintextSnippet ?: "[Encrypted Mesh Message]",
                                color = if (isOutgoing) Color.White else FbTextPrimary,
                                fontSize = 14.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = 2.dp)
                        ) {
                            Text(
                                text = formatRelativeTime(msg.timestamp),
                                fontSize = 10.sp,
                                color = FbTextTertiary
                            )
                            if (isOutgoing) {
                                Spacer(modifier = Modifier.width(4.dp))
                                when (msg.status) {
                                    -1 -> {
                                        Icon(
                                            imageVector = Icons.Filled.ErrorOutline,
                                            contentDescription = "Failed",
                                            tint = FbRed,
                                            modifier = Modifier.size(12.dp)
                                        )
                                        Spacer(modifier = Modifier.width(2.dp))
                                        Text(
                                            text = "Tap to retry",
                                            fontSize = 10.sp,
                                            color = FbRed,
                                            modifier = Modifier.clickable {
                                                coroutineScope.launch {
                                                    val res = groupManager.retryGroupMessage(
                                                        msg.messageId,
                                                        repository.syncEngine.myDisplayName.ifBlank { "Me" }
                                                    )
                                                    if (res.isFailure) {
                                                        Toast.makeText(context, "Retry failed", Toast.LENGTH_SHORT).show()
                                                    }
                                                }
                                            }
                                        )
                                    }
                                    0 -> Icon(
                                        imageVector = Icons.Filled.Schedule,
                                        contentDescription = "Sending",
                                        tint = FbTextTertiary,
                                        modifier = Modifier.size(11.dp)
                                    )
                                    else -> Icon(
                                        imageVector = Icons.Filled.Check,
                                        contentDescription = "Sent",
                                        tint = FacebookBlue,
                                        modifier = Modifier.size(12.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Long-press Message Actions Dialog
    val activeMsg = selectedMessageForActions
    if (activeMsg != null) {
        AlertDialog(
            onDismissRequest = { selectedMessageForActions = null },
            containerColor = FbSurfaceElevated,
            shape = RoundedCornerShape(16.dp),
            title = {
                Text("Message Options", color = FbTextPrimary, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val snippet = activeMsg.plaintextSnippet
                    if (!snippet.isNullOrBlank()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("Group Message", snippet))
                                    Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                                    selectedMessageForActions = null
                                }
                                .padding(vertical = 12.dp, horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null, tint = FacebookBlue, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(12.dp))
                            Text("Copy text", color = FbTextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    if (activeMsg.isOutgoing && activeMsg.status == -1) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    val targetId = activeMsg.messageId
                                    selectedMessageForActions = null
                                    coroutineScope.launch {
                                        val res = groupManager.retryGroupMessage(
                                            targetId,
                                            repository.syncEngine.myDisplayName.ifBlank { "Me" }
                                        )
                                        Toast.makeText(
                                            context,
                                            if (res.isSuccess) "Message resent" else "Retry failed",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                                .padding(vertical = 12.dp, horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, tint = FacebookBlue, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(12.dp))
                            Text("Retry send", color = FacebookBlue, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                val targetId = activeMsg.messageId
                                selectedMessageForActions = null
                                coroutineScope.launch {
                                    groupManager.deleteGroupMessage(targetId)
                                    Toast.makeText(context, "Message deleted", Toast.LENGTH_SHORT).show()
                                }
                            }
                            .padding(vertical = 12.dp, horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = null, tint = FbRed, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Text("Delete for me", color = FbRed, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { selectedMessageForActions = null }) {
                    Text("Cancel", color = FbTextSecondary)
                }
            }
        )
    }

    if (showInviteDialog) {
        AlertDialog(
            onDismissRequest = { showInviteDialog = false },
            title = {
                Text(
                    text = "Invite to ${group.groupName}",
                    fontWeight = FontWeight.Bold,
                    color = FbTextPrimary
                )
            },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "Share this QR code or link with nearby peers to grant them the AES-256 group key:",
                        fontSize = 13.sp,
                        color = FbTextSecondary
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    inviteQrBitmap?.let { qr ->
                        Surface(
                            color = Color.White,
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Image(
                                bitmap = qr,
                                contentDescription = "Group Invite QR Code",
                                modifier = Modifier
                                    .size(180.dp)
                                    .padding(8.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                    }
                    Surface(
                        color = FbBackground,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = inviteUri,
                            fontSize = 10.sp,
                            color = FbTextPrimary,
                            maxLines = 3,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Group Invite", inviteUri))
                        Toast.makeText(context, "Invite copied to clipboard", Toast.LENGTH_SHORT).show()
                        showInviteDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = FacebookBlue),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Copy Link", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { showInviteDialog = false }) {
                    Text("Close", color = FbTextSecondary)
                }
            },
            containerColor = FbSurfaceElevated
        )
    }

    if (showInfoDialog) {
        AlertDialog(
            onDismissRequest = { showInfoDialog = false },
            containerColor = FbSurfaceElevated,
            title = {
                Text(
                    text = group.groupName,
                    fontWeight = FontWeight.Bold,
                    color = FbTextPrimary
                )
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (group.description.isNotBlank()) {
                        Text(
                            text = group.description,
                            fontSize = 13.sp,
                            color = FbTextSecondary
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                    }
                    Text(
                        text = "Members (${members.size})",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = FbTextPrimary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(members, key = { it.authorId }) { member ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AvatarView(seed = member.authorId, displayName = member.displayName, size = 28.dp)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = member.displayName,
                                    color = FbTextPrimary,
                                    fontSize = 13.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = member.role,
                                    color = FbTextTertiary,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(color = FbDivider, thickness = 0.5.dp)
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                showInfoDialog = false
                                showInviteDialog = true
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Share, contentDescription = null, tint = FacebookBlue, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Show Invite QR & Link", color = FacebookBlue, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                showInfoDialog = false
                                showLeaveConfirmDialog = true
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ExitToApp, contentDescription = null, tint = FbRed, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Leave & Delete Group", color = FbRed, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showInfoDialog = false }) {
                    Text("Close", color = FbTextSecondary)
                }
            }
        )
    }

    if (showLeaveConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showLeaveConfirmDialog = false },
            containerColor = FbSurfaceElevated,
            title = {
                Text("Leave & Delete Group?", fontWeight = FontWeight.Bold, color = FbTextPrimary)
            },
            text = {
                Text(
                    text = "This removes \"${group.groupName}\", its member list, and all local messages from this device.",
                    fontSize = 13.sp,
                    color = FbTextSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showLeaveConfirmDialog = false
                        coroutineScope.launch {
                            groupManager.leaveAndDeleteGroup(group.groupId)
                            Toast.makeText(context, "Left group", Toast.LENGTH_SHORT).show()
                            onNavigateBack()
                        }
                    }
                ) {
                    Text("Leave & Delete", color = FbRed, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showLeaveConfirmDialog = false }) {
                    Text("Cancel", color = FbTextSecondary)
                }
            }
        )
    }
}

