package com.giracle.e2e

import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.File
import java.util.regex.Pattern

/**
 * 配布版 APK をエミュレータで外から操作して、通しで確かめる (#12)。
 *
 * 引数 (am instrument -e):
 *   appPackage  確かめるアプリ (既定 io.github.u1an28.giracle.kotlin)
 *   server      端末から見たサーバー (既定 http://localhost:3333。CI は adb reverse で手元のサーバーにつなぐ)
 *   adminUser / adminPass  サーバーの管理者 (既定 admin / password123)
 *   lanServer   端末から LAN のアドレスで見たサーバー (CI は http://10.0.2.2:3333)。無ければ、それを使う確認を飛ばす。
 *               adb reverse の localhost は端末の通信網を通らないので、電波を切る確認 (#37) と
 *               Android 17 のローカルネットワーク権限の確認 (#42) はこちらを使う
 *   uxServer / uxNet  よく使う作業の測定 (uxTasks) でアプリがつなぐサーバーと、ログに付ける回線の名前
 *               (既定 server / fast。e2e-run.sh が遅延の中継を通した遅い回線 (slow) でも測る。D-046)。
 *               very_slow のときだけ、極端に遅い回線での読み込みの見え方 (slowLoad、D-093) を測る
 *   upgradePhase  上書き更新の確認 (upgradeBefore / upgradeAfter、D-075 の 3) の段階 (before / after)。無ければその 2 つを飛ばす
 *   prevVersion  上書きする前の版の名前 (ログに付けるだけ)
 *   updateVersion  新しい版の確認 (#147) の偽の応答が返す版。指定したときだけ、ホームに知らせが出ることを確かめる
 *   pushUrgency  setup のときだけ、待機中のプッシュの遅れを測る準備 (pushUrgencySetup、D-102) をする
 *
 * 1 つの流れにしてあるのは、ログイン → チャンネル → 背面 → 設定 と、前の段階の状態を引き継ぐため。
 * 各段階の画面を [shots] に保存する (CI が取り出して成果物にする)。
 */
@RunWith(AndroidJUnit4::class)
class ReleaseAppTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val device = UiDevice.getInstance(instr)
    private val pkg = args.getString("appPackage") ?: "io.github.u1an28.giracle.kotlin"
    private val server = args.getString("server") ?: "http://localhost:3333"
    private val lanServer = args.getString("lanServer")
    /** よく使う作業を測るときにつなぐサーバーと、その回線の名前 (e2e-run.sh が遅い回線でも測る。D-046) */
    private val uxServer = args.getString("uxServer") ?: server
    private val uxNet = args.getString("uxNet") ?: "fast"
    private val adminUser = args.getString("adminUser") ?: "admin"
    private val adminPass = args.getString("adminPass") ?: "password123"
    private val upgradePhase = args.getString("upgradePhase")
    private val prevVersion = args.getString("prevVersion") ?: "?"
    private val updateVersion = args.getString("updateVersion")
    private val shots = File(instr.targetContext.getExternalFilesDir(null), "screenshots").apply { mkdirs() }
    private var suffix = System.currentTimeMillis().toString().takeLast(6)
    /** 上書き更新の確認で、前の段階 (upgradeBefore) から引き継ぐもの (チャンネルと識別子)。確認用 APK は入れ直さないので、その中に置く */
    private val upgradeState = File(instr.context.filesDir, "upgrade-state.txt")

    @get:Rule val testName = TestName()

    private val admin = ServerApi(server)
    private val bob = ServerApi(server)
    private lateinit var channelId: String
    private var step = 0

    @Before fun setUp() {
        // 前のテストが通知欄を開いたまま失敗しても、次のテストの画面を覆わないよう閉じる (巻き添えの失敗を防ぐ)
        runCatching { shell("cmd statusbar collapse"); device.pressHome() }
        if (testName.methodName.startsWith("upgrade")) {
            assumeTrue("upgradePhase の指定が無い", upgradePhase != null && lanServer != null)
            if (testName.methodName == "upgradeAfter") {
                // 前の段階で作ったチャンネルを使う (ここでは作らない)
                admin.signIn(adminUser, adminPass)
                val (id, sfx) = upgradeState.readText().trim().split(" ")
                channelId = id
                suffix = sfx
                return
            }
        }
        // 管理者で招待コードを作り、相手役 (bob) を登録する。確認用のチャンネルを作り、2 人とも参加する
        admin.signIn(adminUser, adminPass)
        val invite = "e2e$suffix"
        admin.createInvite(invite, 2)
        bob.signUp("bob$suffix", "pass1234", invite)
        bob.signIn("bob$suffix", "pass1234")
        channelId = admin.createChannel("e2e$suffix", "配布版の確認用 (自動で消す)")
        runCatching { admin.joinChannel(channelId) } // 作成者が自動で参加する版もあるので失敗は無視する
        bob.joinChannel(channelId)
    }

    @After fun tearDown() {
        shot("last")
        // 上書き更新の確認の前半が通ったときは、後半 (upgradeAfter) が同じチャンネルを使うので消さない
        if (testName.methodName == "upgradeBefore" && upgradeState.exists()) return
        runCatching { admin.deleteChannel(channelId) }
    }

    @Test fun releaseBuildWorksEndToEnd() {
        // 1〜3. まっさらな状態から起動し、ログインして通知の権限を許可する
        freshLogin()

        // 3b. 新しい版の知らせ (#147、D-086、D-146)。R8 を通した配布版で、偽の応答 (e2e-run.sh) の JSON を読めて、ホームに出る。
        //     ここでは閉じない (チャンネルの画面にも出ること・起動し直して前回のチャンネルが開いたときにも出ることを、続けて見る)
        if (updateVersion != null) {
            val notice = wait(res("home.update_notice"), 20_000, "新しい版の知らせ (ホーム)")
            // 押せる行は文字をまとめて持つことがあるので、行そのものと中の要素の両方を見る
            val text = (listOf(notice.text) + notice.findObjects(By.textContains("v$updateVersion")).map { it.text })
                .firstOrNull { it?.contains("v$updateVersion") == true }
            if (text == null) fail("新しい版の知らせに v$updateVersion が出ていない")
            shot("update_notice")
        }

        // 4. チャンネルを開く
        findScrolling(res("home.channel:$channelId"), "確認用チャンネル").click()
        wait(res("screen.channel"), 10_000, "チャンネル画面")

        // 4b. 新しい版の知らせは、どの画面でも一番上に出る (Root の 1 か所。tag はホームと同じ)。チャンネルの画面でも出て、
        //     アプリを止めて起動し直し、前回のチャンネルが開いたときにも出る (#282、D-146)。チャンネルで閉じると、ホームに戻っても出ない
        if (updateVersion != null) {
            wait(res("home.update_notice"), 10_000, "新しい版の知らせ (チャンネル)")
            shot("update_notice_channel")
            device.pressHome()
            SystemClock.sleep(1_000)
            shell("am force-stop $pkg")
            launch()
            wait(res("screen.channel"), 20_000, "起動し直して開いた前回のチャンネル")
            wait(res("home.update_notice"), 20_000, "起動し直した後の新しい版の知らせ (チャンネル)")
            shot("update_notice_relaunch")
            wait(res("home.update_dismiss"), 5_000, "知らせを閉じるボタン (チャンネル)").click()
            if (!device.wait(Until.gone(res("home.update_notice")), 5_000)) fail("閉じた新しい版の知らせが消えない (チャンネル)")
            device.pressBack()
            wait(res("screen.home"), 10_000, "ホーム画面に戻る")
            wait(res("home.channel:$channelId"), 10_000, "ホームのチャンネルの行")
            if (device.findObject(res("home.update_notice")) != null) fail("チャンネルで閉じた新しい版の知らせが、ホームに残っている")
            Log.i(TAG, "E2E-RESULT update_notice=done")
            findScrolling(res("home.channel:$channelId"), "確認用チャンネル").click()
            wait(res("screen.channel"), 10_000, "チャンネル画面")
        }

        // 5. 送信: 画面に出て、サーバーにも届いている
        val sent = "送信テスト $suffix"
        wait(res("composer.input"), 10_000, "入力欄").apply { click(); text = sent }
        clickSendChecked(sent)
        // 入力欄の文字に当たらないよう、メッセージの一覧の中だけで探す (入力欄に残ったままでも通っていた)
        wait(res("channel.messages").hasDescendant(By.textContains(sent)), 15_000, "自分の送信 (一覧の中)")
        waitServerSend(sent)
        shot("sent")

        // 6. 受信 (WebSocket): 相手の送信が、取り直さずに画面に出る
        val received = "受信テスト $suffix"
        bob.send(channelId, received)
        wait(By.textContains(received), 15_000, "相手の送信の受信 (WebSocket)")
        shot("received")

        // 6b. リアクション (#20): 長押し → 絵文字ピッカーで 🥳 を付け、もう一度押して外す。サーバーにも反映される
        val receivedId = admin.recent(channelId).first { it.content == received }.id
        wait(res("channel.message:$receivedId"), 5_000, "受信したメッセージ").longClick()
        wait(res("message_actions.emoji_picker"), 5_000, "操作シートのリアクションボタン").click()
        wait(res("emoji_picker.search"), 5_000, "絵文字の検索欄").text = "hooray"
        wait(res("emoji_picker.item:hooray"), 10_000, "絵文字ピッカーの 🥳").click()
        val chip = res("channel.reaction:$receivedId:hooray")
        wait(chip, 15_000, "付けたリアクション (WebSocket で反映)")
        waitFor("サーバーにリアクションが付く") { admin.recent(channelId).first { it.id == receivedId }.reactions["hooray"] == 1 }
        shot("reacted")
        wait(chip, 5_000, "リアクション").click()
        if (!device.wait(Until.gone(chip), 15_000)) fail("押したリアクションが外れない")
        waitFor("サーバーのリアクションが外れる") { admin.recent(channelId).first { it.id == receivedId }.reactions["hooray"] == null }

        // 6b2. 本文の一部を選ぶ (#305、D-163): 長押し → 「一部だけ」→ 文字を長押しすると、Android のメニューが出てコピーできる。
        //      JVM のテストでは Android のメニュー (別の窓) が出ないので、ここで確かめる。コピーしたものは入力欄に貼って読む
        wait(res("channel.message:$receivedId"), 5_000, "受信したメッセージ").longClick()
        wait(res("message_actions.select_text"), 5_000, "「一部だけ」").click()
        wait(res("select_text.body"), 5_000, "範囲を選ぶ窓の本文").longClick()
        val copy = wait(By.text(Pattern.compile("Copy|コピー")), 10_000, "選んだ文字に出る Android のメニューのコピー")
        // ほかに何が並んだか (すべて選択・共有・ほかのアプリの項目) は、端末に入っているもので変わるので記録だけ
        val menuItems = generateSequence(copy) { it.parent }.last().findObjects(By.clickable(true)).map { it.text ?: it.contentDescription ?: it.findObject(By.textContains(""))?.text }
        Log.i(TAG, "E2E-RESULT select_text_menu=$menuItems")
        shot("select_text")
        copy.click()
        // メニューはコピーを済ませてから閉じる (Compose 1.13.1 の原文)。待たずに戻ると、端末が重いとき、コピーより先に窓が閉じる (PR #314 の API 37)
        if (!device.wait(Until.gone(By.text(Pattern.compile("Copy|コピー"))), 5_000)) fail("コピーを押しても、選んだ文字のメニューが閉じない")
        device.pressBack()
        if (!device.wait(Until.gone(res("select_text.body")), 5_000)) fail("範囲を選ぶ窓が戻るで閉じない")
        wait(res("composer.input"), 5_000, "入力欄").click()
        device.pressKeyCode(android.view.KeyEvent.KEYCODE_PASTE)
        var pasted: String? = null
        waitFor("選んでコピーした文字が貼れる", 5_000) { pasted = device.findObject(res("composer.input"))?.text; !pasted.isNullOrBlank() && received.contains(pasted!!.trim()) }
        Log.i(TAG, "E2E-RESULT select_text=done pasted=$pasted")
        wait(res("composer.input"), 5_000, "入力欄").text = ""
        assertAlive("本文の一部のコピーの後")

        // 6b3. 本文の URL がリンクになる (D-169)。正規表現の \b などの意味は、JVM と Android (ICU) で違い、JVM のテストでは見つからない。
        //      拾った範囲も見るため、読み上げ用の文字に付いた URL を読む。1 行目は比べるための、空白の後ろの URL
        val base = "https://example.invalid/$suffix"
        val links = listOf("$base/space", "$base/hiragana", "$base/katakana", "$base/kanji?a=1&b=2", "$base/kagi")
        bob.send(channelId, "空白 ${links[0]} の後\n詳細は${links[1]}を見て\nリンクー${links[2]}、次\n資料${links[3]}。\n「${links[4]}」\nabchttps://example.invalid/no")
        wait(By.textContains(links[4]), 15_000, "URL の入ったメッセージ")
        var found = emptyList<String>()
        val until = SystemClock.uptimeMillis() + 5_000
        while (found != links && SystemClock.uptimeMillis() < until) { found = urlsInText(links[4]); SystemClock.sleep(200) }
        Log.i(TAG, "E2E-RESULT url_links=$found")
        shot("url_links")
        assertEquals("本文の URL のうち、リンクになったもの", links, found)

        // 6c. 他のアプリからの共有 (#4) で、画像と文書ファイルを送る。送り先はホームで選ぶ。
        //     アップロード (#20)、画像の読み込みと表示 (Coil。R8 後)、ファイルの表示まで確かめる
        val png = "e2e-$suffix.png"
        val txt = "e2e-$suffix.txt"
        writeShareFiles(png, txt)
        startShare("共有テスト $suffix", png, txt)
        wait(res("home.share_banner"), 15_000, "共有の送り先を選ぶ案内 (ホーム)")
        shot("share_home")
        findScrolling(res("home.channel:$channelId"), "確認用チャンネル (共有の送り先)").click()
        wait(res("screen.channel"), 10_000, "共有の送り先のチャンネル画面")
        waitFor("添付のアップロードが終わり、送信できるようになる", 30_000) { device.findObject(res("composer.send"))?.isEnabled == true }
        shot("share_composer")
        wait(res("composer.send"), 5_000, "送信ボタン").click()
        var sharedMsg: ServerApi.Msg? = null
        waitFor("サーバーに共有の投稿 (添付 2 つと本文) が届く", 20_000) {
            sharedMsg = admin.recent(channelId).firstOrNull { it.content.contains("共有テスト $suffix") && it.files.size == 2 }
            sharedMsg != null
        }
        // 選んだ順 (画像、文書) に並ぶ。画像は縮める手間があるので、並行して送ると後ろになりやすい (#324、D-174)
        assertTrue("添付が選んだ順に並んでいない: ${sharedMsg!!.files}", sharedMsg!!.files.first().second.startsWith("image/"))
        val imageId = sharedMsg!!.files.first { it.second.startsWith("image/") }.first
        wait(res("channel.image_loaded:$imageId"), 30_000, "送った画像の読み込みと表示")
        wait(By.text(txt), 10_000, "送った文書ファイルの表示")
        shot("shared")
        assertAlive("共有の投稿の後")

        // 6b. 画像を押すと全画面で開き、戻るで閉じる (配布版で、拡大用の大きさの読み込みが落ちないこと)
        wait(res("channel.image_loaded:$imageId"), 5_000, "送った画像").click()
        wait(res("channel.image_viewer"), 10_000, "画像の全画面表示")
        SystemClock.sleep(1_500) // 大きい方の読み込みを待つ
        shot("image_viewer")
        assertAlive("画像の全画面表示")
        device.pressBack()
        waitFor("画像の全画面表示が閉じる", 5_000) { device.findObject(res("channel.image_viewer")) == null }

        // 7. 背面に回して戻る: 背面の間の投稿が戻ったときに取り直され、その後の投稿も WebSocket で届く
        device.pressHome()
        SystemClock.sleep(5_000) // 背面では切断する設定 (常時接続 OFF) なので、切断を待つ
        assertAlive("背面に回した後")
        val whileAway = "背面中の投稿 $suffix"
        bob.send(channelId, whileAway)
        SystemClock.sleep(2_000)
        launch()
        wait(res("screen.channel"), 15_000, "戻ったときのチャンネル画面")
        wait(By.textContains(whileAway), 20_000, "背面の間の投稿 (再接続後の取り直し)")
        val afterReturn = "復帰後の投稿 $suffix"
        bob.send(channelId, afterReturn)
        wait(By.textContains(afterReturn), 15_000, "戻った後の受信 (再接続した WebSocket)")
        shot("resumed")

        // 8. 常時接続 (前面サービス) を ON にしても落ちない。背面でも接続が保たれ、メンションが通知される
        hideKeyboard()
        device.pressBack()
        wait(res("screen.home"), 10_000, "ホーム画面に戻る")
        wait(res("home.settings"), 5_000, "設定ボタン").click()
        wait(res("screen.settings"), 10_000, "設定画面")
        wait(By.text("通知"), 5_000, "通知タブ").click()
        val keep = res("settings.keep_connection")
        findScrolling(keep, "常時接続の設定").let { it.checkableSelfOrChild() ?: it }.click()
        waitFor("常時接続の設定が ON になる") { device.findObject(keep)?.checkableSelfOrChild()?.isChecked == true }
        shot("keep_connection")
        waitFor("前面サービスが動く", 15_000) { shell("dumpsys activity services $pkg").contains("isForeground=true") }
        assertAlive("常時接続を ON にした後")
        recordMemory("fg")

        device.pressHome()
        SystemClock.sleep(5_000)
        assertAlive("常時接続のまま背面に回した後")
        assertTrue("背面で前面サービスが止まった", shell("dumpsys activity services $pkg").contains("isForeground=true"))
        // 見える画面が無く前面サービスだけのプロセスは、Android 18 でメモリの限度の対象になる (D-148)
        recordMemory("bg")
        val mention = "通知テスト @<${admin.userId}> $suffix"
        bob.send(channelId, mention)
        device.openNotification()
        // 通知の本文はメンションを名前に置き換えるので、末尾の識別子だけで探す
        val n = device.wait(Until.findObject(By.textContains("通知テスト")), 20_000)
        shot("notification")
        if (n == null) fail("常時接続で背面にいるときのメンションが通知されない")
        device.pressBack()
        assertAlive("通知を受けた後")
        recordMemory("bg_after_notify")

        // 9. プッシュ通知 (D-019): ログイン後に自動で有効になり (配信アプリが無いので Google Play 開発者サービス経由)、
        //    アプリのプロセスが無い状態でも、サーバーの Web Push が FCM 経由で届いて通知になる
        launch()
        wait(res("screen.settings"), 10_000, "設定画面に戻る")
        wait(By.text("通知"), 5_000, "通知タブ").click()
        findScrolling(keep, "常時接続の設定").let { it.checkableSelfOrChild() ?: it }.click()
        waitFor("常時接続の設定が OFF になる") { device.findObject(keep)?.checkableSelfOrChild()?.isChecked == false }
        waitFor("前面サービスが止まる", 15_000) { !shell("dumpsys activity services $pkg").contains("isForeground=true") }
        val status = res("settings.push_status")
        findScrolling(status, "プッシュ通知の状態")
        // 有効になった経路 (auto: 自動の登録とそのやり直し、button: ボタン) と、アプリが登録をやり直した回数を残す (#93、D-077)。
        // 登録の失敗は、Google Play 開発者サービスの準備が済んでいないとき (AUTHENTICATION_FAILED) に起きる
        var via = "auto"
        if (!pushEnabled(status, 60_000)) {
            // 自動の登録 (やり直しを含む) で済んでいなければ、ボタンで登録する
            Log.w(TAG, "自動では有効になっていない: " + device.findObject(status)?.text)
            via = "button"
            findScrolling(res("settings.push_enable"), "プッシュ通知の有効化ボタン").click()
            if (!pushEnabled(status, 90_000)) {
                shot("push_status")
                Log.i(TAG, "E2E-RESULT push enabled=false failures=${pushFailures()}")
                fail("プッシュ通知が有効にならない: " + device.findObject(status)?.text)
            }
        }
        Log.i(TAG, "E2E-RESULT push enabled=true via=$via failures=${pushFailures()}")
        Log.i(TAG, "プッシュ通知の状態: " + device.findObject(status)?.text)
        shot("push_enabled")

        device.pressHome()
        SystemClock.sleep(3_000)
        // 背面のプロセスを終わらせる (利用者がアプリを使っていない間に OS が終わらせるのと同じ状態)
        shell("am kill $pkg")
        val killed = runCatching { waitFor("背面のプロセスが終わる", 10_000) { shell("pidof $pkg").isBlank() } }.isSuccess
        Log.i(TAG, "プロセスを終わらせた: $killed")
        val pushText = "プッシュテスト @<${admin.userId}> $suffix"
        bob.send(channelId, pushText, listOf(uploadPhoto()))
        device.openNotification()
        val pn = device.wait(Until.findObject(By.textContains("プッシュテスト")), 60_000)
        shot("push_notification")
        if (pn == null) {
            // 手がかり: アプリの通知の一覧と、アプリのプロセスがあるか
            Log.w(TAG, "notifications:\n" + shell("dumpsys notification --noredact").lines().filter { pkg in it || "android.title" in it || "android.text" in it }.take(40).joinToString("\n"))
            device.pressBack()
            fail("プッシュ通知が届かない (プロセスを終わらせた: $killed、今のプロセス: ${shell("pidof $pkg").trim()})")
        }
        // プッシュで起きたプロセスが、文を出した後に写真を取り終えて差し替える (D-189)
        assertPhotoInShade("push")
        device.pressBack()
    }

    /**
     * 待機 (Doze) 中のプッシュの遅れを急ぎ度ごとに測る準備 (#192、D-102、push-urgency.yml)。
     * ログインしてプッシュ通知を有効にし、ホームに戻る。送ることと測ることは push-urgency.sh (ランナー) がする。
     * pushUrgency=setup のときだけ動く
     */
    @Test fun pushUrgencySetup() {
        assumeTrue("pushUrgency=setup ではない", args.getString("pushUrgency") == "setup")
        freshLogin()
        wait(res("home.settings"), 5_000, "設定ボタン").click()
        wait(res("screen.settings"), 10_000, "設定画面")
        wait(By.text("通知"), 5_000, "通知タブ").click()
        val status = res("settings.push_status")
        findScrolling(status, "プッシュ通知の状態")
        var via = "auto"
        if (!pushEnabled(status, 60_000)) {
            via = "button"
            findScrolling(res("settings.push_enable"), "プッシュ通知の有効化ボタン").click()
            if (!pushEnabled(status, 90_000)) {
                shot("push_status")
                Log.i(TAG, "E2E-RESULT push_urgency_setup enabled=false failures=${pushFailures()}")
                fail("プッシュ通知が有効にならない: " + device.findObject(status)?.text)
            }
        }
        Log.i(TAG, "E2E-RESULT push_urgency_setup enabled=true via=$via failures=${pushFailures()}")
        device.pressHome()
    }

    /**
     * 主な画面のアクセシビリティを ATF で調べ、見つかった問題を数える (D-143、[A11yScan])。a11y=scan のときだけ動く。
     * 数えるだけで失敗にはしない。画面への移動に失敗したときは、その画面を飛ばして印 (a11y_skip) を残し、次の画面へ進む。
     * 暗い配色・大きい文字 (端末の設定。e2e-run.sh が変えてから動かす) でも回し、結果の行に a11yVariant の名前を入れる
     */
    @Test fun accessibilityScan() {
        assumeTrue("a11y=scan ではない", args.getString("a11y") == "scan")
        val variant = args.getString("a11yVariant") ?: "base"
        val scan = A11yScan(instr, pkg, shots, variant)
        // 一覧と受信箱に中身があるように、相手の投稿 (メンション付き) を置いておく
        bob.send(channelId, "アクセシビリティの確認 $suffix")
        bob.send(channelId, "メンション @<${admin.userId}> $suffix")
        // 1 回の上限 (D-208)。過ぎたら残りの画面は開かずに飛ばし、数えられなかったと残す (ふだんは 45〜60 秒)
        val deadline = SystemClock.uptimeMillis() + A11Y_SCAN_LIMIT_MS
        fun at(screen: String, go: () -> Unit) {
            runCatching {
                check(SystemClock.uptimeMillis() < deadline) { "上限の ${A11Y_SCAN_LIMIT_MS / 1000} 秒を過ぎた" }
                go(); SystemClock.sleep(800); scan.scan(screen)
            }
                .onFailure { Log.w(TAG, "E2E-RESULT a11y_skip variant=$variant screen=$screen error=${it.message?.take(120)?.visible()}") }
        }
        fun backTo(sel: BySelector, what: String) {
            if (SystemClock.uptimeMillis() >= deadline) return
            hideKeyboard()
            // 着いているのに押すとアプリを出てしまい、残りの画面が全部空振りする (D-208)。押した後は着くのを待ってから次を決める
            clearNodeCache()
            var there = device.findObject(sel) != null
            repeat(3) {
                if (there) return@repeat
                if (device.currentPackageName != pkg) {
                    Log.w(TAG, "E2E-RESULT a11y_relaunch variant=$variant to=$what front=${device.currentPackageName}")
                    launch()
                } else {
                    device.pressBack()
                }
                val end = SystemClock.uptimeMillis() + 2_000
                while (!there && SystemClock.uptimeMillis() < end) {
                    clearNodeCache()
                    there = device.findObject(sel) != null
                    if (!there) SystemClock.sleep(100)
                }
            }
            if (!there) wait(sel, 2_000, what)
        }

        shell("pm clear $pkg")
        launch()
        at("login_server") { wait(res("login.server_url"), 30_000, "ログイン画面") }
        at("login_credentials") {
            device.findObject(res("login.server_url")).text = server
            wait(res("login.connect"), 5_000, "接続ボタン").click()
            wait(res("login.username"), 30_000, "ユーザー名の欄")
            hideKeyboard()
        }
        device.findObject(res("login.username")).text = adminUser
        wait(res("login.password"), 5_000, "パスワード欄").text = adminPass
        hideKeyboard()
        wait(res("login.submit"), 5_000, "ログインボタン").click()
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            if (device.wait(Until.findObject(ALLOW_BUTTON), 20_000) != null) clickAllowSettled()
        }
        at("home") { wait(res("screen.home"), 20_000, "ホーム画面") }

        at("channel") {
            findScrolling(res("home.channel:$channelId"), "確認用チャンネル").click()
            wait(res("channel.messages").hasDescendant(By.textContains("メンション")), 15_000, "チャンネルの一覧")
            hideKeyboard()
        }
        at("composer_typing") {
            wait(res("composer.input"), 5_000, "入力欄").apply { click(); text = "入力中 $suffix" }
        }
        hideKeyboard()
        runCatching { device.findObject(res("composer.input"))?.text = "" }
        at("message_actions") {
            val id = admin.recent(channelId).first { it.content.startsWith("アクセシビリティの確認") }.id
            wait(res("channel.message:$id"), 5_000, "相手のメッセージ").longClick()
            wait(res("message_actions"), 5_000, "操作シート")
        }
        at("emoji_picker") {
            wait(res("message_actions.emoji_picker"), 5_000, "リアクションボタン").click()
            wait(res("emoji_picker"), 5_000, "絵文字ピッカー")
        }
        runCatching { backTo(res("screen.channel"), "チャンネル画面に戻る") }
        at("channel_settings") {
            wait(By.desc("チャンネル情報"), 5_000, "チャンネル情報ボタン").click()
            wait(res("screen.channel_settings"), 10_000, "チャンネル設定")
        }
        runCatching { backTo(res("screen.home"), "ホームに戻る") }

        // ホームから行ける画面。それぞれ開いて調べ、ホームに戻る
        listOf(
            Triple("inbox", "home.inbox", "screen.inbox"),
            Triple("search", "home.search", "screen.search"),
            Triple("channel_browser", "home.channel_browser", "screen.channel_browser"),
            Triple("members", "home.members", "screen.members"),
            Triple("manage_server", "home.manage_server", "screen.manage_server"),
        ).forEach { (screen, button, target) ->
            at(screen) {
                findScrolling(res(button), "ホームの $button").click()
                wait(res(target), 10_000, screen)
                hideKeyboard()
            }
            runCatching { backTo(res("screen.home"), "ホームに戻る") }
        }

        at("settings_profile") {
            wait(res("home.settings"), 5_000, "設定ボタン").click()
            wait(res("screen.settings"), 10_000, "設定画面")
        }
        listOf("表示", "チャット", "通知", "セッション", "Bot", "このアプリ").forEach { tab ->
            at("settings_$tab") { wait(By.text(tab), 5_000, "設定の $tab タブ").click() }
        }
        Log.i(TAG, "E2E-RESULT a11y_test=done variant=$variant sdk=${android.os.Build.VERSION.SDK_INT}")
    }

    /**
     * 1. 起動 (まっさらな状態から)。R8 で必要なものが消えていれば、ここかログインで落ちる
     * 2. サーバーを指定してログイン
     * 3. 通知の権限の確認 (Android 13 以上)。許可しても落ちないこと
     */
    private fun freshLogin(url: String = server, prev: Boolean = false) {
        fun r(tag: String) = if (prev) prevRes(tag) else res(tag)
        shell("pm clear $pkg")
        // LAN のアドレスのサーバーは、Android 17 以上ではローカルネットワークの権限が要る (#42)。確認画面は別のテストで確かめるので、先に許可しておく
        if ("localhost" !in url && android.os.Build.VERSION.SDK_INT >= 37) shell("pm grant $pkg android.permission.ACCESS_LOCAL_NETWORK")
        launch()
        // 起動したばかりの端末では、pm clear の後始末 (強制停止) が遅れて、いま起動したアプリを止めることがある (API 35 で見た)。
        // その記録があるときだけ、起動し直す (アプリが自分で落ちたのを隠さない)
        SystemClock.sleep(1_500)
        if (shell("pidof $pkg").isBlank() && "stop $pkg due to clearApplicationUserData" in shell("logcat -d -s ActivityManager:I")) {
            Log.i(TAG, "E2E-RESULT relaunched_after_clear")
            launch()
        }
        val field = wait(r("login.server_url"), 30_000, "ログイン画面")
        shot("launch")
        field.text = url
        wait(r("login.connect"), 5_000, "接続ボタン").click()
        wait(r("login.username"), 30_000, "サーバー情報の取得 (login.username)").text = adminUser
        wait(r("login.password"), 5_000, "パスワード欄").text = adminPass
        hideKeyboard() // ボタンを隠さないように
        wait(r("login.submit"), 5_000, "ログインボタン").click()
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            if (device.wait(Until.findObject(ALLOW_BUTTON), 20_000) == null) fail("通知の権限の確認画面が出ない")
            shot("permission")
            if (!clickAllowSettled()) fail("通知の権限の確認画面を閉じられない")
        }
        wait(r("screen.home"), 20_000, "ホーム画面")
        assertAlive("通知の権限を許可した後")
        shot("home")
    }

    /**
     * 添付のファイルと写真を「ダウンロード」へ保存できる (D-180)。ファイルが端末に置かれ、中身の大きさが合うところまで見る。
     * Android 9 以前は保存に許可が要るので、API 26・28 でも流す (e2e.yml の手動実行の api と test)
     */
    @Test fun savesAttachments() {
        val api = android.os.Build.VERSION.SDK_INT
        val txt = "save-$suffix.txt"
        val png = "save-$suffix.png"
        val txtBytes = ByteArray(5_000) { 'a'.code.toByte() }
        val pngBytes = java.io.ByteArrayOutputStream().also {
            android.graphics.Bitmap.createBitmap(320, 240, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        val txtId = bob.upload(channelId, txt, "text/plain", txtBytes)
        bob.send(channelId, "文書 $suffix", listOf(txtId))
        val pngId = bob.upload(channelId, png, "image/png", pngBytes)
        bob.send(channelId, "写真 $suffix", listOf(pngId))

        freshLogin()
        findScrolling(res("home.channel:$channelId"), "確認用チャンネル").click()
        wait(res("channel.image_loaded:$pngId"), 20_000, "写真")

        val pressFile = { wait(By.desc("ダウンロード"), 5_000, "ダウンロードのボタン").click() }
        val storage = shell("dumpsys package $pkg").lines().map { it.trim() }.filter { "EXTERNAL_STORAGE" in it }.distinct()
        Log.i(TAG, "E2E-RESULT save_permission api=$api $storage")
        val old = api <= 28
        if (old) {
            // 断ると保存せずに知らせ、もう一度押すとまた尋ねる
            val toast = toastOf { pressFile(); wait(DENY_BUTTON, 10_000, "保存の許可の確認画面"); shot("save_permission"); clickAllowSettled(DENY_BUTTON) }
            assertEquals("断ったときの知らせ", "許可が無いので、保存しませんでした", toast)
            pressFile()
            wait(ALLOW_BUTTON, 10_000, "2 回目の保存の許可の確認画面")
        } else {
            assertTrue("Android 10 以降で、ストレージの許可を求めている: $storage", storage.isEmpty())
        }
        // 許可すると、押し直さなくても保存が始まる
        val file = save("file", txt, txtBytes.size) { if (old) clickAllowSettled() else pressFile() }
        // 写真は、サーバーが WebP に作り直すので大きさは比べない。名前の拡張子も中身に合わせて保存される (D-185)
        val webp = "save-$suffix.webp"
        wait(res("channel.image_loaded:$pngId"), 5_000, "写真").click()
        val photo = save("photo", webp, null) { wait(By.desc("保存"), 5_000, "写真の保存のボタン").click() }
        // Android が後から拡張子を足す (「….png.webp」) のは保存のすぐ後なので、少し待ってから名前を見る
        SystemClock.sleep(2_000)
        val names = (downloaded("save-$suffix")).map { it.substringAfterLast('/') }.sorted()
        Log.i(TAG, "E2E-RESULT save_names api=$api $names")
        downloaded("save-$suffix").forEach { shell("rm -f $it") }
        assertEquals("保存した名前", listOf(txt, webp), names)
        assertTrue("保存できない (API $api): file=$file photo=$photo", file && photo)

        if (old) {
            // 「今後表示しない」で断ると、確認画面はもう出ない。設定を開く案内を出す
            // 読み取り (一緒に許可される) が残っていると、同じ組なので尋ねずに許可される。取り消すとアプリは止められる
            shell("pm revoke $pkg android.permission.READ_EXTERNAL_STORAGE")
            shell("pm revoke $pkg android.permission.WRITE_EXTERNAL_STORAGE")
            launch()
            wait(res("channel.image_loaded:$pngId"), 20_000, "起動し直した後の写真")
            pressFile()
            wait(DENY_BUTTON, 10_000, "取り消した後の許可の確認画面")
            if (device.findObject(DO_NOT_ASK) == null) {
                clickAllowSettled(DENY_BUTTON)
                pressFile()
            }
            wait(DO_NOT_ASK, 10_000, "「今後表示しない」").click()
            clickAllowSettled(DENY_BUTTON)
            wait(By.text("設定を開く"), 10_000, "設定を開く案内")
            shot("save_refused")
            wait(By.text("閉じる"), 5_000, "案内を閉じるボタン").click()
            pressFile()
            wait(By.text("設定を開く"), 10_000, "もう一度押したときの案内").click()
            if (!pollUntil(10_000) { device.currentPackageName == "com.android.settings" }) fail("アプリの設定が開かない: ${device.currentPackageName}")
            shot("save_settings")
        }
        Log.i(TAG, "E2E-RESULT save_test=done api=$api")
    }

    /** 添付のファイルを押すと、ほかのアプリで開く。開けるアプリが無ければ「ダウンロード」へ保存する (D-181) */
    @Test fun opensAttachment() {
        val api = android.os.Build.VERSION.SDK_INT
        // サーバーが受け取る種類のうち、エミュレータに開けるアプリが無さそうなものを使う
        val bytes = ByteArray(300_000) { 'a'.code.toByte() }
        val openId = bob.upload(channelId, "open-$suffix.7z", OpenedFileActivity.TYPE, bytes)
        bob.send(channelId, "開けるもの $suffix", listOf(openId))
        val other = "none-$suffix.bz2"
        val otherId = bob.upload(channelId, other, "application/x-bzip2", bytes)
        bob.send(channelId, "開けないもの $suffix", listOf(otherId))

        freshLogin()
        findScrolling(res("home.channel:$channelId"), "確認用チャンネル").click()
        wait(res("channel.file:$openId"), 20_000, "ファイルの行").click()
        val text = wait(By.textStartsWith(OpenedFileActivity.PREFIX), 20_000, "開いた先のアプリ").text
        shot("opened")
        assertEquals("${OpenedFileActivity.PREFIX} size=${bytes.size} type=${OpenedFileActivity.TYPE}", text)
        device.pressBack()
        wait(res("screen.channel"), 10_000, "戻ったチャンネル画面")

        val fallback = if (api > 28) save("unopenable", other, bytes.size) { wait(res("channel.file:$otherId"), 10_000, "開けないファイルの行").click() } else true
        downloaded(other).forEach { shell("rm -f $it") }
        assertTrue("開けるアプリが無いとき、保存されない", fallback)
        Log.i(TAG, "E2E-RESULT open_test=done api=$api")
    }

    /** 写真の発言は、通知に写真が出る (D-189)。アプリは背面で、常時接続で受ける (プッシュの道は releaseBuildWorksEndToEnd) */
    @Test fun showsPhotoInNotification() {
        freshLogin()
        wait(res("home.settings"), 5_000, "設定ボタン").click()
        wait(res("screen.settings"), 10_000, "設定画面")
        wait(By.text("通知"), 5_000, "通知タブ").click()
        val keep = res("settings.keep_connection")
        findScrolling(keep, "常時接続の設定").let { it.checkableSelfOrChild() ?: it }.click()
        waitFor("前面サービスが動く", 15_000) { shell("dumpsys activity services $pkg").contains("isForeground=true") }
        device.pressHome()
        SystemClock.sleep(3_000)
        bob.send(channelId, "写真の通知 @<${admin.userId}> $suffix", listOf(uploadPhoto()))
        device.openNotification()
        wait(By.textContains("写真の通知"), 20_000, "写真の発言の通知")
        assertPhotoInShade("ws")
        device.pressBack()
        assertAlive("写真の通知の後")
    }

    /** 通知欄で見分けられる、赤紫一色の写真を上げる */
    private fun uploadPhoto(): String = bob.upload(
        channelId, "notice-$suffix.png", "image/png",
        java.io.ByteArrayOutputStream().also {
            android.graphics.Bitmap.createBitmap(1200, 800, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.MAGENTA) }
                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray(),
    )

    /** 開いてある通知欄に [uploadPhoto] の写真が描かれるまで待つ。画面の赤紫の点の割合で見る */
    private fun assertPhotoInShade(route: String) {
        var share = 0.0
        val t0 = SystemClock.uptimeMillis()
        val ok = pollUntil(20_000) {
            val b = instr.uiAutomation.takeScreenshot() ?: return@pollUntil false
            val soft = b.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            var hit = 0
            var all = 0
            for (y in 0 until soft.height step 8) for (x in 0 until soft.width step 8) {
                val c = soft.getPixel(x, y)
                all++
                if (android.graphics.Color.red(c) > 200 && android.graphics.Color.blue(c) > 200 && android.graphics.Color.green(c) < 80) hit++
            }
            share = hit.toDouble() / all
            // 通知が開いた形なら写真は大きく出る (約 0.11)。畳んだ形では右端に小さく出る (約 0.004)。どちらで出るかは Android が決める
            share > 0.002
        }
        shot("notification_photo_$route")
        Log.i(TAG, "E2E-RESULT notification_photo route=$route api=${android.os.Build.VERSION.SDK_INT} shown=$ok share=%.4f wait=${SystemClock.uptimeMillis() - t0}".format(share))
        if (!ok) {
            Log.w(TAG, "notifications:\n" + shell("dumpsys notification --noredact").lines().filter { pkg in it || "android.messages" in it || "uri" in it }.take(40).joinToString("\n"))
            dumpUi("通知に写真が無い")
            fail("通知に写真が出ない ($route)")
        }
    }

    /** [action] をして、アプリが出した知らせ (トースト) の文字を返す。出なければ null */
    private fun toastOf(action: () -> Unit): String? {
        var toast: String? = null
        var failure: Throwable? = null
        runCatching {
            instr.uiAutomation.executeAndWaitForEvent(
                { runCatching(action).onFailure { failure = it } },
                { e ->
                    val hit = e.eventType == android.view.accessibility.AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                        e.packageName == pkg && e.className?.contains("Toast") == true
                    if (hit) toast = e.text.firstOrNull()?.toString()
                    hit
                },
                5_000,
            )
        }.onFailure { Log.i(TAG, "トーストが出ない: ${it.javaClass.simpleName}: ${it.message}") }
        failure?.let { throw it }
        return toast
    }

    /**
     * 「ダウンロード」にある、[name] で始まるファイル。名前と中身の種類が食い違うと、Android は保存した後で
     * 「….png.webp」のように拡張子を足す (MediaProvider。API 35 で見た)。足された名前も見つける
     */
    private fun downloaded(name: String): List<String> =
        shell("find /sdcard/Download -name $name*").lines().map { it.trim() }.filter { it.startsWith("/sdcard/Download/$name") }

    /** [press] で保存を始め、端末の「ダウンロード」に [name] が置かれたかを返す ([size] があれば大きさも見る)。出た知らせ (トースト) も記録する */
    private fun save(kind: String, name: String, size: Int?, press: () -> Unit): Boolean {
        val toast = toastOf(press)
        shot("save_$kind")
        var got: Int? = null
        var path: String? = null
        val saved = pollUntil(20_000) {
            path = downloaded(name).firstOrNull()
            got = path?.let { shell("stat -c %s $it").trim().toIntOrNull() }
            if (size == null) (got ?: 0) > 0 else got == size
        }
        Log.i(TAG, "E2E-RESULT save kind=$kind api=${android.os.Build.VERSION.SDK_INT} saved=$saved size=$got path=$path toast=$toast")
        return saved
    }

    /**
     * よく使う作業 (docs/UI_PRINCIPLES.md の 1 章と 9 章、D-046) の手数と時間を測り、ログに出す。
     * 手数は利用者がする操作 (押す・長押し・すべらせる・戻る) の回数。文字の入力は数えない。
     * 時間は、最後の操作から、終わりの状態の要素が画面に出るまで (エミュレータなので、前の実行との比較だけに使う)。
     * 結果は「E2E-RESULT ux net=... task=... taps=... ms=...」の行。e2e-run.sh が CI のログにまとめて出す。
     */
    @Test fun uxTasks() {
        // 準備: A は既読 25 件の後に未読 20 件、B は 10 件 (1 件目に検索の語)
        val chB = admin.createChannel("e2eB$suffix", "配布版の確認用 (自動で消す)")
        try {
            runCatching { admin.joinChannel(chB) }
            bob.joinChannel(chB)
            repeat(25) { bob.send(channelId, "既読%02d-$suffix".format(it + 1)) }
            admin.updateReadTime(channelId, admin.recent(channelId).first().createdAt)
            SystemClock.sleep(50) // 既読の最後と未読の始まりの時刻が同じにならないように
            repeat(20) { bob.send(channelId, "未読%02d-$suffix".format(it + 1)) }
            val findWord = "uxfind$suffix"
            bob.send(chB, "B01-$suffix $findWord")
            for (i in 2..10) bob.send(chB, "B%02d-$suffix".format(i))
            val firstUnread = admin.recent(channelId).first { it.content == "未読01-$suffix" }.id
            val bFirst = admin.recent(chB).first { it.content.startsWith("B01-$suffix") }.id

            logRoundTrip()
            freshLogin(uxServer)

            // 読む: ホームの未読のチャンネルを開き、未読の始まりが見える
            UxTask("read_unread").run {
                tap(findScrolling(res("home.channel:$channelId"), "チャンネル A"))
                done(By.textContains("未読01-$suffix"))
            }
            shot("ux_read_unread")

            // 未読の始まりへ戻る (C-5): 上 (古い側) へ読み進めて未読の始まりが隠れた後、ボタンで戻る
            val list = wait(res("channel.messages"), 5_000, "メッセージの一覧")
            repeat(3) { list.scroll(Direction.UP, 1.0f) }
            waitFor("未読の始まりが画面の外に出る", 5_000) { device.findObject(By.textContains("未読01-$suffix")) == null }
            UxTask("back_to_unread").run {
                tap(wait(res("channel.jump_unread"), 5_000, "「未読の始まりへ」のボタン"))
                done(By.textContains("未読01-$suffix"))
            }

            // 返す: 未読の始まりのメッセージを右へすべらせて返信する (すべらせる → 送信の 2 手)。終わりは、送った返信が画面に見えること
            val reply = "返信-$suffix"
            val replyTask = UxTask("reply")
            replyTask.run {
                swipeRight(wait(res("channel.message:$firstUnread"), 5_000, "未読の始まりのメッセージ"))
                wait(res("composer.reply"), 5_000, "返信先の表示")
                // 返信を選ぶと入力欄にフォーカスが移る (D-119。以前はここで入力欄を押していた = 3 手)。押さずに、フォーカスを確かめる
                waitFor("返信を選んだら入力欄にフォーカスが移る", 5_000) { device.findObject(res("composer.input"))?.isFocused == true }
                // キーボードが出たかは、端末の記録を見るだけで判定にしない (出方は端末の IME による。CI のログで読む)
                Log.i(TAG, "E2E-RESULT ux net=$uxNet task=reply_ime " +
                    device.executeShellCommand("dumpsys input_method").lines().filter { "mInputShown" in it || "mImeWindowVis" in it || "isInputShown" in it }
                        .joinToString(" | ") { it.trim() })
                wait(res("composer.input"), 5_000, "入力欄").text = reply
                tap(wait(res("composer.send"), 5_000, "送信ボタン"))
                // 読んでいる途中で返しても、送った返信が画面に見える (#58、D-051。以前は一番下に出て見えなかった)。
                // メッセージの一覧の中だけを探す (一覧の外の入力欄などに残った本文に一致させないため。#57)
                done(By.res("channel.messages").hasDescendant(By.textContains(reply)), timeoutMs = 8_000)
            }
            logSendBreakdown(replyTask)
            waitFor("サーバーに返信が届く") { admin.recentTexts(channelId).contains(reply) }
            shot("ux_reply")

            // 切り替える (初めて開く): チャンネル → ホーム → B。B の最新が見える
            hideKeyboard()
            UxTask("switch_first").run {
                back()
                tap(findScrolling(res("home.channel:$chB"), "チャンネル B"))
                done(By.textContains("B10-$suffix"))
            }
            // 切り替える (一度開いた A に戻る)。A の最新 (自分の返信) が見える
            UxTask("switch_again").run {
                back()
                tap(findScrolling(res("home.channel:$channelId"), "チャンネル A"))
                done(By.textContains(reply))
            }

            // 上を読んでいる間に届くと「最新へ」のボタンに出て、押すと届いたものが見える (D-164)
            val below = "下の新着-$suffix"
            wait(res("channel.messages"), 5_000, "メッセージの一覧").scroll(Direction.UP, 1.0f)
            bob.send(channelId, below)
            wait(By.descContains("最新へ。新着"), 15_000, "「最新へ」のボタンの新着")
            assertTrue("上を読んでいるのに、届いたものが見えている", device.findObject(By.textContains(below)) == null)
            shot("ux_new_below")
            wait(res("channel.jump_latest"), 5_000, "「最新へ」のボタン").click()
            wait(By.textContains(below), 10_000, "押した後の、届いたもの")

            // 切り替える (つなぎ直した後に、一度開いた B へ)。背面に回すと接続を切る設定 (常時接続 OFF) なので、
            // 戻るとつなぎ直して読み込み直す (docs/UI_PRINCIPLES.md の C-2)
            // 端末の時刻 (エポック秒)。この時刻より後に、再同期の終わりのログが出るのを待つ
            val since = device.executeShellCommand("date +%s").trim()
            device.pressHome()
            SystemClock.sleep(5_000)
            launch()
            wait(res("screen.channel"), 15_000, "戻ったときのチャンネル画面")
            val ping = "再接続確認-$suffix"
            bob.send(channelId, ping)
            wait(By.textContains(ping), 20_000, "戻った後の受信 (つなぎ直した WebSocket)")
            // つなぎ直しの後の再同期 (読み込み直し) が終わるのを、アプリのログで待つ。
            // 以前は 3 秒だけ待っており、遅い回線では再同期が終わる前に B を開いて、つなぎ直す前の状態を測っていた (#57)
            val waitFrom = SystemClock.uptimeMillis()
            waitFor("つなぎ直した後の再同期が終わる (GiracleSync)", 30_000) { resyncedSince(since) }
            Log.i(TAG, "E2E-RESULT ux net=$uxNet task=resync_wait ms=${SystemClock.uptimeMillis() - waitFrom}")
            UxTask("switch_after_reconnect").run {
                back()
                tap(findScrolling(res("home.channel:$chB"), "チャンネル B"))
                done(By.textContains("B10-$suffix"))
            }
            shot("ux_switch_after_reconnect")

            // 自分宛てを拾う: B にいる間に A でメンションされる。ホーム → 通知 → その行で、メンションが見える
            val mention = "メンション-$suffix @<${admin.userId}>"
            bob.send(channelId, mention)
            val mentionId = admin.recent(channelId).first { it.content == mention }.id
            device.pressBack()
            wait(res("screen.home"), 10_000, "ホーム画面")
            SystemClock.sleep(2_000) // 通知 (受信箱) への反映を待つ
            UxTask("inbox").run {
                tap(wait(res("home.inbox"), 5_000, "通知の行"))
                tap(wait(res("inbox.item:$mentionId"), 15_000, "通知の一覧のメンション"))
                done(res("channel.message:$mentionId"))
            }
            shot("ux_inbox")

            // 探す: ホーム → 検索 → 語を入れて検索 → 結果を開くと、そのメッセージが見える
            // 通知の一覧から開いたチャンネルは、通知の一覧の上に積まれるので、戻るは 2 回
            device.pressBack()
            wait(res("screen.inbox"), 10_000, "通知の一覧に戻る")
            device.pressBack()
            wait(res("screen.home"), 10_000, "ホーム画面")
            // 開いたら入力欄にフォーカスがあり (押さずに打てる)、打つのを止めたら検索が走る (D-098)。
            // 時間は語を入れた時点から測る (検索を押す手が無くなった代わりに、打ち止めの待ち 300ms が入る)
            UxTask("search").run {
                tap(wait(res("home.search"), 5_000, "検索ボタン"))
                val input = wait(res("search.input"), 5_000, "検索の入力欄")
                waitFor("検索の入力欄にフォーカスがある", 5_000) { device.findObject(res("search.input"))?.isFocused == true }
                type(input, findWord)
                part("search_results", res("search.result:$bFirst"))
                tap(wait(res("search.result:$bFirst"), 5_000, "検索の結果"))
                done(res("channel.message:$bFirst"))
            }
            shot("ux_search")
            // 添付のアップロードが済む前に送信を押し、すぐチャンネルを離れても、1 回だけ、本文と添付がそろって届く (D-173)。
            // 済む前に押せたかは回線と端末の速さによるので、判定にせず記録に出す (waited)
            val early = "先に送信-$suffix"
            val png = "early-$suffix.png"
            val txt = "early-$suffix.txt"
            writeShareFiles(png, txt)
            File(File(instr.context.cacheDir, "share"), txt).writeText("0123456789abcdef".repeat(25_000)) // 400KB (サーバーの上限は 512KB)
            val earlySince = logcatClock()
            startShare(early, png, txt)
            wait(res("home.share_banner"), 15_000, "共有の送り先を選ぶ案内 (ホーム)")
            findScrolling(res("home.channel:$channelId"), "チャンネル A (共有の送り先)").click()
            waitFor("アップロードを待たずに送信を押せる", 15_000) { device.findObject(res("composer.send"))?.isEnabled == true }
            wait(res("composer.send"), 5_000, "送信ボタン").click()
            shot("ux_early_send")
            hideKeyboard()
            device.pressBack()
            wait(res("screen.home"), 10_000, "ホーム画面 (送っている間に離れる)")
            waitFor("サーバーに、先に送信を押した投稿が届く", 60_000) { admin.recent(channelId).any { it.content.contains(early) } }
            SystemClock.sleep(3_000) // 二重に届くなら、この間に届く
            val got = admin.recent(channelId).filter { it.content.contains(early) }
            assertEquals("先に送信を押した投稿の数", 1, got.size)
            assertEquals("先に送信を押した投稿の添付の数", 2, got[0].files.size)
            val waited = device.executeShellCommand("logcat -d -s GiracleSend:I").lines().any { "wait_upload" in it && it.take(18) >= earlySince }
            Log.i(TAG, "E2E-RESULT ux net=$uxNet task=early_send waited=$waited")
            assertAlive("よく使う作業の測定の後")
            Log.i(TAG, "E2E-RESULT ux_test=done net=$uxNet sdk=${android.os.Build.VERSION.SDK_INT}")
        } finally {
            runCatching { admin.deleteChannel(chB) }
        }
    }

    /**
     * 端末から [uxServer] への往復時間を 5 回測ってログに出す。遅い回線 (e2e-run.sh の遅延の中継) が
     * 実際に効いているかを、作業の時間とは別に確かめるため (#57)。新しい接続を毎回張る
     */
    private fun logRoundTrip() {
        val ms = (1..5).map {
            val t = SystemClock.uptimeMillis()
            runCatching {
                val c = java.net.URL("${uxServer.trimEnd('/')}/api/server/config").openConnection() as java.net.HttpURLConnection
                c.setRequestProperty("Connection", "close")
                c.connectTimeout = 10_000
                c.readTimeout = 10_000
                c.inputStream.use { it.readBytes() }
                c.disconnect()
            }.fold({ SystemClock.uptimeMillis() - t }, { -1L })
        }
        Log.i(TAG, "E2E-RESULT ux net=$uxNet task=round_trip ms=${ms.sorted()[2]} all=$ms")
    }

    /**
     * 端末の時刻 [since] (エポック秒) より後に、アプリが再同期を終えたか (ChatStore.resync が終わりに出すログ)。
     * 行数で比べるとログのリングバッファが回ったときに数え違えるので、時刻で区切る。
     * 500ms ごとに呼ぶので、[shell] を通さず (問い合わせのたびにデバッグ行を残さず) に問い合わせる
     */
    private fun resyncedSince(since: String): Boolean =
        device.executeShellCommand("logcat -d -s GiracleSync:I -T $since.000").lines().any { "resync:" in it }

    /**
     * 送信を押してから返信が見えるまでの内訳 (#70)。アプリの記録 (SendTrace、タグ GiraclePerf) と e2e の時刻を、
     * 端末共通の uptimeMillis で並べる。値はすべて e2e が送信を押した時刻からの ms。無い区切りは -1。
     * - input: アプリが押されたと受け取るまで (click の注入を含む)。click: UiObject2.click() が戻るまで
     * - http_body: 送信の HTTP の応答の本文を IO で読み終えた (通信の終わり)。parsed: 解析が終わった (Default)。
     *   main: 呼んだ側 (メインスレッド) に戻った。http: 一覧に足した後、画面に送信の終わりを知らせる直前。ws: WebSocket で自分の送信が届いた。in_list: 画面の一覧に載り、送る動きを始めた
     * - scroll: 送る動きの終わり (cancelled は取り消された時刻)。frame: その次の描画。found: e2e が見つけた
     * - row_local: 仮のもの (D-071) の行を初めて組み立てた。effect_start: 送ったものへ動かす効果が最初に動いた (どちらも D-078。2 回目以降は GiraclePerf の行を見る)
     */
    private fun logSendBreakdown(task: UxTask) {
        val t0 = task.lastAt
        val phases = mutableMapOf<String, Long>()
        val detail = mutableMapOf<String, String>()
        val re = Regex("send phase=(\\w+) t=(\\d+)(.*)")
        // 近くへ動かすときは、動きの途中で返信が見つかる。送る動きの終わり (frame か scroll_cancelled) が出るまで読み直す (上限 3 秒)
        val end = SystemClock.uptimeMillis() + 3_000
        do {
            phases.clear()
            detail.clear()
            device.executeShellCommand("logcat -d -s $PERF_TAG:I").lines().forEach { line ->
                val m = re.find(line) ?: return@forEach
                val t = m.groupValues[2].toLong()
                // 送信を押す前 (前の送信) の記録は使わない。同じ区切りが複数あれば最初のもの
                if (t >= t0 && m.groupValues[1] !in phases) {
                    phases[m.groupValues[1]] = t
                    detail[m.groupValues[1]] = m.groupValues[3].trim()
                }
            }
            val settled = "frame" in phases || "scroll_cancelled" in phases
            if (!settled) SystemClock.sleep(100)
        } while (!settled && SystemClock.uptimeMillis() < end)
        fun at(p: String) = phases[p]?.let { it - t0 } ?: -1
        Log.i(TAG, "E2E-RESULT ux net=$uxNet task=reply_breakdown input=${at("tap")} click=${task.lastClickMs} " +
            "http_body=${at("http_body")} parsed=${at("parsed")} main=${at("main_resumed")} http=${at("http_done")} ws=${at("ws_arrived")} in_list=${at("in_list")} scroll=${at("scroll_done")} " +
            "cancelled=${at("scroll_cancelled")} frame=${at("frame")} found=${task.foundAt - t0} " +
            "row_local=${at("row_local")} effect_start=${at("effect_start")}")
        Log.i(TAG, "E2E-RESULT ux net=$uxNet task=reply_detail in_list=[${detail["in_list"]}] " +
            "scroll=[${detail["scroll_done"] ?: detail["scroll_cancelled"]}] frame=[${detail["frame"]}]")
    }

    /** 1 つの作業の手数と時間を数える ([uxTasks]) */
    private inner class UxTask(private val name: String) {
        private var taps = 0
        private var last = 0L
        /** 最後の「押す」で UiObject2.click() にかかった時間 (#70。e2e 側の待ちを分けるため) */
        var lastClickMs = 0L
            private set
        /** 終わりの状態の要素が見つかった時刻 (uptimeMillis。[lastAt] と同じ時計) */
        var foundAt = 0L
            private set
        /** 最後の操作の時刻 (uptimeMillis) */
        val lastAt get() = last

        private fun mark() { taps++; last = SystemClock.uptimeMillis() }
        fun tap(o: UiObject2) {
            mark()
            o.click()
            lastClickMs = SystemClock.uptimeMillis() - last
        }
        fun back() { mark(); device.pressBack() }
        /** 文字を入れる。手数には数えないが、時間はここから測る (入力の後に操作が無い作業のため) */
        fun type(o: UiObject2, text: String) { o.text = text; last = SystemClock.uptimeMillis() }

        /** 左端の「戻る」の操作と取り合わないよう、要素の 3 割の位置から右へすべらせる */
        fun swipeRight(o: UiObject2) {
            val b = o.visibleBounds
            val y = b.centerY()
            mark()
            device.swipe(b.left + b.width() * 3 / 10, y, b.left + b.width() * 8 / 10, y, 20)
        }

        /** 作業の途中の区切り ([label]) として、要素が出るまでの時間と、ここまでの手数を出す */
        fun part(label: String, sel: BySelector, timeoutMs: Long = 20_000) = measure(label, sel, timeoutMs, required = true)

        /** 終わりの状態の要素が出るまでの時間を測る。[required] でなければ、出なくても失敗にせず shown=false と記録する */
        fun done(sel: BySelector, timeoutMs: Long = 20_000, required: Boolean = true) = measure(name, sel, timeoutMs, required)

        // UiDevice.wait は問い合わせの間隔が粗いので、自分で短い間隔で探す。
        // findObject は既定で、画面が 500ms 落ち着くのを待ってから探す。それを測る時間に含めないよう、測る間だけ待たない
        private fun measure(label: String, sel: BySelector, timeoutMs: Long, required: Boolean) {
            val conf = Configurator.getInstance()
            val idle = conf.getWaitForIdleTimeout()
            conf.setWaitForIdleTimeout(0)
            var polls = 0
            var pollMax = 0L
            val found = try {
                val end = last + timeoutMs
                var hit = false
                while (!hit && SystemClock.uptimeMillis() < end) {
                    val p0 = SystemClock.uptimeMillis()
                    hit = device.findObject(sel) != null
                    val p = SystemClock.uptimeMillis() - p0
                    polls++
                    if (p > pollMax) pollMax = p
                    if (!hit) SystemClock.sleep(30)
                }
                hit
            } finally {
                conf.setWaitForIdleTimeout(idle)
            }
            if (found) {
                foundAt = SystemClock.uptimeMillis()
                // polls: 探した回数。poll_max: 1 回の探索の最長 (判定の粒度。#70)
                Log.i(TAG, "E2E-RESULT ux net=$uxNet task=$label taps=$taps ms=${foundAt - last} polls=$polls poll_max=$pollMax")
                return
            }
            Log.i(TAG, "E2E-RESULT ux net=$uxNet task=$label taps=$taps ms=-1 shown=false")
            if (required) {
                shot("ux_$label")
                assertAlive("「$label」の測定")
                fail("「$label」の終わりの状態が ${timeoutMs / 1000} 秒以内に出ない")
            }
        }
    }

    /**
     * LAN のアドレスのサーバーにつなぐ (#42、#37)。
     * 1. Android 17 以上: ローカルネットワークの権限を求められ、拒否すると理由が出る。許可するとつながる
     * 2. 電波を切って送ったメッセージが「送信待ち」になり、電波が戻ると 1 件だけ届く (#37、D-029)
     */
    @Test fun lanServerPermissionAndOfflineSend() {
        assumeTrue("lanServer の指定が無い", lanServer != null)
        val lan = lanServer!!
        shell("pm clear $pkg")
        launch()
        wait(res("login.server_url"), 30_000, "ログイン画面").text = lan
        wait(res("login.connect"), 5_000, "接続ボタン").click()
        if (android.os.Build.VERSION.SDK_INT >= 37) {
            // 1 回目は拒否する: 理由と設定を開くボタンが出る
            val deny = device.wait(Until.findObject(DENY_BUTTON), 20_000)
            shot("lan_permission")
            if (deny == null) fail("LAN のサーバーなのに、ローカルネットワークの権限の確認画面が出ない (Android 17)")
            // 「許可」と同じく、落ち着いてから押し、閉じたことを確かめる (すぐ押すと閉じない回があった。2026-12-02 の main の e2e、#126)
            if (!clickAllowSettled(DENY_BUTTON)) fail("ローカルネットワークの権限の確認画面を「許可しない」で閉じられない")
            wait(By.textContains("付近のデバイス"), 10_000, "権限が無いときの理由の表示")
            shot("lan_denied")
            // 設定で許可したのと同じ状態にして、つなぎ直す
            shell("pm grant $pkg android.permission.ACCESS_LOCAL_NETWORK")
            wait(res("login.connect"), 5_000, "接続ボタン (2 回目)").click()
        }
        wait(res("login.username"), 30_000, "LAN のサーバーの情報の取得 (login.username)").text = adminUser
        wait(res("login.password"), 5_000, "パスワード欄").text = adminPass
        hideKeyboard()
        wait(res("login.submit"), 5_000, "ログインボタン").click()
        if (device.wait(Until.findObject(ALLOW_BUTTON), 15_000) != null) clickAllowSettled()
        wait(res("screen.home"), 20_000, "ホーム画面 (LAN のサーバー)")
        findScrolling(res("home.channel:$channelId"), "確認用チャンネル").click()
        wait(res("screen.channel"), 10_000, "チャンネル画面")
        // WebSocket がつながったことを、相手の送信の受信で確かめる (Origin が CORS_ORIGIN に入っていること)
        val hello = "LAN 受信 $suffix"
        bob.send(channelId, hello)
        wait(By.textContains(hello), 20_000, "LAN のサーバーからの受信 (WebSocket)")
        shot("lan_connected")

        // 2. 電波を切って送る (#37)
        val offline = "電波なし送信 $suffix"
        shell("cmd connectivity airplane-mode enable")
        try {
            SystemClock.sleep(3_000)
            wait(res("composer.input"), 10_000, "入力欄").apply { click(); text = offline }
            waitSendButtonSettled("送信ボタン").click()
            wait(res("composer.outbox"), 30_000, "送信待ちの表示 (composer.outbox)")
            shot("outbox")
            assertTrue("電波が無いのにサーバーに届いている", admin.recentTexts(channelId).none { it == offline })
        } finally {
            shell("cmd connectivity airplane-mode disable")
        }
        // 3. 電波が戻ると、送信待ちが消えて 1 件だけ届く
        val restoredAt = SystemClock.uptimeMillis()
        if (!device.wait(Until.gone(res("composer.outbox")), 90_000)) { shot("outbox_stuck"); fail("電波が戻っても送信待ちが消えない") }
        waitFor("電波が戻った後、サーバーに届く", 30_000) { admin.recentTexts(channelId).contains(offline) }
        // 電波を戻してから届くまでの時間 (D-034 の効果を見るため)
        Log.i(TAG, "E2E-RESULT outbox_delivered_ms=${SystemClock.uptimeMillis() - restoredAt}")
        SystemClock.sleep(3_000)
        val count = admin.recentTexts(channelId).count { it == offline }
        assertTrue("送信待ちのメッセージが $count 件届いた (1 件のはず)", count == 1)
        wait(By.textContains(offline), 15_000, "送信待ちだったメッセージの表示")
        shot("outbox_sent")
        assertAlive("送信待ちを送った後")

        // 4. 送信待ちのままアプリを離れ、プロセスも終わった。電波が戻ったら、アプリを開かなくても OS が起こして送る (D-202)
        val closed = "閉じたまま送信 $suffix"
        shell("cmd connectivity airplane-mode enable")
        try {
            SystemClock.sleep(3_000)
            wait(res("composer.input"), 10_000, "入力欄 (2 回目)").apply { click(); text = closed }
            waitSendButtonSettled("送信ボタン (2 回目)").click()
            wait(res("composer.outbox"), 30_000, "送信待ちの表示 (2 回目)")
            device.pressHome()
            SystemClock.sleep(3_000)
            shell("am kill $pkg")
            val killed = pollUntil(10_000) { shell("pidof $pkg").isBlank() }
            Log.i(TAG, "プロセスを終わらせた: $killed")
            assertTrue("電波が無いのにサーバーに届いている (2 回目)", admin.recentTexts(channelId).none { it == closed })
        } finally {
            shell("cmd connectivity airplane-mode disable")
        }
        val closedAt = SystemClock.uptimeMillis()
        val delivered = pollUntil(180_000) { admin.recentTexts(channelId).contains(closed) }
        Log.i(TAG, "E2E-RESULT outbox_closed_app delivered=$delivered ms=${SystemClock.uptimeMillis() - closedAt}")
        if (!delivered) {
            Log.w(TAG, "jobs:\n" + shell("dumpsys jobscheduler $pkg").lines().take(120).joinToString("\n"))
            fail("アプリを閉じたままだと、電波が戻っても送信待ちが送られない")
        }
        SystemClock.sleep(3_000)
        assertTrue("閉じたまま送ったものが 1 件でない", admin.recentTexts(channelId).count { it == closed } == 1)
        // e2e-run.sh が、飛ばされずに最後まで動いたことをこの印で確かめる
        Log.i(TAG, "E2E-RESULT lan_test=done sdk=${android.os.Build.VERSION.SDK_INT}")
    }

    /**
     * 電波が無いときに起動する (#82、P-2)。前回の内容が見え続けるか、電波が戻ったら操作なしで最新になるかを測る。
     * adb reverse の localhost は機内モードでも届くので、LAN のアドレスのサーバー (lanServer) を使う。
     * 結果は「E2E-RESULT offline_start ...」の行。
     */
    @Test fun offlineColdStart() {
        assumeTrue("lanServer の指定が無い", lanServer != null)
        freshLogin(lanServer!!)
        findScrolling(res("home.channel:$channelId"), "確認用チャンネル").click()
        wait(res("screen.channel"), 10_000, "チャンネル画面")
        val before = "圏外起動の前 $suffix"
        bob.send(channelId, before)
        wait(By.textContains(before), 20_000, "圏外にする前の受信")
        // 背面に回して前回の内容 (スナップショット) を書かせてから、プロセスを止める
        device.pressHome()
        SystemClock.sleep(3_000)
        shell("am force-stop $pkg")
        val after = "圏外の間の送信 $suffix"
        val mine = "圏外起動から送信 $suffix"
        var outboxShown = false
        var shownMs = -1L
        var errorMs = -1L
        var hiddenMs = -1L
        var bannerMs = -1L
        var noticeWithBannerMs = -1L
        shell("cmd connectivity airplane-mode enable")
        try {
            SystemClock.sleep(3_000)
            val t0 = SystemClock.uptimeMillis()
            launch()
            // 15 秒見続ける (読み込みの失敗は、接続のタイムアウト 10 秒より前に出るはず)
            while (SystemClock.uptimeMillis() - t0 < 15_000) {
                val now = SystemClock.uptimeMillis() - t0
                val visible = device.findObject(By.textContains(before)) != null
                if (visible && shownMs < 0) shownMs = now
                if (!visible && shownMs >= 0 && hiddenMs < 0) hiddenMs = now
                if (errorMs < 0 && device.findObject(By.text(LOAD_ERROR_TEXT)) != null) errorMs = now
                if (bannerMs < 0 && device.findObject(res("app.offline_banner")) != null) bannerMs = now
                // 帯が出ている間は、チャンネルの題名の下に接続の知らせを重ねない (D-073)
                if (noticeWithBannerMs < 0 && device.findObject(res("app.offline_banner")) != null && device.findObject(res("app.connection_notice")) != null) noticeWithBannerMs = now
                SystemClock.sleep(300)
            }
            shot("offline_start")
            // 書ける (P-2): 圏外で起動したままでも、送ると送信待ちになる (D-029)
            wait(res("composer.input"), 10_000, "入力欄 (圏外で起動)").apply { click(); text = mine }
            waitSendButtonSettled("送信ボタン (圏外で起動)").click()
            outboxShown = device.wait(Until.findObject(res("composer.outbox")), 20_000) != null
            hideKeyboard()
            // 圏外の間に、相手が送る (端末の外のこと。電波が戻ったら見えるはず)
            bob.send(channelId, after)
        } finally {
            shell("cmd connectivity airplane-mode disable")
        }
        val stillShown = device.findObject(By.textContains(before)) != null
        val back = SystemClock.uptimeMillis()
        val updated = device.wait(Until.findObject(By.textContains(after)), 60_000) != null
        val updatedMs = if (updated) SystemClock.uptimeMillis() - back else -1L
        shot("offline_back")
        var delivered = false
        runCatching { waitFor("圏外で送ったものがサーバーに届く", 30_000) { admin.recentTexts(channelId).contains(mine) }; delivered = true }
        SystemClock.sleep(2_000)
        val deliveredCount = admin.recentTexts(channelId).count { it == mine }
        val errorStill = device.findObject(By.text(LOAD_ERROR_TEXT)) != null
        Log.i(
            TAG,
            "E2E-RESULT offline_start shown_ms=$shownMs hidden_ms=$hiddenMs error_ms=$errorMs banner_ms=$bannerMs notice_with_banner_ms=$noticeWithBannerMs still_shown_15s=$stillShown " +
                "updated_after_net_ms=$updatedMs error_after_net=$errorStill outbox_shown=$outboxShown delivered=$deliveredCount sdk=${android.os.Build.VERSION.SDK_INT}",
        )
        assertAlive("電波が無いときに起動した後")
        // 直した後の期待 (#82): 前回の内容は見え続け、画面全体の失敗の表示にならない。電波が戻ったら操作なしで最新になる
        assertTrue("電波が無いときに起動して、前回の内容が出ない (shown_ms=$shownMs)", shownMs >= 0)
        assertTrue("電波が無いときに起動して、前回の内容が隠れた (hidden_ms=$hiddenMs error_ms=$errorMs)", stillShown && hiddenMs < 0 && errorMs < 0)
        assertTrue("電波が無いときに、オフラインの帯 (app.offline_banner) が出ない", bannerMs >= 0)
        assertTrue("起動時の帯と接続の知らせが重なって出た (notice_with_banner_ms=$noticeWithBannerMs)", noticeWithBannerMs < 0)
        assertTrue("電波が戻っても、操作なしでは圏外の間の送信が出ない", updated)
        assertTrue("圏外で起動して送ったものが、送信待ちにならない", outboxShown)
        assertTrue("圏外で起動して送ったものが $deliveredCount 件届いた (1 件のはず。delivered=$delivered)", deliveredCount == 1)
        Log.i(TAG, "E2E-RESULT offline_start_test=done sdk=${android.os.Build.VERSION.SDK_INT}")
    }

    /**
     * 極端に遅い回線で、読み込みの間に何が見えるかを測る (P-2 の残り、D-093)。測るだけで、失敗にするのは
     * 測る段階へ進めないとき (要素が 90 秒出ないなど) だけ。e2e-run.sh は、このテストの失敗を警告にとどめる。
     * [uxServer] に e2e-run.sh の遅延の中継 (極端に遅い回線) を渡し、[uxNet] をログに付ける。
     * 3 つの場面を測る:
     *  1. login: ログインを押してから、ホームにチャンネルが並び、読み込みの表示が消えるまで (まっさらな状態)
     *  2. first_open: 前回の内容が無いチャンネル (初めて開く) を押してから、最新が見えるまで
     *  3. cold_cached: 前回の内容があるチャンネルで、アプリを止めて起動してから、止めている間に届いた最新が見えるまで
     * 結果は「E2E-RESULT slow_load net=... case=... 要素=最初に見えた ms/最後に見えた ms ... timeline=...」の行。
     * timeline は、見えている要素の組が変わった時刻 (ms) と、その組 (例 `0:home|2400:home,progress|9100:home,chA`)。
     * 画面の要素を順に探すので、1 回の見回りに数百 ms かかる (`poll_max`)。値の粒度はそれくらい。
     */
    @Test fun slowLoad() {
        assumeTrue("極端に遅い回線の中継の指定が無い (uxNet=very_slow で動かす)", uxNet == "very_slow")
        // 準備: A に 30 件 (相手の投稿)。最後に見えるべきもの (A30) と、止めている間に届くもの (A31) で「最新」を見分ける
        repeat(30) { bob.send(channelId, "A%02d-$suffix".format(it + 1)) }
        logRoundTrip()
        val chA = res("home.channel:$channelId")
        val progress = By.clazz("android.widget.ProgressBar")
        val anyMessage = By.res("channel.messages").hasDescendant(By.textContains("-$suffix"))
        val common = listOf(
            "progress" to progress,
            "notice" to res("app.connection_notice"),
            "banner" to res("app.offline_banner"),
            "error" to By.text(LOAD_ERROR_TEXT),
        )

        // 1. ログイン直後の最初の同期。通知の権限は先に許可して、確認画面が測る時間に入らないようにする
        shell("pm clear $pkg")
        if (android.os.Build.VERSION.SDK_INT >= 33) shell("pm grant $pkg android.permission.POST_NOTIFICATIONS")
        launch()
        wait(res("login.server_url"), 30_000, "ログイン画面").text = uxServer
        val connectAt = SystemClock.uptimeMillis()
        wait(res("login.connect"), 5_000, "接続ボタン").click()
        wait(res("login.username"), 90_000, "サーバー情報の取得 (login.username)").text = adminUser
        val serverInfoMs = SystemClock.uptimeMillis() - connectAt
        wait(res("login.password"), 5_000, "パスワード欄").text = adminPass
        hideKeyboard()
        val submit = wait(res("login.submit"), 5_000, "ログインボタン")
        val loginAt = SystemClock.uptimeMillis()
        submit.click()
        watchLoad(
            "login", loginAt,
            listOf("home" to res("screen.home"), "chA" to chA) + common,
            extra = "server_info_ms=$serverInfoMs",
        ) { "chA" in it && "progress" !in it }
        shot("slow_load_home")
        assertAlive("極端に遅い回線でログインした後")

        // 2. 前回の内容が無いチャンネルを開く
        val firstAt = SystemClock.uptimeMillis()
        findScrolling(chA, "チャンネル A").click()
        watchLoad(
            "first_open", firstAt,
            listOf("screen" to res("screen.channel"), "any" to anyMessage, "latest" to By.textContains("A30-$suffix")) + common,
        ) { "latest" in it && "progress" !in it }
        shot("slow_load_first_open")

        // 3. 前回の内容があるチャンネル: 背面に回して前回の内容 (スナップショット) を書かせ、止めている間に相手が送る
        device.pressHome()
        SystemClock.sleep(3_000)
        shell("am force-stop $pkg")
        bob.send(channelId, "A31-$suffix")
        val coldAt = SystemClock.uptimeMillis()
        launch()
        watchLoad(
            "cold_cached", coldAt,
            listOf(
                "screen" to res("screen.channel"),
                "before" to By.textContains("A30-$suffix"),
                "latest" to By.textContains("A31-$suffix"),
                "connecting" to By.textContains("サーバーにつないでいます"),
                // 前回の内容を出したまま取り直している間の「更新中…」(D-094)
                "updating" to res("channel.updating"),
            ) + common,
            // 起動した時刻 (uptimeMillis)。アプリの記録 (GiracleSync・GiracleNet の t=) と引き算するため (D-094)
            extra = "t0=$coldAt",
        ) { "latest" in it && "progress" !in it }
        shot("slow_load_cold_cached")
        assertAlive("極端に遅い回線で起動した後")
        Log.i(TAG, "E2E-RESULT slow_load_test=done net=$uxNet sdk=${android.os.Build.VERSION.SDK_INT}")
    }

    /**
     * [t0] (uptimeMillis) から画面を見回り、[probes] の各要素が最初と最後に見えた時刻と、見えている組の移り変わりを記録する。
     * [done] (見えている要素の名前の組) が満たされたら、さらに 2 秒見てから終える (読み込みの表示が消えた後に戻らないかを見る)。
     * 90 秒で満たされなければ、記録を出してから失敗にする
     */
    private fun watchLoad(case: String, t0: Long, probes: List<Pair<String, BySelector>>, extra: String = "", done: (Set<String>) -> Boolean) {
        val conf = Configurator.getInstance()
        val idle = conf.getWaitForIdleTimeout()
        conf.setWaitForIdleTimeout(0)
        val first = mutableMapOf<String, Long>()
        val last = mutableMapOf<String, Long>()
        val timeline = StringBuilder()
        var prev: Set<String>? = null
        var doneAt = -1L
        var polls = 0
        var pollMax = 0L
        try {
            while (true) {
                val p0 = SystemClock.uptimeMillis()
                val seen = probes.filter { (_, sel) -> device.findObject(sel) != null }.map { it.first }.toSet()
                val now = SystemClock.uptimeMillis() - t0
                polls++
                pollMax = maxOf(pollMax, SystemClock.uptimeMillis() - p0)
                seen.forEach { first.putIfAbsent(it, now); last[it] = now }
                if (seen != prev) {
                    if (timeline.isNotEmpty()) timeline.append('|')
                    timeline.append(now).append(':').append(seen.joinToString(",").ifEmpty { "-" })
                    prev = seen
                }
                if (doneAt < 0 && done(seen)) doneAt = now
                if (doneAt >= 0 && now - doneAt >= 2_000) break
                if (doneAt < 0 && now >= 90_000) break
                SystemClock.sleep(100)
            }
        } finally {
            conf.setWaitForIdleTimeout(idle)
        }
        val values = probes.joinToString(" ") { (name, _) -> "$name=${first[name] ?: -1}/${last[name] ?: -1}" }
        Log.i(
            TAG,
            "E2E-RESULT slow_load net=$uxNet case=$case done_ms=$doneAt $values $extra polls=$polls poll_max=$pollMax " +
                "sdk=${android.os.Build.VERSION.SDK_INT} timeline=$timeline",
        )
        if (doneAt < 0) {
            shot("slow_load_$case")
            dumpUi("極端に遅い回線の「$case」が 90 秒で終わらない")
            fail("極端に遅い回線の「$case」が 90 秒で終わらない (timeline=$timeline)")
        }
    }

    /**
     * 上書き更新で失わない (D-075 の 3、D-080) の前半。前の版 (e2e-run.sh が入れる) で次の状態を作る:
     * ログイン (LAN のサーバー。電波を切る確認に使うため) → 設定を 1 つ変える → 圏外で送って送信待ちを作る → 下書きを書く。
     * 圏外のまま終える (後半で、電波が無いまま起動しても残っているかを見てから、電波を戻す)。
     * 前の版の画面は前の版の testTag・文字で操作する ([prevRes]・[prevText])。
     */
    @Test fun upgradeBefore() {
        assumeTrue("upgradePhase=before ではない", upgradePhase == "before")
        upgradeState.delete()
        var ok = false
        try {
            freshLogin(lanServer!!, prev = true)
            // 設定: 「送る写真を縮小する」を切り替える (切り替えた後の値を後半で見る)
            wait(prevRes("home.settings"), 5_000, "設定ボタン (前の版)").click()
            wait(prevRes("screen.settings"), 10_000, "設定画面 (前の版)")
            wait(prevText(SETTING_TAB), 5_000, "チャットのタブ (前の版)").click()
            val sw = switchFor(prevText(SETTING_LABEL), "写真の縮小の設定 (前の版)")
            val after = !sw.isChecked
            sw.click()
            waitFor("写真の縮小の設定が切り替わる (前の版)") { switchFor(prevText(SETTING_LABEL), "写真の縮小の設定").isChecked == after }
            device.pressBack()
            findScrolling(prevRes("home.channel:$channelId"), "確認用チャンネル (前の版)").click()
            wait(prevRes("screen.channel"), 10_000, "チャンネル画面 (前の版)")
            // 送信待ち: 圏外で送る
            val queued = "更新前の送信待ち $suffix"
            shell("cmd connectivity airplane-mode enable")
            SystemClock.sleep(3_000)
            wait(prevRes("composer.input"), 10_000, "入力欄 (前の版)").apply { click(); text = queued }
            waitSendButtonSettled("送信ボタン (前の版)", prevRes("composer.send")).click()
            wait(prevRes("composer.outbox"), 30_000, "送信待ちの表示 (前の版)")
            // 下書き: 送らずに残す
            val draft = "更新前の下書き $suffix"
            wait(prevRes("composer.input"), 10_000, "入力欄 (前の版。下書き)").apply { click(); text = draft }
            SystemClock.sleep(1_500) // 下書きは手が止まって 0.5 秒後に保存される
            hideKeyboard()
            device.pressHome() // 画面を離れて、保存を書き切らせる
            SystemClock.sleep(3_000)
            assertTrue("電波が無いのにサーバーに届いている (前の版)", admin.recentTexts(channelId).none { it == queued })
            shot("upgrade_before")
            upgradeState.writeText("$channelId $suffix ${if (after) 1 else 0}")
            Log.i(TAG, "E2E-RESULT upgrade_before=done from=$prevVersion setting_after=$after sdk=${android.os.Build.VERSION.SDK_INT}")
            ok = true
        } finally {
            // 失敗したときは電波を戻しておく (後の確認を巻き添えにしない)。通ったときは圏外のまま後半へ渡す
            if (!ok) shell("cmd connectivity airplane-mode disable")
        }
    }

    /**
     * 上書き更新で失わない (D-075 の 3、D-080) の後半。新しい版を上書きした後 (e2e-run.sh が adb install -r)、圏外のまま起動して、
     * ログインし直しが要らないこと・設定・下書き・送信待ちが残っていることを見る。電波を戻し、送信待ちが 1 件だけ届くことを見る。
     * 結果は「E2E-RESULT upgrade ...」の行。
     */
    @Test fun upgradeAfter() {
        assumeTrue("upgradePhase=after ではない", upgradePhase == "after")
        val settingAfter = upgradeState.readText().trim().split(" ")[2] == "1"
        val queued = "更新前の送信待ち $suffix"
        val draft = "更新前の下書き $suffix"
        var loginKept = false
        var settingKept = false
        var draftKept = false
        var outboxShown = false
        var channelOffline = false
        var delivered = 0
        try {
            launch()
            // ログインし直しが要らない: ログイン後の画面が出て、ログイン画面が出ない。
            // 前回開いていた画面に戻るので、ホームとは限らない (前回のチャンネル画面に戻ることがある)
            val first = waitDismissingSystemDialogs(By.res(Pattern.compile("screen\\.(home|channel)")), 30_000)
            loginKept = first != null && device.findObject(res("login.server_url")) == null
            shot("upgrade_launch")
            if (!loginKept) dumpUi("上書き後の起動でログイン後の画面が出ない")
            if (loginKept) {
                var channelChecked = false
                // チャンネルの下書きと送信待ちの表示を見る (圏外のまま)
                fun checkChannel() {
                    draftKept = pollUntil(5_000) { device.findObject(res("composer.input"))?.text?.contains(draft) == true }
                    if (channelOffline) {
                        outboxShown = device.wait(Until.findObject(res("composer.outbox")), 10_000) != null
                        assertTrue("電波が無いのにサーバーに届いている (上書き後)", admin.recentTexts(channelId).none { it == queued })
                    }
                    shot("upgrade_channel")
                    channelChecked = true
                }
                if (device.findObject(res("screen.channel")) != null) {
                    // 前回の確認用チャンネルに戻った (ほかのチャンネルを開く手順は無いので、このチャンネルのはず)
                    channelOffline = true
                    checkChannel()
                    hideKeyboard()
                    device.pressBack()
                }
                wait(res("screen.home"), 10_000, "ホーム画面")
                wait(res("home.settings"), 5_000, "設定ボタン").click()
                wait(res("screen.settings"), 10_000, "設定画面")
                wait(By.text(SETTING_TAB), 5_000, "チャットのタブ").click()
                // 今の版はスイッチの行が名前と説明をまとめて持つ (D-143) ので、名前で始まるもので探す
                settingKept = switchFor(By.textStartsWith(SETTING_LABEL), "写真の縮小の設定").isChecked == settingAfter
                shot("upgrade_setting")
                device.pressBack()
                wait(res("screen.home"), 10_000, "ホーム画面に戻る")
                if (!channelChecked) {
                    // 前回の内容は圏外でも出るはず (P-2) だが、この確認の対象ではない。出なければ記録して電波を戻してから開く
                    device.wait(Until.findObject(res("home.channel:$channelId")), 15_000)
                    channelOffline = runCatching { findScrolling(res("home.channel:$channelId"), "確認用チャンネル (圏外)") }.isSuccess
                    if (!channelOffline) shell("cmd connectivity airplane-mode disable")
                    findScrolling(res("home.channel:$channelId"), "確認用チャンネル").click()
                    wait(res("screen.channel"), 10_000, "チャンネル画面")
                    checkChannel()
                }
            }
        } finally {
            shell("cmd connectivity airplane-mode disable")
        }
        // つながったら送信待ちが送られる (ログインとサーバー URL が残っていることの確かめにもなる)。1 件だけ
        if (pollUntil(90_000) { admin.recentTexts(channelId).contains(queued) }) {
            SystemClock.sleep(3_000)
            delivered = admin.recentTexts(channelId).count { it == queued }
        }
        Log.i(
            TAG,
            "E2E-RESULT upgrade from=$prevVersion login_kept=$loginKept setting_kept=$settingKept draft_kept=$draftKept " +
                "outbox_shown=$outboxShown channel_offline=$channelOffline delivered=$delivered sdk=${android.os.Build.VERSION.SDK_INT}",
        )
        if (delivered == 0) shot("upgrade_not_delivered")
        assertAlive("上書き後")
        assertTrue("上書きした後、ログインし直しが要る (ログイン後の画面が出ない)", loginKept)
        assertTrue("上書きした後、設定 ($SETTING_LABEL) が残っていない", settingKept)
        assertTrue("上書きした後、下書きが残っていない", draftKept)
        // 圏外でチャンネルを開けなかったときは、表示は見られないが、届いた件数で残っていたことを確かめる
        assertTrue("上書きした後、送信待ちの表示が無い", outboxShown || !channelOffline)
        assertTrue("上書きした後、送信待ちが $delivered 件届いた (1 件のはず)", delivered == 1)
        Log.i(TAG, "E2E-RESULT upgrade_test=done sdk=${android.os.Build.VERSION.SDK_INT}")
    }

    /**
     * 前の版の画面の要素。testTag を変えた (名前を変えた・消した) ときは、前の版が出ている間 (次のリリースまで)、
     * [RENAMED_SINCE_PREV] に「今の名前 → 前の版の名前」を足す。足し忘れると、変えた PR の e2e の upgradeBefore が失敗して気付ける
     */
    private fun prevRes(tag: String): BySelector = By.res(RENAMED_SINCE_PREV[tag] ?: tag)

    /** 前の版の画面の文字 ([prevRes] と同じ考え) */
    private fun prevText(text: String): BySelector = By.text(RENAMED_SINCE_PREV[text] ?: text)

    /** 設定の 1 行 (文字 [label]) のスイッチ。文字から親へたどって、同じ行のスイッチを探す (設定の行には testTag が無い) */
    private fun switchFor(label: BySelector, what: String): UiObject2 {
        var o: UiObject2? = wait(label, 5_000, what)
        // 行全体が 1 つのスイッチの作り (D-143) では、名前を持つ要素そのものがスイッチ
        o?.takeIf { it.isCheckable }?.let { return it }
        repeat(4) {
            o = o?.parent ?: return@repeat
            o?.findObject(By.checkable(true))?.let { return it }
        }
        dumpUi("「$what」のスイッチが見つからない")
        fail("「$what」のスイッチが見つからない"); error("unreachable")
    }

    /** 共有するファイル (64x64 の PNG と、短い文書) をキャッシュの share/ に作る */
    private fun writeShareFiles(png: String, txt: String) {
        val dir = File(instr.context.cacheDir, "share").apply { mkdirs() }
        val bmp = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(bmp).drawColor(android.graphics.Color.rgb(0x33, 0x99, 0xcc))
        File(dir, png).outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, txt).writeText("共有テストの文書 $suffix\n")
    }

    /** ほかのアプリの「共有」として、文章と 2 つのファイルをアプリに渡す */
    private fun startShare(text: String, first: String, second: String) {
        val uris = arrayListOf(shareUri(first), shareUri(second))
        instr.context.startActivity(android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris)
            putExtra(android.content.Intent.EXTRA_TEXT, text)
            clipData = android.content.ClipData.newRawUri("", uris[0]).apply { addItem(android.content.ClipData.Item(uris[1])) }
            setPackage(pkg)
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    private fun shareUri(name: String): android.net.Uri = android.net.Uri.parse("content://${ShareProvider.AUTHORITY}/$name")

    /** アプリが受け取った、配信先への登録の失敗の回数 (やり直した回数の目安) */
    private fun pushFailures(): Int =
        shell("logcat -d -s GiraclePush:W").lines().count { "registration failed" in it }

    private fun pushEnabled(status: BySelector, timeoutMs: Long): Boolean {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (device.findObject(status)?.text?.startsWith("有効") == true) return true
            SystemClock.sleep(1_000)
        }
        return false
    }

    // ---------- 補助 ----------

    /** ソフトウェアキーボードが出ていれば閉じる (出ていないときに「戻る」を押すと画面を離れてしまうので確かめる) */
    private fun hideKeyboard() {
        if (shell("dumpsys input_method").contains("mInputShown=true")) {
            device.pressBack()
            SystemClock.sleep(500)
        }
    }

    /**
     * 画面の要素の控えを捨てる (D-208)。Compose は UiAutomator には画面の変化を知らせない (TalkBack などのサービスがあるときだけ知らせる) ので、
     * 画面が変わっても古い控えが残り、出ている要素を「無い」と答えることがある。Android 13 以前には捨てる API が無い
     */
    private fun clearNodeCache() {
        if (android.os.Build.VERSION.SDK_INT >= 34) instr.uiAutomation.clearCache()
    }

    private fun res(tag: String): BySelector = By.res(tag)

    /** 自分が切り替えられる要素ならそれを、でなければ中の切り替えられる要素を返す (行全体が 1 つのスイッチの作り、D-143) */
    private fun UiObject2.checkableSelfOrChild(): UiObject2? = if (isCheckable) this else findObject(By.checkable(true))

    /** ランチャーから開くのと同じ画面を起動する (起動画面のクラス名は端末に問い合わせる) */
    private fun launch() {
        val component = shell("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $pkg")
            .lines().map { it.trim() }.lastOrNull { it.contains('/') }
            ?: error("$pkg の起動画面が見つからない (インストールされていない?)")
        shell("am start -W -n $component")
    }

    private fun wait(sel: BySelector, timeoutMs: Long, what: String): UiObject2 =
        waitDismissingSystemDialogs(sel, timeoutMs.also { Log.i(TAG, "待つ: $what") }) ?: run {
            assertAlive("「$what」を待つ間")
            shot("missing")
            dumpUi("「$what」が出ない")
            fail("「$what」が ${timeoutMs / 1000} 秒以内に出ない"); error("unreachable")
        }

    /**
     * 要素を待つ。間に、ほかのアプリの「応答していません」ダイアログ (エミュレータが重いときに出る) が
     * 画面を覆ったら「待つ」を押して閉じる。アプリ自身の不具合ではないので、確認を止めない。
     */
    private fun waitDismissingSystemDialogs(sel: BySelector, timeoutMs: Long): UiObject2? {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            device.findObject(By.res("android:id/aerr_wait"))?.let {
                Log.w(TAG, "システムのダイアログを閉じた: " + device.findObject(By.res("android:id/alertTitle"))?.text)
                it.click()
            }
            // 通知の許可の確認は、ログイン後に遅れて出ることがある (待つ時間を過ぎてから出て、画面を覆ったまま失敗した例がある)。
            // 出ていたら許可して閉じる
            if (device.findObject(ALLOW_BUTTON) != null) {
                val msg = device.findObject(By.res(Pattern.compile(".*:id/permission_message")))?.text.orEmpty()
                if ("notifications" in msg || "通知" in msg) {
                    Log.w(TAG, "遅れて出た通知の許可の確認を閉じる ($msg)")
                    clickAllowSettled()
                }
            }
            val left = end - SystemClock.uptimeMillis()
            if (left <= 0) return null
            device.wait(Until.findObject(sel), minOf(left, 2_000L))?.let { return it }
        }
    }

    /**
     * 権限の確認の「許可」([button] を変えれば「許可しない」) を押す。確認画面が出てすぐ (表示の動きの途中) に押すと、タップが下のアプリの画面に届き、
     * ホームのチャンネルの行を押してしまうことがあった (LAN の確認で、ログイン後にチャンネル画面が開いて失敗した)。
     * 落ち着くのを待ってから押し、閉じたことを確かめる。閉じられたら true。
     * 確認画面の窓が入力の側に無いとき (押す前に見る。画面の点を押すと下のアプリに届く、D-156) と、タップがシステムに捨てられたと
     * 記録で分かったとき (D-128) だけ、ボタンをアクセシビリティの操作で押す (#126)
     */
    private fun clickAllowSettled(button: BySelector = ALLOW_BUTTON): Boolean {
        // #126: 押しても閉じない回の原因を確かめるため、logcat に始まりと終わりの印を書く (PERM-CLUE)。
        // e2e-run.sh が、押し直した回・閉じられなかった回だけ、印の間のシステムの記録 (権限の画面のプロセス・
        // ActivityTaskManager・WindowManager・InputDispatcher など) を CI のログに出す
        val id = "${testName.methodName}-${++permClueSeq}"
        val pcPids = listOf("com.google.android.permissioncontroller", "com.android.permissioncontroller")
            .joinToString(" ") { shell("pidof $it").trim() }.trim()
        Log.i(TAG, "PERM-CLUE begin id=$id at=${clock()} pc_pid=$pcPids")
        var attempts = 0
        val ok = run {
            repeat(3) { i ->
                device.waitForIdle()
                // 落ち着くのを待つ 800ms の終わり近くで窓を見る (読む時間も 800ms に含めて、押すまでの時間を変えない)
                val settleEnd = SystemClock.uptimeMillis() + 800
                SystemClock.sleep(500)
                var window = permissionInputWindow(id, i + 1)
                SystemClock.sleep(maxOf(0L, settleEnd - SystemClock.uptimeMillis()))
                if (window == PermissionInputWindow.ABSENT) {
                    // 遅れて入ることがあるかもしれないので、少し待つ
                    val waitEnd = SystemClock.uptimeMillis() + 3_000
                    while (window == PermissionInputWindow.ABSENT && SystemClock.uptimeMillis() < waitEnd) {
                        SystemClock.sleep(500)
                        if (device.findObject(button) == null) return@run true
                        window = permissionInputWindow(id, i + 1)
                    }
                }
                val b = device.findObject(button) ?: return@run true
                attempts = i + 1
                if (window == PermissionInputWindow.ABSENT) {
                    // D-156: 画面の点を押すと下のアプリに届くので、点は押さない
                    logWindows(id)
                    saveSystemState("$id-${i + 1}")
                    if (clickByAccessibility(button, id, i + 1, "no_input_window")) return@run true
                    dumpUi("権限の確認画面がアクセシビリティの操作でも閉じない (id=$id attempt=${i + 1})")
                    return@repeat
                }
                // 押す前の状態。押すのは b.click() (visibleBounds の中心)
                val before = runCatching {
                    "bounds=${b.visibleBounds} enabled=${b.isEnabled} clickable=${b.isClickable} pkg=${b.applicationPackage} " +
                        "matches=${device.findObjects(button).size}"
                }.getOrElse { "error=${it.javaClass.simpleName}" }
                val tapAt = clock()
                val tapAtLog = logcatClock()
                b.click()
                val goneStart = SystemClock.uptimeMillis()
                if (device.wait(Until.gone(button), 5_000)) return@run true
                // 5 秒たっても残っている。同じ確認画面か (文言)・押せる状態か・何が前面か を残す
                val after = device.findObject(button)
                val afterDesc = runCatching { "bounds=${after?.visibleBounds} enabled=${after?.isEnabled}" }.getOrElse { "gone_now" }
                val msg = device.findObject(By.res(Pattern.compile(".*:id/permission_message")))?.text?.visible()
                val dropped = touchDroppedAtSink(tapAtLog)
                Log.w(
                    TAG,
                    "E2E-RESULT permission_tap_stuck id=$id button=${if (button == ALLOW_BUTTON) "allow" else "deny"} attempt=${i + 1} tap_at=$tapAt waited_ms=${SystemClock.uptimeMillis() - goneStart} " +
                        "dropped_at_sink=$dropped before=[$before] after=[$afterDesc] message=$msg",
                )
                logWindows(id)
                saveSystemState("$id-${i + 1}")
                dumpUi("権限の確認画面が押しても閉じない (id=$id attempt=${i + 1})")
                // D-128: タップがシステムに捨てられた (確認画面の窓が画面に出ておらず、タップが窓の下の受け皿に届いた) ときは、
                // 押し直しても同じ所に届く (2026-12-06 の例では 3 回とも)。画面の点ではなく、ボタンそのものをアクセシビリティの操作で押す
                if (dropped && clickByAccessibility(button, id, i + 1, "dropped_at_sink")) return@run true
            }
            device.findObject(button) == null
        }
        if (!ok) shot("permission_stuck")
        Log.i(TAG, "PERM-CLUE end id=$id at=${clock()} ok=$ok attempts=$attempts")
        return ok
    }

    /** [button] を、画面の点ではなくアクセシビリティの操作で押す。閉じたら true。通っても e2e-run.sh が CI の警告に出す (D-128、D-156) */
    private fun clickByAccessibility(button: BySelector, id: String, attempt: Int, reason: String): Boolean {
        val acted = runCatching {
            device.findObject(button)?.accessibilityNodeInfo?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrElse { Log.w(TAG, "アクセシビリティの操作で押せない", it); null }
        val gone = acted == true && device.wait(Until.gone(button), 5_000)
        Log.w(TAG, "E2E-RESULT permission_a11y_click id=$id attempt=$attempt reason=$reason acted=$acted gone=$gone")
        return gone
    }

    /** 権限の確認画面の窓が、入力の側にあるか (D-156)。ふだんの回にも正しく読めているかを見るため、毎回 1 行残す */
    private fun permissionInputWindow(id: String, attempt: Int): PermissionInputWindow {
        val t0 = SystemClock.uptimeMillis()
        val dump = runCatching { device.executeShellCommand("dumpsys input") }.getOrElse { "error=${it.javaClass.simpleName}" }
        val (state, detail) = readPermissionInputWindow(dump)
        Log.i(TAG, "E2E-RESULT permission_input_window id=$id attempt=$attempt state=$state read_ms=${SystemClock.uptimeMillis() - t0} $detail")
        // 形が変わって読めないときに、読み方を直せるよう残す
        if (state == PermissionInputWindow.UNKNOWN) runCatching { File(shots, "perm-$id-$attempt-unknown-input.txt").writeText(dump) }
        return state
    }

    /**
     * #126、D-128: [since] (logcat の時刻の形) より後に、InputDispatcher が権限の確認画面の受け皿 (ActivityRecordInputSink) にタップを
     * 当てて捨てた記録があるか。確認画面の窓が入力を受けない状態 (画面に出ていない) のとき、窓の下にあるこの受け皿にタップが届く
     */
    private fun touchDroppedAtSink(since: String): Boolean = runCatching {
        device.executeShellCommand("logcat -d -s InputDispatcher:W").lines().any { l ->
            l.length > since.length && l.substring(0, since.length) >= since &&
                "ActivityRecordInputSink" in l && "GrantPermissionsActivity" in l
        }
    }.getOrDefault(false)

    /**
     * #126、D-128: 窓と入力の状態を丸ごとファイルに残す (logcat の 1 行は長さで切れ、窓の属性まで残らなかったため)。
     * 入力の側で確認画面の窓が見えない扱い (NOT_VISIBLE など) か、窓の側で描けていないか を見分ける。e2e-run.sh が成果物に取り出す
     */
    private fun saveSystemState(tag: String) {
        listOf("window" to "dumpsys window windows", "input" to "dumpsys input", "activities" to "dumpsys activity activities").forEach { (name, cmd) ->
            runCatching { File(shots, "perm-$tag-$name.txt").writeText(device.executeShellCommand(cmd)) }
                .onFailure { Log.w(TAG, "PERM-CLUE $name を残せない", it) }
        }
    }

    /** logcat の行の頭と同じ形の端末の時刻 (月-日 時:分:秒.ミリ秒) */
    private fun logcatClock(): String = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())

    /** 前面の窓と、見えている窓の一覧 (権限の確認画面の上に別の窓が重なっていないかを見るため。#126) */
    private fun logWindows(id: String) {
        runCatching {
            shell("dumpsys window").lines()
                .filter { "mCurrentFocus" in it || "mFocusedApp" in it || "mObscuringWindow" in it }
                .take(10).forEach { Log.w(TAG, "PERM-CLUE window id=$id ${it.trim()}") }
            shell("dumpsys window visible").lines()
                .filter { it.trimStart().startsWith("Window #") }
                .take(30).forEach { Log.w(TAG, "PERM-CLUE window id=$id visible ${it.trim()}") }
        }
    }

    /** 端末の時計 (logcat の行の時刻と突き合わせる) */
    private fun clock(): String = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())

    /** 一覧を送りながら探す (画面の外にある行・タブ用) */
    private fun findScrolling(sel: BySelector, what: String): UiObject2 {
        repeat(8) {
            device.wait(Until.findObject(sel), 2_000)?.let { return it }
            val scrollable = device.findObject(By.scrollable(true)) ?: return@repeat
            scrollable.scroll(Direction.DOWN, 0.8f)
        }
        return wait(sel, 2_000, what)
    }

    private fun waitFor(what: String, timeoutMs: Long = 10_000, cond: () -> Boolean) {
        if (pollUntil(timeoutMs, cond)) return
        shot("timeout")
        dumpUi("「$what」が満たされない")
        fail("$what (${timeoutMs / 1000} 秒待った)")
    }

    /** [cond] が満たされるまで待つ。満たされたら true */
    private fun pollUntil(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (runCatching(cond).getOrDefault(false)) return true
            SystemClock.sleep(500)
        }
        return false
    }

    /**
     * 自分の送信がサーバーに届くのを待つ (10 秒)。届かなければ失敗にする (判定は [waitFor] と同じ)。
     * #94: 届かなかったとき、遅れただけか・失われたか・本文が違うものが届いたかを分けるため、さらに最大 60 秒待ち、
     * 行方を E2E-RESULT send_server として残してから失敗にする (遅れて届いても失敗のまま。隠さない)
     */
    private fun waitServerSend(sent: String) {
        val what = "サーバーに送信が届く"
        if (pollUntil(10_000) { admin.recentTexts(channelId).contains(sent) }) return
        shot("timeout")
        dumpUi("「$what」が満たされない")
        val t0 = SystemClock.uptimeMillis()
        val late = pollUntil(60_000) { admin.recentTexts(channelId).contains(sent) }
        val lateMs = SystemClock.uptimeMillis() - t0
        val texts = runCatching { admin.recentTexts(channelId) }.getOrNull()
        // 送った文字を含むが一致しないもの (押し損ねでキーボードの文字が足された、など)。確認用の文字なので記録してよい
        val similar = texts.orEmpty().filter { it != sent && it.contains(sent) }.map { it.visible() }
        val outcome = when {
            late -> "late"
            similar.isNotEmpty() -> "different_text"
            texts == null -> "unknown"
            else -> "missing"
        }
        Log.w(TAG, "E2E-RESULT send_server outcome=$outcome extra_wait_ms=$lateMs count=${texts?.size} similar=$similar")
        fail("$what (10 秒待った。その後の行方: $outcome)")
    }

    /**
     * 押す前に、キーボードが出て送信ボタンの位置が落ち着くのを待つ (#94、[clickAllowSettled] と同じ考え)。
     * 入力欄を押した直後はキーボードが出る途中で、前の位置を押すとキーボード (Gboard の右下のキー) に当たり、
     * 入力欄に文字が足されたことがあった (2026-11-21 の main の e2e。推測)。
     * キーボードが出ていて、ボタンの位置が 2 回続けて同じなら落ち着いたとみる。5 秒で落ち着かなくても押す (押し損ねは呼ぶ側が記録する)
     */
    private fun waitSendButtonSettled(what: String, send: BySelector = res("composer.send")): UiObject2 {
        wait(send, 5_000, what)
        val t0 = SystemClock.uptimeMillis()
        var last: android.graphics.Rect? = null
        var same = 0
        var ime = false
        while (SystemClock.uptimeMillis() - t0 < 5_000) {
            ime = imeShown()
            val b = device.findObject(send)?.visibleBounds
            same = if (ime && b != null && b == last) same + 1 else 0
            if (same >= 2) break
            last = b
            SystemClock.sleep(250)
        }
        Log.i(TAG, "E2E-RESULT send_tap_settle ms=${SystemClock.uptimeMillis() - t0} ime_shown=$ime settled=${same >= 2} bounds=$last")
        return wait(send, 5_000, what)
    }

    private fun imeShown(): Boolean = shell("dumpsys input_method").contains("mInputShown=true")

    /**
     * 送信ボタンを押し、入力欄が空になる (アプリが送信を受け付けた) ことを確かめる。
     * #94: 押しても入力欄に残ったままになることが、この PR の CI で 2 回あった (送信ボタンは押せる状態だった)。
     * 原因を切り分けるため、押す前後のボタンの位置・キーボードの状態を記録し、受け付けられなければ 1 回だけ押し直す。
     * 押し直したことは E2E-RESULT send_tap_retry として残し、e2e-run.sh が警告にする (見えなくしない)
     */
    private fun clickSendChecked(text: String) {
        val btn = waitSendButtonSettled("送信ボタン")
        val before = btn.visibleBounds
        btn.click()
        if (waitInputCleared(text, 3_000)) return
        val after = device.findObject(res("composer.send"))?.visibleBounds
        val ime = imeShown()
        // 押し損ねがキーボードに当たると、入力欄に文字が足される。改行などが見えるようにして残す (確認用の文字なので記録してよい)
        val input = device.findObject(res("composer.input"))?.text?.visible()
        Log.w(TAG, "E2E-RESULT send_tap_retry before=$before after=$after ime_shown=$ime input=$input")
        dumpUi("送信ボタンを押しても入力欄が空にならない")
        wait(res("composer.send"), 5_000, "送信ボタン (押し直し)").click()
        if (!waitInputCleared(text, 5_000)) fail("送信ボタンを 2 回押しても、送信を受け付けない (入力欄に残ったまま)")
    }

    private fun waitInputCleared(text: String, timeoutMs: Long): Boolean {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (device.findObject(res("composer.input"))?.text?.contains(text) != true) return true
            SystemClock.sleep(200)
        }
        return false
    }

    /** 失敗したときの手がかり: 画面の要素 (testTag・文字・押せるか) を logcat に出す。e2e-run.sh が CI のログに出す */
    private fun dumpUi(reason: String) {
        runCatching {
            Log.i(TAG, "UI-DUMP $reason")
            device.findObjects(By.res(Pattern.compile(".+"))).take(60).forEach { o ->
                // 改行を含む文字は、そのままだと logcat の行が分かれて抜き出しから落ちる (#94)。見える形にする
                Log.i(TAG, "UI-DUMP  ${o.resourceName} text=${o.text?.take(60)?.visible()} enabled=${o.isEnabled}")
            }
        }
    }

    /** 改行・タブを見える形にする (ログの 1 行に収めるため) */
    private fun String.visible(): String = replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")

    /** 画面の [part] を含む文字に付いている、リンクの URL (前から順) */
    private fun urlsInText(part: String): List<String> {
        fun find(n: AccessibilityNodeInfo?): CharSequence? {
            if (n == null) return null
            n.text?.takeIf { it.contains(part) }?.let { return it }
            for (i in 0 until n.childCount) find(n.getChild(i))?.let { return it }
            return null
        }
        val text = find(instr.uiAutomation.rootInActiveWindow) as? android.text.Spanned ?: return emptyList()
        return text.getSpans(0, text.length, android.text.style.URLSpan::class.java).sortedBy { text.getSpanStart(it) }.map { it.url }
    }

    private fun assertAlive(whenDoing: String) {
        if (shell("pidof $pkg").isBlank()) fail("$whenDoing にアプリのプロセスが無い (落ちた可能性。logcat の crash バッファを見る)")
    }

    private fun shell(cmd: String): String = device.executeShellCommand(cmd).also { Log.d(TAG, "$ $cmd\n" + it.take(300)) }

    /**
     * アプリのプロセスのメモリを記録する (D-148)。全文は screenshots/mem-<名前>-*.txt (CI の成果物)、要約は E2E-RESULT memory の 1 行。
     * Limit の行は Android 18 の dumpsys meminfo に出るとされる行 (出なければ none)。am memory-limiter は Android 18 からのコマンド
     */
    private fun recordMemory(name: String) {
        runCatching {
            val meminfo = device.executeShellCommand("dumpsys meminfo $pkg")
            val limiter = device.executeShellCommand("am memory-limiter status")
            val oom = device.executeShellCommand("dumpsys activity processes $pkg")
            File(shots, "mem-$name-meminfo.txt").writeText(meminfo)
            File(shots, "mem-$name-limiter.txt").writeText(limiter)
            File(shots, "mem-$name-processes.txt").writeText(oom)
            fun total(label: String) = Regex("$label:\\s+(\\d+)").find(meminfo)?.groupValues?.get(1) ?: "?"
            val limit = meminfo.lineSequence().filter { it.contains("limit", ignoreCase = true) }.joinToString(" | ") { it.trim() }
            val procState = Regex("procState=\\S+|curProcState=\\S+").findAll(oom).map { it.value }.distinct().joinToString(",")
            Log.i(TAG, "E2E-RESULT memory state=$name sdk=${android.os.Build.VERSION.SDK_INT} release=${android.os.Build.VERSION.RELEASE} pss_kb=${total("TOTAL PSS")} " +
                "rss_kb=${total("TOTAL RSS")} swap_kb=${total("TOTAL SWAP PSS")} proc=${procState.ifEmpty { "?" }} " +
                "limit=${limit.ifEmpty { "none" }.visible()} limiter=${limiter.trim().take(300).visible()}")
        }.onFailure { Log.w(TAG, "E2E-RESULT memory state=$name error=${it.message?.visible()}") }
    }

    private fun shot(name: String) {
        runCatching { device.takeScreenshot(File(shots, "%02d-%s.png".format(step++, name))) }
    }

    companion object {
        private const val TAG = "GiracleE2E"
        /** accessibilityScan の 1 回の上限 (D-208)。4 回とも上限まで掛かっても、e2e の段の 20 分に収まる長さ */
        private const val A11Y_SCAN_LIMIT_MS = 120_000L
        /** PERM-CLUE の印の通し番号 (同じ実行の中のテストをまたいで重ならないように) */
        private var permClueSeq = 0
        /** アプリの SendTrace のタグ (#70) */
        private const val PERF_TAG = "GiraclePerf"
        /** 許可の確認画面の「今後表示しない」(Android 9 以前) */
        private val DO_NOT_ASK: BySelector = By.res(Pattern.compile(".*:id/do_not_ask_checkbox"))
        private val ALLOW_BUTTON: BySelector = By.res(Pattern.compile(".*:id/permission_allow_button"))
        private val DENY_BUTTON: BySelector = By.res(Pattern.compile(".*:id/permission_deny_button"))
        /** 読み込みに失敗したときの画面全体の表示 (ui/Root.kt の LoadError) */
        private const val LOAD_ERROR_TEXT = "サーバーから読み込めませんでした"
        /** 上書き更新の確認で変える設定 (設定のチャットのタブの最初の行) */
        private const val SETTING_TAB = "チャット"
        private const val SETTING_LABEL = "送る写真を縮小する"
        /**
         * 前の版から名前を変えた testTag・文字 (今の名前 → 前の版の名前)。上書き更新の確認の前半 (前の版を操作する) だけが使う。
         * 前の版 (e2e が上書きの元にする最新のリリース、D-080) が今の名前になったら消してよい
         */
        private val RENAMED_SINCE_PREV: Map<String, String> = emptyMap()
    }
}
