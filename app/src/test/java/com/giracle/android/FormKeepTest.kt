package com.giracle.android

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import com.giracle.android.data.model.Channel
import com.giracle.android.data.model.ChannelRef
import com.giracle.android.data.model.Role
import com.giracle.android.data.model.RoleRef
import com.giracle.android.data.model.ServerConfig
import com.giracle.android.data.model.User
import com.giracle.android.data.model.WsFrame
import com.giracle.android.data.net.AppJson
import com.giracle.android.ui.LocalNavigator
import com.giracle.android.ui.Navigator
import com.giracle.android.ui.Screen
import com.giracle.android.ui.browser.ChannelBrowserScreen
import com.giracle.android.ui.channel.ChannelSettingsScreen
import com.giracle.android.ui.common.LocalGraph
import com.giracle.android.ui.common.LocalStore
import com.giracle.android.ui.login.LoginScreen
import com.giracle.android.ui.manage.ManageServerScreen
import com.giracle.android.ui.settings.SettingsScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 設定・管理・チャンネル作成などの入力欄で、打った文字が消えないこと (D-159)。
 * 画面を偽のサーバーで開く。作り直し (配色・文字の大きさの変更、アプリが終わらされた後) は、保存した状態を書き出して読み直し、
 * 新しい Activity に渡して起こす。
 *
 * Compose のテストの道具 (createAndroidComposeRule) は使わない。Robolectric では、ダイアログの中に `value` 式の入力欄があると
 * ダイアログの配置が終わらず、待ち合わせが 60 秒で落ちる (#167 と同じ)。代わりに、画面の処理を決まった回数だけ進めて、意味付け (semantics) を直接読む・押す
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class FormKeepTest {
    private lateinit var activity: ActivityController<ComponentActivity>
    private lateinit var screen: @Composable () -> Unit
    private lateinit var ui: CoroutineScope
    private val frames = object : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            delay(16)
            return onFrame(SystemClock.uptimeNanos())
        }
    }
    private val graph get() = ApplicationProvider.getApplicationContext<GiracleApp>().graph
    private val server = MockWebServer()
    private val nav = Navigator()
    /** 最後の作り直しで残した状態 */
    private var savedBytes = ByteArray(0)

    /** 断る要求 (パスの終わり) */
    private val refused = CopyOnWriteArrayList<String>()
    /** 開けるまで、[gated] への応答を止める */
    @Volatile private var gate = CountDownLatch(0)
    @Volatile private var gated = ""
    /** 届いた要求 (「パス 本文」) */
    private val requests = CopyOnWriteArrayList<String>()

    private fun ok(data: String) =
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"message":"ok","data":$data}""").build()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                requests += path + " " + request.body?.utf8().orEmpty()
                if (gated.isNotEmpty() && path.endsWith(gated)) gate.await(30, TimeUnit.SECONDS)
                if (refused.any { path.endsWith(it) }) return MockResponse.Builder().code(400).body("断りました").build()
                return when {
                    path.endsWith("channel/list") -> ok("""[$CHANNEL]""")
                    path.contains("channel/get-info/") -> ok(CHANNEL)
                    path.endsWith("channel/create") -> ok("""{"channelId":"new"}""")
                    path.contains("user/info/") -> ok("""{"id":"u1","name":"me","ChannelJoin":[{"channelId":"ch"}],"RoleLink":[{"roleId":"HOST"}]}""")
                    path.endsWith("server/storage-usage") -> ok("0")
                    path.contains("bot") && request.method == "GET" -> ok("""[{"id":"b1","remoteUserId":"bu","remoteUserName":"ぼっと","tokenCode":"$TOKEN"}]""")
                    path.endsWith("server/config") -> ok("""{"name":"元の名前","RegisterAvailable":true}""")
                    request.method == "GET" -> ok("[]")
                    else -> ok("{}")
                }
            }
        }
        server.start()
        graph.setServer(server.url("/").toString(), true)
        graph.store.me.value = User(id = "u1", name = "me", selfIntroduction = "元の紹介", channelJoin = listOf(ChannelRef("ch")), roleLink = listOf(RoleRef("HOST")))
        graph.store.roles.value = mapOf("HOST" to Role("HOST", "ホスト", manageServer = true), "r1" to Role("r1", "係", createdAt = "2026-12-22"))
        graph.store.channels.value = listOf(Channel("ch", "一つ目", "元の説明"))
        graph.store.serverConfig.value = ServerConfig(name = "元の名前", introduction = "元のサーバー紹介")
    }

    @After fun tearDown() {
        gate.countDown()
        activity.pause().stop().destroy()
        ui.cancel()
        server.close()
    }

    private fun show(content: @Composable () -> Unit) {
        screen = content
        start(null)
    }

    private fun start(state: Bundle?) {
        activity = Robolectric.buildActivity(ComponentActivity::class.java).create(state)
        // 既定の Recomposer の時計は最初のテストの Looper に結びついたままで、2 つ目のテストから画面が変わらない。テストごとに作る
        val recomposer = Recomposer(CoroutineScope(Handler(Looper.getMainLooper()).asCoroutineDispatcher() + frames + Job()).also { ui = it }.coroutineContext)
        ui.launch { recomposer.runRecomposeAndApplyChanges() }
        activity.get().setContent(recomposer) {
            CompositionLocalProvider(LocalGraph provides graph, LocalStore provides graph.store, LocalNavigator provides nav, content = screen)
        }
        activity.start().restoreInstanceState(state ?: Bundle()).resume().visible()
        settle()
    }

    /** 画面を作り直す。保存した状態は、アプリが終わらされたときと同じくバイト列にして読み直す */
    private fun recreate() {
        val state = Bundle()
        activity.pause().stop().saveInstanceState(state).destroy()
        ui.cancel()
        val parcel = Parcel.obtain()
        parcel.writeBundle(state)
        val bytes = parcel.marshall()
        parcel.recycle()
        savedBytes = bytes
        val copy = Parcel.obtain()
        copy.unmarshall(bytes, 0, bytes.size)
        copy.setDataPosition(0)
        start(copy.readBundle(javaClass.classLoader))
        copy.recycle()
    }

    /** 画面の時計を進めながら、別のスレッド (偽のサーバーなど) の処理も待つ */
    private fun step() {
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        Thread.sleep(10)
    }

    private fun settle() = repeat(20) { step() }

    private fun await(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "待っても: $what。届いた要求=$requests" }
            step()
        }
    }

    /** 今出ているすべての窓 (画面とダイアログ) の要素 */
    private fun nodes(): List<SemanticsNode> {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val views = global.getDeclaredField("mViews").apply { isAccessible = true }.get(global.getMethod("getInstance").invoke(null)) as List<*>
        fun roots(v: View): List<ViewRootForTest> =
            if (v is ViewRootForTest) listOf(v) else (v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { roots(g.getChildAt(it)) } }.orEmpty()
        return views.flatMap { roots(it as View) }.flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
    }

    private fun SemanticsNode.has(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true

    private fun findField(label: String) = nodes().firstOrNull { SemanticsActions.SetText in it.config && it.has(label) }
    private fun findButton(label: String) = nodes().lastOrNull { SemanticsActions.OnClick in it.config && SemanticsActions.SetText !in it.config && it.has(label) }
    private fun hasField(label: String) = findField(label) != null
    private fun text(label: String): String? = findField(label)?.config?.getOrNull(SemanticsProperties.EditableText)?.text
    private fun enabled(label: String) = findButton(label)?.let { SemanticsProperties.Disabled !in it.config } == true

    private fun type(label: String, value: String) {
        await("入力欄「$label」") { hasField(label) }
        findField(label)!!.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value))
        // パスワードの欄は伏せ字になる
        if (!label.contains("パスワード")) await("「$label」に打てる") { text(label) == value }
    }

    /** 後から開いた窓 (ダイアログ) のものを優先して押す */
    private fun click(label: String) {
        await("「$label」が押せる") { enabled(label) }
        findButton(label)!!.config[SemanticsActions.OnClick].action?.invoke()
        repeat(3) { step() }
    }

    private fun received(path: String) = requests.count { it.substringBefore(' ').endsWith(path) }
    private fun ws(signal: String, data: String) {
        runBlocking { graph.store.handle(WsFrame(signal, AppJson.parseToJsonElement(data))) }
        settle()
    }

    // ---------- 画面の作り直し ----------

    @Test fun profileSurvivesRecreation() {
        show { SettingsScreen() }
        type(INTRO, "打った紹介")
        recreate()
        assertEquals("打った紹介", text(INTRO))
    }

    @Test fun serverIntroSurvivesRecreation() {
        show { ManageServerScreen() }
        type("紹介文", "打った紹介")
        recreate()
        assertEquals("打った紹介", text("紹介文"))
    }

    @Test fun channelDescriptionSurvivesRecreation() {
        show { ChannelSettingsScreen("ch") }
        type("説明", "打った説明")
        recreate()
        assertEquals("打った説明", text("説明"))
    }

    @Test fun newChannelSurvivesRecreation() {
        show { ChannelBrowserScreen() }
        openCreateChannel()
        recreate()
        assertEquals("新しい", text("名前"))
        assertEquals("打った説明", text("説明"))
    }

    @Test fun newBotSurvivesRecreation() {
        show { SettingsScreen() }
        openCreateBot()
        recreate()
        assertEquals("打った紹介", text("紹介文"))
    }

    @Test fun botEditSurvivesRecreation() {
        show { SettingsScreen() }
        openEditBot()
        recreate()
        assertEquals("打った紹介", text(BOT_INTRO))
        // 残す状態に、一覧の Bot のトークンを入れない
        assertFalse(String(savedBytes, Charsets.UTF_16LE).contains(TOKEN) || String(savedBytes, 1, savedBytes.size - 1, Charsets.UTF_16LE).contains(TOKEN))
    }

    // ---------- タブの切り替え ----------

    @Test fun profileSurvivesTabSwitch() {
        show { SettingsScreen() }
        type(INTRO, "打った紹介")
        click("表示")
        click("プロフィール")
        settle()
        assertEquals("打った紹介", text(INTRO))
    }

    @Test fun serverIntroSurvivesTabSwitch() {
        show { ManageServerScreen() }
        type("紹介文", "打った紹介")
        click("招待")
        click("サーバー")
        settle()
        assertEquals("打った紹介", text("紹介文"))
    }

    @Test fun channelDescriptionSurvivesTabSwitch() {
        show { ChannelSettingsScreen("ch") }
        type("説明", "打った説明")
        click("メンバー")
        click("情報")
        settle()
        assertEquals("打った説明", text("説明"))
    }

    // ---------- ほかで変わった知らせ ----------

    /** 打っている間に別の人がサーバーの情報を変えても、打った文字は残る。触っていない欄は新しい値になる */
    @Test fun serverIntroSurvivesChangeByOther() {
        show { ManageServerScreen() }
        type("紹介文", "打った紹介")
        ws("server::ConfigUpdate", """{"name":"別の人の名前","introduction":"別の人の紹介"}""")
        assertEquals("打った紹介", text("紹介文"))
        assertEquals("別の人の名前", text("サーバー名"))
        // 打った文字が保存されて同じになったら、また新しい値に従う
        ws("server::ConfigUpdate", """{"name":"別の人の名前","introduction":"打った紹介"}""")
        ws("server::ConfigUpdate", """{"name":"別の人の名前","introduction":"さらに後の紹介"}""")
        assertEquals("さらに後の紹介", text("紹介文"))
    }

    /** 名前と紹介文を保存しても、下の設定で打った数字は残る (サーバーが保存を全員に知らせる) */
    @Test fun serverNumbersSurviveSavingInfo() {
        show { ManageServerScreen() }
        type(MAX_LENGTH, "1234")
        ws("server::ConfigUpdate", """{"name":"新しい名前","introduction":"元のサーバー紹介"}""")
        assertEquals("1234", text(MAX_LENGTH))
    }

    // ---------- 失敗 ----------

    @Test fun newChannelSurvivesFailure() {
        refused += "channel/create"
        show { ChannelBrowserScreen() }
        openCreateChannel()
        click("作成")
        await("届く") { received("channel/create") == 1 }
        settle()
        assertEquals("新しい", text("名前"))
        assertEquals("打った説明", text("説明"))
        assertTrue(enabled("作成"))
        // もう一度押せば作れて、閉じて開く
        refused.clear()
        click("作成")
        await("開く") { nav.current == Screen.Channel("new") }
        assertFalse(hasField("説明"))
    }

    /** 待つ間に閉じて、次のチャンネルを打ち始めたら、前の応答でそのダイアログを閉じない */
    @Test fun lateReplyDoesNotCloseReopenedDialog() {
        gated = "channel/create"
        gate = CountDownLatch(1)
        show { ChannelBrowserScreen() }
        openCreateChannel()
        click("作成")
        await("届く") { received("channel/create") == 1 }
        assertFalse(enabled("作成"))
        click("キャンセル")
        click("チャンネルを作成")
        type("説明", "次の説明")
        gate.countDown()
        await("前のチャンネルを開く") { nav.current == Screen.Channel("new") }
        assertEquals("次の説明", text("説明"))
    }

    /** チャンネル一覧と、ほかの画面を行き来できる形で開く (アプリの Root と同じ持ち方) */
    private fun showBrowserInApp() {
        nav.push(Screen.ChannelBrowser)
        show {
            val states = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            if (nav.current == Screen.ChannelBrowser) states.SaveableStateProvider("browser") { ChannelBrowserScreen() }
        }
    }

    private fun createThen(leave: () -> Unit) {
        gated = "channel/create"
        gate = CountDownLatch(1)
        openCreateChannel()
        click("作成")
        await("届く") { received("channel/create") == 1 }
        leave()
    }

    /** 作っている間に離れても、参加まで行う。見ている画面は動かさず、戻ったときに作成の窓を残さない (押すと 2 つできる。D-216) */
    @Test fun leavingWhileCreatingFinishesOnce() {
        showBrowserInApp()
        createThen { nav.push(Screen.Settings); settle() }
        gate.countDown()
        await("参加する") { received("channel/join") == 1 }
        settle()
        assertEquals(Screen.Settings, nav.current)
        nav.pop(); settle()
        await("一覧に戻る") { findButton("チャンネルを作成") != null }
        assertFalse(hasField("説明"))
        assertEquals(1, received("channel/create"))
    }

    /** 応答の前に戻ったら、まだ押せない。応答が来たら閉じる */
    @Test fun returningWhileCreatingCannotSendTwice() {
        showBrowserInApp()
        createThen { nav.push(Screen.Settings); settle(); nav.pop(); settle() }
        assertEquals("新しい", text("名前"))
        assertFalse(enabled("作成"))
        gate.countDown()
        await("閉じる") { !hasField("説明") }
        assertEquals(1, received("channel/create"))
    }

    /** 離れている間に失敗したら知らせる。戻ると打った文字が残っていて、押し直せる */
    @Test fun failureWhileAwayKeepsForm() {
        refused += "channel/create"
        showBrowserInApp()
        createThen { nav.push(Screen.Settings); settle() }
        gate.countDown()
        await("知らせる") { org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == "作成できませんでした: 断りました" }
        nav.pop(); settle()
        assertEquals("新しい", text("名前"))
        assertTrue(enabled("作成"))
    }

    /** 途中でログアウトしたら、続き (参加) を次の人のログインで送らない */
    @Test fun logoutWhileCreatingStopsTheRest() {
        showBrowserInApp()
        createThen { runBlocking { graph.signOut() } }
        gate.countDown()
        settle()
        assertEquals(0, received("channel/join"))
        assertEquals(Screen.ChannelBrowser, nav.current)
    }

    @Test fun newBotSurvivesFailure() {
        refused += "/bot"
        show { SettingsScreen() }
        openCreateBot()
        click("作成")
        await("届く") { received("/bot") == 1 }
        settle()
        assertEquals("打った紹介", text("紹介文"))
    }

    @Test fun botEditSurvivesFailure() {
        refused += "/bot"
        show { SettingsScreen() }
        openEditBot()
        click("保存")
        await("届く") { received("/bot") == 1 }
        settle()
        assertEquals("打った紹介", text(BOT_INTRO))
    }

    @Test fun roleEditSurvivesFailure() {
        refused += "role/update"
        show { ManageServerScreen() }
        click("ロール")
        click("係")
        type("名前 (2 文字以上)", "打った名前")
        click("保存")
        await("届く") { received("role/update") == 1 }
        settle()
        assertEquals("打った名前", text("名前 (2 文字以上)"))
    }

    @Test fun passwordSurvivesFailure() {
        refused += "user/change-password"
        show { SettingsScreen() }
        click("パスワードを変更")
        listOf("現在のパスワード", "新しいパスワード (4 文字以上)", "新しいパスワード (確認)").forEach { type(it, "pass1234") }
        click("変更")
        await("届く") { received("user/change-password") == 1 }
        settle()
        assertTrue(hasField("現在のパスワード"))
        assertTrue(enabled("変更"))
    }

    // ---------- 長さの上限 (D-192) ----------

    /** 上限を超えたら押せず、何文字まで減らせばよいかが出る。数え方はサーバーと同じ UTF-16 で、前後の空白は除いて送るので数えない */
    private fun checkLimit(field: String, button: String, max: Int) {
        val emoji = "\uD83D\uDE00".repeat(max / 2)
        type(field, emoji + "a")
        await("「$button」が押せなくなる") { !enabled(button) }
        assertTrue(findField(field)!!.has("$max 文字までです (今は ${max + 1} 文字)"))
        type(field, " $emoji ")
        await("「$button」が押せる") { enabled(button) }
        assertFalse(findField(field)!!.has("$max 文字までです (今は ${max + 2} 文字)"))
    }

    @Test fun namesStopAtServerLimit() {
        show { SettingsScreen() }
        checkLimit("名前", "プロフィールを保存", 64)
        type(INTRO, "x".repeat(129))
        await("保存が押せなくなる") { !enabled("プロフィールを保存") }
    }

    @Test fun channelNamesStopAtServerLimit() {
        show { ChannelSettingsScreen("ch") }
        checkLimit("名前", "名前と説明を保存", 64)
    }

    @Test fun newChannelNameStopsAtServerLimit() {
        show { ChannelBrowserScreen() }
        openCreateChannel()
        checkLimit("名前", "作成", 64)
    }

    @Test fun newRoleNameStopsAtServerLimit() {
        show { ManageServerScreen() }
        click("ロール")
        checkLimit("新しいロール名", "作成", 64)
    }

    @Test fun newBotNameStopsAtServerLimit() {
        show { SettingsScreen() }
        openCreateBot()
        checkLimit("名前 (32 文字まで)", "作成", 32)
    }

    /** サーバーは、編集では 1 文字の名前を断る。前は、変えたつもりの名前が黙って捨てられていた */
    @Test fun botRenameNeedsTwoCharacters() {
        show { SettingsScreen() }
        openEditBot()
        type(BOT_NAME, "a")
        await("保存が押せなくなる") { !enabled("保存") }
        type(BOT_NAME, "ab")
        click("保存")
        await("届く") { requests.any { it.contains("\"name\":\"ab\"") } }
    }

    /** 上限があるのは登録のときだけ。前から長い名前の人も、ログインはできる */
    @Test fun signUpNameStopsAtServerLimitButSignInDoesNot() {
        show { LoginScreen() }
        type("ユーザー名", "x".repeat(65))
        type("パスワード (4 文字以上)", "pass1234")
        await("ログインが押せる") { nodes().count { it.has("ログイン") && SemanticsActions.OnClick in it.config } == 2 && enabled("ログイン") }
        click("新規登録")
        await("登録が押せなくなる") { findButton("登録してログイン") != null && !enabled("登録してログイン") }
        type("ユーザー名", "x".repeat(64))
        await("登録が押せる") { enabled("登録してログイン") }
    }

    @Test fun inviteUsesAreSentAsServerExpects() {
        show { ManageServerScreen() }
        click("招待")
        type("招待コード", "code1")
        click("作成")
        await("無制限は -1 で送る") { requests.any { it.contains("\"inviteCode\":\"code1\",\"maxUsage\":-1") } }
        type("招待コード", "code2")
        for (bad in listOf("0", "10000", "99999999999")) {
            type(USES, bad)
            await("$bad では押せない") { !enabled("作成") }
        }
        type(USES, "9999")
        click("作成")
        await("届く") { requests.any { it.contains("\"inviteCode\":\"code2\",\"maxUsage\":9999") } }
    }

    @Test fun botFilterStopsAtServerLimit() {
        show { ManageServerScreen() }
        click("Bot")
        val field = "Bot 名で絞り込み"
        type(field, "x".repeat(100))
        await("届く") { received("bot/all") == 2 }
        type(field, "x".repeat(101))
        settle()
        assertTrue(findField(field)!!.has("100 文字までです (今は 101 文字)"))
        assertEquals("超えた語では聞かない", 2, received("bot/all"))
    }

    private fun openCreateChannel() {
        click("チャンネルを作成")
        type("名前", "新しい")
        type("説明", "打った説明")
    }

    private fun openBotTab() {
        click("Bot")
        settle()
    }

    private fun openCreateBot() {
        openBotTab()
        click("Bot を作成")
        type("名前 (32 文字まで)", "新しいぼっと")
        type("紹介文", "打った紹介")
    }

    private fun openEditBot() {
        openBotTab()
        click("ぼっと を編集")
        type(BOT_INTRO, "打った紹介")
    }

    private companion object {
        const val CHANNEL = """{"id":"ch","name":"一つ目","description":"元の説明"}"""
        const val TOKEN = "bot-token-value"
        const val INTRO = "自己紹介 (128 文字まで)"
        const val BOT_INTRO = "紹介文 (空なら変更しない)"
        const val BOT_NAME = "名前 (2 文字以上。変更すると再承認が必要)"
        const val USES = "最大使用回数 (空なら無制限)"
        const val MAX_LENGTH = "メッセージ最大文字数"
    }
}
