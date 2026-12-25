package com.giracle.android.ui.login

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.giracle.android.ui.common.LimitedTextField
import com.giracle.android.ui.common.Limits
import com.giracle.android.ui.common.TestTags
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.input.rememberTextFieldState
import com.giracle.android.ui.common.PasswordField
import androidx.compose.ui.unit.dp
import com.giracle.android.data.model.ServerConfig
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.userMessage
import com.giracle.android.ui.common.rememberLocalNetworkGate
import com.giracle.android.ui.common.openAppSettings
import com.giracle.android.ui.settings.CheckboxRow
import com.giracle.android.data.net.LocalNetwork
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch

/** サーバー指定 → ログイン / 新規登録 (Web 版 routes/auth.tsx 相当) */
@Composable
fun LoginScreen() {
    val graph = LocalGraph.current
    val scope = rememberCoroutineScope()
    // ログインが切れて出てきたとき。サーバーとユーザー名を入れておく (D-186)
    val kept = androidx.compose.runtime.remember { graph.prefs.kept?.takeIf { !it.isTooOld() } }
    var url by rememberSaveable { mutableStateOf(kept?.serverUrl ?: graph.prefs.serverUrl ?: "") }
    var direct by rememberSaveable { mutableStateOf(kept?.direct ?: graph.prefs.directBackend) }
    var server by androidx.compose.runtime.remember { mutableStateOf<ServerConfig?>(null) }
    var busy by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var tab by rememberSaveable { mutableStateOf(0) }
    var username by rememberSaveable { mutableStateOf(kept?.username ?: "") }
    // 古い入力欄と同じく、画面の回転などでは残す (rememberTextFieldState は rememberSaveable で持つ)
    val passwordState = rememberTextFieldState()
    val password = passwordState.text.toString()
    var invite by rememberSaveable { mutableStateOf("") }
    var needLocalPermission by rememberSaveable { mutableStateOf(false) }
    val gate = rememberLocalNetworkGate()
    val ctx = LocalContext.current

    fun probe() {
        error = null
        if (!graph.setServer(url, direct)) { error = "URL の形式が正しくありません"; return }
        busy = true
        needLocalPermission = false
        scope.launch {
            try {
                // LAN 内のサーバーなら、Android 17 のローカルネットワーク権限を先に求める (#42、D-031)
                if (!gate.ensure(graph.endpoint.origin.host)) {
                    server = null
                    needLocalPermission = true
                    error = LocalNetwork.DENIED_MESSAGE
                    return@launch
                }
                server = graph.probeServer()
            } catch (e: Exception) {
                server = null
                error = if (e.isLimited) LIMITED_MESSAGE else e.userMessage()
            } finally { busy = false }
        }
    }

    // 保存済みの URL があれば自動で確認
    LaunchedEffect(Unit) { if (url.isNotBlank()) probe() }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Giracle", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
            if (kept != null) Text(
                when {
                    kept.expired -> "ログインの期限が切れました。"
                    kept.limited -> "短い間の通信が多すぎたため、サーバーがログインを切りました。"
                    else -> "ログインが切れました。"
                } +
                    "同じユーザーで入り直すと、書きかけのものは戻ります (別のユーザーで入ると消えます)",
                Modifier.testTag(TestTags.LOGIN_KEPT_NOTICE),
            )
            OutlinedTextField(
                value = url, onValueChange = { url = it; server = null },
                label = { Text("サーバーの URL") }, placeholder = { Text("https://chat.example.com") },
                singleLine = true, modifier = Modifier.fillMaxWidth().testTag(TestTags.LOGIN_SERVER_URL),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onGo = { probe() }),
            )
            CheckboxRow(direct, { direct = it; server = null }) {
                Text("バックエンドに直接接続する (/api を付けない・開発用)", style = MaterialTheme.typography.bodySmall)
            }
            if (server == null) {
                Button(onClick = ::probe, enabled = !busy && url.isNotBlank(), modifier = Modifier.fillMaxWidth().testTag(TestTags.LOGIN_CONNECT)) { Text("接続") }
            }
            if (busy) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (needLocalPermission) {
                TextButton(onClick = { openAppSettings(ctx) }) { Text("アプリの設定を開く") }
            }

            val s = server
            if (s != null) {
                Text(s.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (s.introduction.isNotBlank()) Text(s.introduction, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SecondaryTabRow(selectedTabIndex = tab) {
                    Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("ログイン") })
                    Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("新規登録") })
                }
                val canRegister = s.registerAvailable || s.isFirstUser
                if (tab == 1 && !canRegister) {
                    Text("このサーバーは新規登録を受け付けていません", color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    // 上限があるのは登録のときだけ
                    LimitedTextField(username, { username = it }, if (tab == 1) Limits.NAME else Int.MAX_VALUE, Modifier.fillMaxWidth().testTag(TestTags.LOGIN_USERNAME), sent = username.trim(), label = "ユーザー名")
                    PasswordField(passwordState, "パスワード (4 文字以上)", Modifier.fillMaxWidth().testTag(TestTags.LOGIN_PASSWORD))
                    val needInvite = tab == 1 && s.registerInviteOnly && !s.isFirstUser
                    if (needInvite) OutlinedTextField(invite, { invite = it }, label = { Text("招待コード") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (tab == 1 && s.isFirstUser) Text("最初のユーザーはサーバー管理者になります", style = MaterialTheme.typography.bodySmall)
                    Button(
                        onClick = {
                            error = null; busy = true
                            scope.launch {
                                try {
                                    if (tab == 0) graph.signIn(username.trim(), password)
                                    else graph.signUp(username.trim(), password, invite.trim().takeIf { needInvite })
                                } catch (e: Exception) {
                                    error = if (e.isLimited) LIMITED_MESSAGE else e.userMessage()
                                } finally { busy = false }
                            }
                        },
                        enabled = !busy && username.isNotBlank() && password.length >= 4 && (tab == 0 || Limits.fits(username.trim(), Limits.NAME)),
                        modifier = Modifier.fillMaxWidth().testTag(TestTags.LOGIN_SUBMIT),
                    ) { Text(if (tab == 0) "ログイン" else "登録してログイン") }
                }
                TextButton(onClick = { server = null }) { Text("別のサーバーに接続") }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private val Exception.isLimited get() = this is com.giracle.android.data.net.ApiException && code == 429

/** 一時的なものか、回線が登録されて解除が要るものかは、サーバーの返事では見分けられない (D-194) */
private const val LIMITED_MESSAGE = "この回線からの通信が多すぎるとして、サーバーに断られました。1 分ほど待って、もう一度試してください。" +
    "それでも続くときは、サーバーの管理者に、この回線 (IP アドレス) の制限を解いてもらう必要があるかもしれません"
