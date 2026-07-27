package com.wifichat.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wifichat.models.DisplayMessage
import com.wifichat.ui.components.ChatSidebar
import com.wifichat.ui.components.MessageBubble
import com.wifichat.ui.theme.*
import com.wifichat.viewmodel.CallType
import com.wifichat.viewmodel.ChatView
import com.wifichat.viewmodel.ChatViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(viewModel: ChatViewModel) {
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    // Image picker
    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { viewModel.sendImageMessage(it) }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet(
                    modifier = Modifier.widthIn(max = 300.dp),
                    drawerContainerColor = MaterialTheme.colorScheme.surface
                ) {
                    ChatSidebar(
                        rooms = viewModel.rooms,
                        users = viewModel.users,
                        currentView = viewModel.currentView.value,
                        unreadCounts = viewModel.unreadCounts,
                        onRoomClick = {
                            viewModel.switchToRoom(it)
                            scope.launch { drawerState.close() }
                        },
                        onDMClick = {
                            viewModel.switchToDM(it)
                            scope.launch { drawerState.close() }
                        },
                        onCreateRoom = { viewModel.createRoom(it) },
                        onLogout = {
                            viewModel.logout()
                            scope.launch { drawerState.close() }
                        },
                        onStopServerAndLogout = {
                            viewModel.stopServerAndLogout()
                            scope.launch { drawerState.close() }
                        },
                        onEmergencyWipe = {
                            viewModel.emergencyWipe()
                            scope.launch { drawerState.close() }
                        },
                        onShareLogs = {
                            viewModel.shareLogs()
                        },
                        myUsername = viewModel.myUsername.value,
                        serverAddress = viewModel.serverAddress.value,
                        meshPeerCount = viewModel.meshPeerCount.value,
                        meshReachableUsers = viewModel.meshReachableUsers.value,
                        outboxSize = viewModel.outboxSize.value
                    )
                }
            }
        ) {
            Scaffold(
                topBar = {
                    ChatTopBar(
                        currentView = viewModel.currentView.value,
                        roomUsers = viewModel.roomUsers,
                        onMenuClick = { scope.launch { drawerState.open() } },
                        onLeaveRoom = {
                            val view = viewModel.currentView.value
                            if (view is ChatView.Room) viewModel.leaveRoom(view.name)
                        },
                        onVoiceCall = {
                            val view = viewModel.currentView.value
                            if (view is ChatView.DM) viewModel.startCall(view.username, CallType.VOICE)
                        },
                        onVideoCall = {
                            val view = viewModel.currentView.value
                            if (view is ChatView.DM) viewModel.startCall(view.username, CallType.VIDEO)
                        }
                    )
                }
            ) { padding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    val currentKey = when (val v = viewModel.currentView.value) {
                        is ChatView.Room -> v.name
                        is ChatView.DM -> "dm:${v.username}"
                    }
                    val messages = viewModel.messageStore[currentKey] ?: emptyList()

                    MessageList(
                        messages = messages,
                        myUsername = viewModel.myUsername.value,
                        serverBaseUrl = viewModel.serverAddress.value
                            .replace("http://", "http://")
                            .ifEmpty {
                                "http://127.0.0.1:${viewModel.serverPort.value}"
                            },
                        modifier = Modifier.weight(1f)
                    )

                    // Typing indicator
                    TypingIndicator(
                        typingUsers = viewModel.typingUsers,
                        currentView = viewModel.currentView.value,
                        myUsername = viewModel.myUsername.value
                    )

                    // Message input
                    MessageInput(
                        onSend = { viewModel.sendMessage(it) },
                        onTyping = { viewModel.sendTyping() },
                        onAttachImage = { imagePickerLauncher.launch("image/*") }
                    )
                }
            }
        }

        // Incoming call dialog
        viewModel.incomingCall.value?.let { call ->
            IncomingCallDialog(
                callerName = call.from,
                callType = call.type,
                onAccept = { viewModel.acceptCall() },
                onReject = { viewModel.rejectCall() }
            )
        }

        // Active call overlay
        viewModel.activeCall.value?.let { call ->
            ActiveCallOverlay(
                targetName = call.target,
                callType = call.type,
                onEndCall = { viewModel.endCall() }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatTopBar(
    currentView: ChatView,
    roomUsers: Map<String, List<String>>,
    onMenuClick: () -> Unit,
    onLeaveRoom: () -> Unit,
    onVoiceCall: () -> Unit,
    onVideoCall: () -> Unit,
) {
    val title = when (currentView) {
        is ChatView.Room -> "#${currentView.name}"
        is ChatView.DM -> currentView.username
    }
    val subtitle = when (currentView) {
        is ChatView.Room -> {
            val count = roomUsers[currentView.name]?.size ?: 0
            if (count > 0) "$count members" else ""
        }
        is ChatView.DM -> "End-to-end encrypted"
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shadowElevation = 1.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onMenuClick) {
                Icon(
                    Icons.Outlined.Menu, "Menu",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }

            // Title area
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    title,
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    letterSpacing = (-0.2).sp
                )
                if (subtitle.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (currentView is ChatView.DM) {
                            Icon(
                                Icons.Outlined.Lock, null,
                                tint = Success,
                                modifier = Modifier.size(12.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                        }
                        Text(
                            subtitle,
                            fontSize = 12.sp,
                            color = if (currentView is ChatView.DM) Success
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // Actions
            if (currentView is ChatView.DM) {
                IconButton(onClick = onVoiceCall) {
                    Icon(
                        Icons.Outlined.Call, "Voice call",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                }
                IconButton(onClick = onVideoCall) {
                    Icon(
                        Icons.Outlined.Videocam, "Video call",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            if (currentView is ChatView.Room && currentView.name != "general") {
                IconButton(onClick = onLeaveRoom) {
                    Icon(
                        Icons.Outlined.ExitToApp, "Leave room",
                        tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun TypingIndicator(
    typingUsers: Map<String, Long>,
    currentView: ChatView,
    myUsername: String
) {
    val now = System.currentTimeMillis()
    val prefix = when (currentView) {
        is ChatView.Room -> currentView.name
        is ChatView.DM -> "dm:${currentView.username}"
    }
    val activeTypers = typingUsers.filter { (key, ts) ->
        key.startsWith("$prefix:") && (now - ts) < 3000
    }.map { it.key.substringAfterLast(":") }.filter { it != myUsername }

    if (activeTypers.isNotEmpty()) {
        val text = when {
            activeTypers.size == 1 -> "${activeTypers[0]} is typing\u2026"
            activeTypers.size == 2 -> "${activeTypers[0]} and ${activeTypers[1]} are typing\u2026"
            else -> "${activeTypers[0]} and ${activeTypers.size - 1} others are typing\u2026"
        }
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(Accent)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = text,
                fontSize = 12.sp,
                fontStyle = FontStyle.Italic,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                letterSpacing = 0.1.sp
            )
        }
    }
}

@Composable
private fun MessageList(
    messages: List<DisplayMessage>,
    myUsername: String,
    serverBaseUrl: String = "",
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }

    Box(modifier = modifier) {
        if (messages.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Outlined.ChatBubbleOutline,
                        contentDescription = null,
                        modifier = Modifier.size(32.dp),
                        tint = Accent.copy(alpha = 0.6f)
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    "No messages yet",
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Say something to start the conversation",
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    fontSize = 13.sp
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = 12.dp)
            ) {
                items(messages, key = { it.id }) { msg ->
                    MessageBubble(
                        message = msg,
                        isOwn = msg.from == myUsername,
                        serverBaseUrl = serverBaseUrl
                    )
                }
            }
        }

        val showScrollBtn = remember {
            derivedStateOf {
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                messages.size - lastVisible > 3
            }
        }
        if (showScrollBtn.value) {
            FloatingActionButton(
                onClick = {
                    scope.launch {
                        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
                    .size(36.dp),
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = CircleShape,
                elevation = FloatingActionButtonDefaults.elevation(
                    defaultElevation = 2.dp
                )
            ) {
                Icon(Icons.Default.KeyboardArrowDown, "Scroll to bottom", modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun MessageInput(
    onSend: (String) -> Unit,
    onTyping: () -> Unit,
    onAttachImage: () -> Unit
) {
    var text by remember { mutableStateOf("") }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        modifier = Modifier.border(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.1f),
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            // Image attachment
            IconButton(
                onClick = onAttachImage,
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    Icons.Outlined.Image, "Attach image",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
            }

            // Text field
            OutlinedTextField(
                value = text,
                onValueChange = {
                    text = it
                    onTyping()
                },
                placeholder = {
                    Text(
                        "Message\u2026",
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        fontSize = 14.sp
                    )
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(22.dp),
                singleLine = false,
                maxLines = 4,
                textStyle = LocalTextStyle.current.copy(fontSize = 14.sp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Accent.copy(alpha = 0.5f),
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.15f),
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.15f)
                )
            )

            Spacer(modifier = Modifier.width(6.dp))

            // Send button
            val hasText = text.isNotBlank()
            FloatingActionButton(
                onClick = {
                    if (hasText) {
                        onSend(text)
                        text = ""
                    }
                },
                modifier = Modifier.size(44.dp),
                containerColor = if (hasText) Accent else MaterialTheme.colorScheme.surfaceVariant,
                contentColor = if (hasText) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                shape = CircleShape,
                elevation = FloatingActionButtonDefaults.elevation(
                    defaultElevation = if (hasText) 3.dp else 0.dp,
                    pressedElevation = 6.dp
                )
            ) {
                Icon(Icons.Default.Send, "Send", modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun IncomingCallDialog(
    callerName: String,
    callType: CallType,
    onAccept: () -> Unit,
    onReject: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onReject,
        icon = {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(Accent.copy(alpha = 0.1f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (callType == CallType.VIDEO) Icons.Outlined.Videocam else Icons.Outlined.Call,
                    contentDescription = null,
                    tint = Accent,
                    modifier = Modifier.size(32.dp)
                )
            }
        },
        title = {
            Text(
                "Incoming ${if (callType == CallType.VIDEO) "Video" else "Voice"} Call",
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.3).sp
            )
        },
        text = {
            Text(
                "$callerName is calling you",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            Button(
                onClick = onAccept,
                colors = ButtonDefaults.buttonColors(containerColor = Success),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Default.Call, null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Accept", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            Button(
                onClick = onReject,
                colors = ButtonDefaults.buttonColors(containerColor = Danger),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Default.CallEnd, null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Decline", fontWeight = FontWeight.SemiBold)
            }
        },
        shape = RoundedCornerShape(24.dp)
    )
}

@Composable
private fun ActiveCallOverlay(
    targetName: String,
    callType: CallType,
    onEndCall: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(
                    Color(0xFF0F0F17),
                    Color(0xFF16161F),
                    Color(0xFF1E1040)
                ))
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // Avatar with gradient ring
            val avatarColor = getUserColor(targetName)
            Box(
                modifier = Modifier
                    .size(128.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(listOf(
                            avatarColor, avatarColor.copy(alpha = 0.4f)
                        ))
                    ),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(118.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF16161F)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        targetName.firstOrNull()?.uppercase() ?: "?",
                        color = Color.White, fontSize = 44.sp, fontWeight = FontWeight.Bold
                    )
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                targetName,
                color = Color.White,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.3).sp
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                "${if (callType == CallType.VIDEO) "Video" else "Voice"} Call",
                color = Color.White.copy(alpha = 0.5f),
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(64.dp))
            FloatingActionButton(
                onClick = onEndCall,
                modifier = Modifier.size(68.dp),
                containerColor = Danger,
                contentColor = Color.White,
                shape = CircleShape,
                elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 6.dp)
            ) {
                Icon(Icons.Default.CallEnd, "End call", modifier = Modifier.size(32.dp))
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                "End Call",
                color = Color.White.copy(alpha = 0.5f),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}
