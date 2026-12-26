package com.giracle.android.ui.common

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId

/**
 * 画面確認テストと、配布版を外から操作する確認 (UI Automator など、#12) で使う要素の名前 (testTag)。
 * 名前は「画面.要素」の形にし、一覧の行のように同じ要素が並ぶものは「:ID」を付けて区別する (D-016)。
 * 名前を変えるとテストと外部の確認手順が壊れるので、見た目の文言とは独立に保つ。
 */
object TestTags {
    // 画面全体 (Root で各画面を包む)
    const val SCREEN_LOGIN = "screen.login"
    const val SCREEN_HOME = "screen.home"
    /** 読み込みに失敗し、前回の内容を出しているときの帯 (#82) */
    const val OFFLINE_BANNER = "app.offline_banner"
    const val OFFLINE_RETRY = "app.offline_retry"
    /** リアルタイム接続が切れている・つなぎ直した、の知らせ (D-073) */
    const val CONNECTION_NOTICE = "app.connection_notice"
    /** チャンネルの題名の下の「更新中…」(前回の内容を出したまま取り直している間。D-094) */
    const val CHANNEL_UPDATING = "channel.updating"
    /** 出せる内容が何も無いときの、画面全体の読み込みの失敗 */
    const val LOAD_ERROR = "app.load_error"
    /** 幅の広い画面で、チャンネルを開いていないときの右側 (#29) */
    const val TWO_PANE_EMPTY = "twopane.empty"
    const val SCREEN_CHANNEL = "screen.channel"
    const val SCREEN_CHANNEL_SETTINGS = "screen.channel_settings"
    const val SCREEN_INBOX = "screen.inbox"
    const val SCREEN_SEARCH = "screen.search"
    const val SCREEN_MEMBERS = "screen.members"
    const val SCREEN_CHANNEL_BROWSER = "screen.channel_browser"
    const val SCREEN_SETTINGS = "screen.settings"
    const val SCREEN_MANAGE_SERVER = "screen.manage_server"
    const val MANAGE_DELETE_OLD_FILES = "manage.delete_old_files"

    /** チャンネル情報の通知の選択肢 (D-218)。[level] は NotifyLevel の名前 */
    fun notifyLevel(level: String) = "channel_settings.notify:$level"
    const val NOTIFY_OPEN_SETTINGS = "channel_settings.notify_open_settings"

    /** 確かめのダイアログ (D-154) の実行と取り消し */
    const val CONFIRM_OK = "confirm.ok"
    const val CONFIRM_CANCEL = "confirm.cancel"

    // ログイン
    const val LOGIN_SERVER_URL = "login.server_url"
    const val LOGIN_CONNECT = "login.connect"
    const val LOGIN_USERNAME = "login.username"
    const val LOGIN_PASSWORD = "login.password"
    const val LOGIN_SUBMIT = "login.submit"
    const val LOGIN_KEPT_NOTICE = "login.kept_notice"

    // ホーム
    const val HOME_SETTINGS = "home.settings"
    const val HOME_READ_ALL = "home.read_all"
    const val HOME_READ_ALL_CONFIRM = "home.read_all_confirm"
    const val HOME_INBOX = "home.inbox"
    const val HOME_CHANNEL_BROWSER = "home.channel_browser"
    const val HOME_MEMBERS = "home.members"
    const val HOME_MANAGE_SERVER = "home.manage_server"
    const val HOME_SHARE_BANNER = "home.share_banner"
    fun homeChannel(channelId: String) = "home.channel:$channelId"
    fun homeChannelDrag(channelId: String) = "home.channel_drag:$channelId"
    /** ホームの行の 2 段目 (最後の発言) と、1 段目の時刻 (D-105) */
    fun homeChannelLast(channelId: String) = "home.channel_last:$channelId"
    fun homeChannelTime(channelId: String) = "home.channel_time:$channelId"
    /** ホームの行の、自分宛ての数のバッジ (D-107) */
    fun homeChannelMention(channelId: String) = "home.channel_mention:$channelId"
    const val HOME_REORDER = "home.reorder"
    const val HOME_SEARCH = "home.search"
    /** 新しい版の知らせ (#147)。押すとリリースのページを開く */
    const val HOME_UPDATE_NOTICE = "home.update_notice"
    const val HOME_UPDATE_DISMISS = "home.update_dismiss"

    // 通知 (受信箱) と検索
    fun inboxItem(messageId: String) = "inbox.item:$messageId"
    const val SEARCH_INPUT = "search.input"
    const val SEARCH_SUBMIT = "search.submit"
    fun searchResult(messageId: String) = "search.result:$messageId"

    // チャンネル
    const val CHANNEL_MESSAGES = "channel.messages"
    /** 「最新へ」と「未読の始まりへ」のボタン */
    const val CHANNEL_JUMP_LATEST = "channel.jump_latest"
    const val CHANNEL_JUMP_BACK = "channel.jump_back"
    const val CHANNEL_JUMP_UNREAD = "channel.jump_unread"
    /** 新着線 (既読の最後の下に引く線) */
    const val CHANNEL_NEW_LINE = "channel.new_line"
    fun message(messageId: String) = "channel.message:$messageId"
    /** 入室などの知らせ (システムメッセージ) の本文。名前の部分はリンクになっている */
    fun systemMessage(messageId: String) = "channel.system_message:$messageId"
    fun reaction(messageId: String, emojiCode: String) = "channel.reaction:$messageId:$emojiCode"
    /** 添付画像。読み込みが済むと「channel.image_loaded:」に変わる */
    fun image(fileId: String, loaded: Boolean) = (if (loaded) "channel.image_loaded:" else "channel.image:") + fileId
    /** 写真以外の添付の行。押すとほかのアプリで開く (D-181) */
    fun file(fileId: String) = "channel.file:$fileId"
    /** 画像の全画面表示 */
    const val IMAGE_VIEWER = "channel.image_viewer"
    /** 画像の読み込みに失敗した印 (押すと出し直す、#129) */
    const val IMAGE_RETRY = "channel.image_retry"
    /** 画像がサーバーに無い (404) 印 (#129) */
    const val IMAGE_GONE = "channel.image_gone"
    /** 画像を取れたが表示できない印 (#129) */
    const val IMAGE_UNSUPPORTED = "channel.image_unsupported"
    fun expandLongText(messageId: String) = "channel.expand:$messageId"
    const val COMPOSER_INPUT = "composer.input"
    /** 送信待ちの一覧 (#30) */
    const val COMPOSER_OUTBOX = "composer.outbox"
    const val COMPOSER_SEND = "composer.send"
    /** 返信先の表示 (入力欄の上) */
    const val COMPOSER_REPLY = "composer.reply"
    /** メンションの候補 (入力欄の上、`@` を打つと出る) */
    fun composerMention(userId: String) = "composer.mention:$userId"
    fun composerChannel(channelId: String) = "composer.channel:$channelId"
    fun composerEmoji(code: String) = "composer.emoji:$code"

    // 設定
    const val SETTINGS_KEEP_CONNECTION = "settings.keep_connection"
    const val SETTINGS_PUSH_STATUS = "settings.push_status"
    const val SETTINGS_PUSH_ENABLE = "settings.push_enable"
    /** 新しい版の確認 (#147): 結果の行・今すぐ確かめる・切り替え */
    const val SETTINGS_UPDATE_STATUS = "settings.update_status"
    const val SETTINGS_UPDATE_CHECK_NOW = "settings.update_check_now"
    const val SETTINGS_CHECK_UPDATES = "settings.check_updates"

    // メッセージの操作 (長押しで出るシート) と絵文字ピッカー
    const val MESSAGE_ACTIONS = "message_actions"
    const val MESSAGE_ACTIONS_EMOJI_PICKER = "message_actions.emoji_picker"
    const val MESSAGE_ACTIONS_REPLY = "message_actions.reply"
    /** 長押しメニューの「ピン留めする / ピン留めを外す」(D-091) */
    const val MESSAGE_ACTIONS_PIN = "message_actions.pin"
    const val MESSAGE_ACTIONS_PREVIEW = "message_actions.preview"
    /** 「本文をコピー」の行の右端の「一部だけ」と、それで開く窓・その中の本文 (D-163) */
    const val MESSAGE_ACTIONS_SELECT_TEXT = "message_actions.select_text"
    const val SELECT_TEXT = "select_text"
    const val SELECT_TEXT_BODY = "select_text.body"
    /** チャンネルの上のバーの「ピン留め一覧」 */
    const val CHANNEL_PINS = "channel.pins"
    /** ピン留め一覧のシート */
    const val PINS_SHEET = "pins_sheet"
    /** ピン留め一覧の 1 件 */
    fun pinnedItem(messageId: String) = "pins_sheet.item:$messageId"
    /** 行に出すピン留めの印 */
    fun pinMark(messageId: String) = "channel.message.pin:$messageId"
    /** ピン留め一覧の 1 件の「外す」(D-095) */
    fun unpinItem(messageId: String) = "pins_sheet.unpin:$messageId"
    /** 本文の中のカスタム絵文字の画像 (D-095) */
    fun inlineEmoji(code: String) = "channel.message.emoji:$code"
    const val EMOJI_PICKER = "emoji_picker"
    const val EMOJI_PICKER_SEARCH = "emoji_picker.search"
    fun emojiPickerItem(emojiCode: String) = "emoji_picker.item:$emojiCode"

    // プロフィール (管理者の操作。#43)
    /** 利用者の情報のシート (名前などを押すと開く) */
    const val USER_SHEET = "profile.user_sheet"
    const val PROFILE_DELETE_USER = "profile.delete_user"
    const val PROFILE_DELETE_USER_CONFIRM = "profile.delete_user_confirm"
}

/**
 * testTag を Android の resource-id としても公開する (UI Automator から By.res で探せるようにする)。
 * 画面の根元に 1 回付ければ子孫に効くが、ダイアログやボトムシートは別ウィンドウなので、その中身にも付ける。
 */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.exposeTestTags(): Modifier = semantics { testTagsAsResourceId = true }
