package me.andannn.kio.chat

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.GroupAdd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import kio.chat.domain.PasskeyItem
import kio.chat.domain.Room
import kio.chat.domain.RoomJoinRequest
import me.andannn.kio.chat.widget.JoinRoomDialog
import me.andannn.kio.chat.widget.RoomListItem
import kotlinx.coroutines.launch
import me.andannn.kio.chat.widget.CreateRoomDialog
import me.andannn.kio.chat.ui.theme.KioChatTheme
import me.andannn.kio.chat.util.LocalSnackBarController
import me.andannn.kio.chat.util.Presenter
import me.andannn.kio.chat.util.RetainedPresenter
import me.andannn.kio.chat.util.SnackBarController
import me.andannn.kio.chat.util.rememberAndSetupSnackBarHostState
import me.andannn.kio.chat.util.retainPresenter
import me.andannn.kio.chat.util.stateInRetainedModel
import me.andannn.kio.chat.widget.RoomListItemContent
import org.koin.mp.KoinPlatform.getKoin

fun EntryProviderScope<NavKey>.homeEntry(rootNavigator: RootNavigator, navigator: MainNavigator) {
    entry<MainScreen.Home> { Home(rootNavigator, navigator) }
}

private const val TAG = "ScreenHome"
@Composable
private fun retainHomeState(
    rootNavigator: RootNavigator,
    navigator: MainNavigator,
    service: ChatService = getKoin().get(),
    repository: UserRepository = getKoin().get(),
    passkeyManager: PasskeyManager = getKoin().get<PasskeyManager>(),
    snackBarController: SnackBarController = LocalSnackBarController.current,
) = retainPresenter(rootNavigator, navigator, repository, service, passkeyManager, snackBarController) {
    HomeLayoutPresenter(rootNavigator, navigator, repository, service, passkeyManager, snackBarController)
}

sealed interface HomeUiEvent {
    data class OnCreateRoom(val name: String) : HomeUiEvent
    data class OnSubmitJoinRequest(val roomId: Long) : HomeUiEvent
    data object OnJoinRequestsClick : HomeUiEvent
    data object OnLogoutClick : HomeUiEvent
    data object OnLoadPasskeys : HomeUiEvent
    data class OnAddPasskey(val activityContext: Context) : HomeUiEvent
    data class OnDeletePasskey(val activityContext: Context, val credentialId: String) : HomeUiEvent
}

private data class HomeLayoutState(
    val rooms: List<Room>,
    val requests: List<RoomJoinRequest>,
    val passkeys: List<PasskeyItem>,
    val passkeysLoading: Boolean,
    val eventSink: (HomeUiEvent) -> Unit,
)

private class HomeLayoutPresenter(
    val rootNavigator: RootNavigator,
    val navigator: MainNavigator,
    val repository: UserRepository,
    val service: ChatService,
    val passkeyManager: PasskeyManager,
    val snackBarController: SnackBarController,
) : RetainedPresenter<HomeLayoutState>() {
    private val rooms = repository.observeRooms(::handleApiError).stateInRetainedModel(emptyList())
    private val requests = repository.observeRoomJoinRequest(::handleApiError).stateInRetainedModel(emptyList())
    private var passkeys by mutableStateOf<List<PasskeyItem>>(emptyList())
    private var passkeysLoading by mutableStateOf(false)
    private var submitting = false
    private var creating = false

    context(rootNavigator: RootNavigator, snackBar: SnackBarController)
    private fun createRoom(name: String) {
        val value = name.trim()
        if (value.isEmpty() || creating) return
        creating = true
        retainedScope.launch {
            try {
                val (_, error) = service.createRoom(value)
                if (error != null) handleError(error)
            } finally {
                creating = false
            }
        }
    }

    context(rootNavigator: RootNavigator, snackBar: SnackBarController)
    private fun submitJoinRequest(roomId: Long) {
        if (roomId <= 0) return
        if (submitting) return
        submitting = true
        retainedScope.launch {
            try {
                val (_, error) = service.createRoomJoinRequest(roomId)
                if (error != null) handleError(error)
                else {
                    snackBar.showSnackBar("申请已发送，等群主同意就能加入啦。")
                }
            } finally {
                submitting = false
            }
        }
    }

    context(rootNavigator: RootNavigator, snackBar: SnackBarController)
    private fun logout() {
        retainedScope.launch {
            val (_, error) = service.logout()
            if (error != null) {
                handleError(error)
                return@launch
            }

            rootNavigator.clearTopAndGoToLogin()
        }
    }

    context(rootNavigator: RootNavigator, snackBar: SnackBarController)
    private fun loadPasskeys() {
        retainedScope.launch {
            passkeysLoading = true
            try {
                val (list, error) = service.listPasskeys()
                if (error != null) {
                    handleError(error)
                } else {
                    passkeys = list.orEmpty()
                }
            } finally {
                passkeysLoading = false
            }
        }
    }

    context(rootNavigator: RootNavigator, snackBar: SnackBarController)
    private fun addPasskey(activityContext: Context) {
        retainedScope.launch {
            when (val result = passkeyManager.createPasskey(activityContext)) {
                PasskeyResult.Success -> {
                    snackBar.showSnackBar("通行密钥绑定成功")
                    loadPasskeys()
                }
                PasskeyResult.Cancelled, PasskeyResult.NoCredential -> Unit
                is PasskeyResult.Failed -> {
                    if (result.error != null) {
                        handleError(result.error)
                    } else {
                        snackBar.showSnackBar(result.message ?: "通行密钥绑定失败")
                    }
                }
            }
        }
    }

    context(rootNavigator: RootNavigator, snackBar: SnackBarController)
    private fun deletePasskey(activityContext: Context, credentialId: String) {
        retainedScope.launch {
            val (_, error) = service.deletePasskey(credentialId)
            if (error != null) {
                handleError(error)
            } else {
                passkeyManager.removeLocalPasskey(activityContext, credentialId)
                passkeys = passkeys.filterNot { it.credentialId == credentialId }
                snackBar.showSnackBar("通行密钥已删除")
            }
        }
    }

    @Composable
    override fun present(): HomeLayoutState {
        val roomsState by rooms.collectAsStateWithLifecycle()
        val requestsState by requests.collectAsStateWithLifecycle()
        context(rootNavigator, snackBarController) {
            return HomeLayoutState(
                rooms = roomsState,
                requests = requestsState,
                passkeys = passkeys,
                passkeysLoading = passkeysLoading,
            ) { event ->
                when (event) {
                    is HomeUiEvent.OnCreateRoom -> createRoom(event.name)
                    is HomeUiEvent.OnSubmitJoinRequest -> submitJoinRequest(event.roomId)
                    HomeUiEvent.OnJoinRequestsClick -> navigator.navigateTo(MainScreen.RoomJoinRequests)
                    HomeUiEvent.OnLogoutClick -> logout()
                    HomeUiEvent.OnLoadPasskeys -> loadPasskeys()
                    is HomeUiEvent.OnAddPasskey -> addPasskey(event.activityContext)
                    is HomeUiEvent.OnDeletePasskey -> deletePasskey(event.activityContext, event.credentialId)
                }
            }
        }
    }

    private suspend fun handleApiError(error: ApiError) {
        context(rootNavigator, snackBarController) {
            handleError(error)
        }
    }
}

@Composable
private fun Home(
    rootNavigator: RootNavigator,
    navigator: MainNavigator,
    modifier: Modifier = Modifier,
    presenter: Presenter<HomeLayoutState> = retainHomeState(rootNavigator, navigator),
) {
    val state = presenter.present()
    val context = LocalContext.current
    var showJoinRoom by remember { mutableStateOf(false) }
    var showCreateRoom by remember { mutableStateOf(false) }
    var showPasskeys by remember { mutableStateOf(false) }
    HomeContent(
        rooms = state.rooms,
        pendingCount = state.requests.size,
        modifier = modifier,
        snackbarHostState = rememberAndSetupSnackBarHostState(),
        onLogout = { state.eventSink(HomeUiEvent.OnLogoutClick) },
        onShowPasskeys = {
            showPasskeys = true
            state.eventSink(HomeUiEvent.OnLoadPasskeys)
        },
        onShowRequests = { state.eventSink(HomeUiEvent.OnJoinRequestsClick) },
        onShowJoinRoom = { showJoinRoom = true },
        onShowCreateRoom = { showCreateRoom = true },
        roomItem = { room ->
            RoomListItem(navigator = navigator, room = room)
        }
    )
    if (showPasskeys) {
        PasskeyManagementDialog(
            passkeys = state.passkeys,
            loading = state.passkeysLoading,
            onAddPasskey = { state.eventSink(HomeUiEvent.OnAddPasskey(context)) },
            onDeletePasskey = { state.eventSink(HomeUiEvent.OnDeletePasskey(context, it)) },
            onDismiss = { showPasskeys = false },
        )
    }
    if (showCreateRoom) {
        CreateRoomDialog(
            onDismiss = { showCreateRoom = false },
            onSubmit = {
                showCreateRoom = false
                state.eventSink(HomeUiEvent.OnCreateRoom(it))
            },
        )
    }
    if (showJoinRoom) {
        JoinRoomDialog(
            onDismiss = { showJoinRoom = false },
            onSubmit = { roomId ->
                state.eventSink(HomeUiEvent.OnSubmitJoinRequest(roomId))
                showJoinRoom = false
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeContent(
    rooms: List<Room>,
    modifier: Modifier = Modifier,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    onLogout: () -> Unit = {},
    onShowPasskeys: () -> Unit = {},
    pendingCount: Int = 0,
    onShowRequests: () -> Unit = {},
    onShowJoinRoom: () -> Unit = {},
    onShowCreateRoom: () -> Unit = {},
    roomItem: @Composable (Room) -> Unit
) {
    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("Kio Chat") },
                actions = {
                    IconButton(onClick = onShowRequests) {
                        BadgedBox(
                            badge = {
                                if (pendingCount > 0) {
                                    Badge(
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError,
                                    ) {
                                        Text(if (pendingCount > 99) "99+" else pendingCount.toString())
                                    }
                                }
                            },
                        ) {
                            Icon(
                                Icons.Default.Notifications,
                                contentDescription = if (pendingCount > 0) "入群申请，$pendingCount 条待处理" else "入群申请",
                            )
                        }
                    }
                    IconButton(onClick = onShowPasskeys) {
                        Icon(
                            Icons.Default.Key,
                            contentDescription = "通行密钥管理",
                        )
                    }
                    TextButton(onClick = onLogout) { Text("退出登录") }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(onClick = onShowCreateRoom, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("创建聊天室")
                    }
                    OutlinedButton(onClick = onShowJoinRoom, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Outlined.GroupAdd, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("加入聊天室")
                    }
                }
            }
            if (rooms.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 64.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Forum,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text("还没有聊天室", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "加入一个房间，开始聊天吧",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                item {
                    Text(
                        "我的聊天室",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                    )
                }
                items(rooms, key = { it.id }) { room ->
                    roomItem(room)
                }
            }
        }
    }
}

@Composable
private fun PasskeyManagementDialog(
    passkeys: List<PasskeyItem>,
    loading: Boolean,
    onAddPasskey: () -> Unit,
    onDeletePasskey: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("通行密钥管理") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (loading && passkeys.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (passkeys.isEmpty()) {
                    Text(
                        "尚未绑定通行密钥，绑定后可使用指纹或锁屏密码快捷登录。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 240.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(passkeys, key = { it.credentialId }) { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.label.ifBlank { "通行密钥" },
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Text(
                                        text = item.credentialId.take(16) + "...",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = { onDeletePasskey(item.credentialId) }) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "删除通行密钥",
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAddPasskey) {
                Text("绑定通行密钥")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        },
    )
}

@Preview
@Composable
private fun HomePreview() {
    KioChatTheme(dynamicColor = false) {
        HomeContent(listOf(Room(1, "公共聊天室"), Room(2, "日常交流"))) {
            RoomListItemContent(it)
        }
    }
}
