package com.giracle.android.data.net

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** 失敗を、画面に出す日本語にする (D-188)。サーバーの知らない文は、英語のまま出す */
fun Throwable.readable(): String = when (this) {
    is ApiException -> readable()
    is UnknownHostException -> "サーバーが見つかりません"
    is ConnectException -> "サーバーに接続できません"
    is SSLException -> "サーバーと安全に通信できません"
    is InterruptedIOException -> "通信がタイムアウトしました"
    is SocketException, is EOFException, is MaybeDeliveredException -> "通信が途中で切れました"
    is FileNotFoundException -> "ファイルを読めませんでした"
    is SerializationException -> "サーバーの返事を読み取れませんでした。Giracle のサーバーか確かめてください"
    // 応答の前に切れると、OkHttp は EOFException を「unexpected end of stream on (URL)」で包む。コルーチンを越えると、もう 1 段包まれる
    else -> if (generateSequence(cause) { it.cause }.take(5).any { it is EOFException }) "通信が途中で切れました" else message ?: toString()
}

private fun ApiException.readable(): String {
    val text = serverText(body)
    known(text)?.let { return it }
    val isPage = body.trimStart().startsWith("<")
    // 中継の返す文 (「error code: 502」など) は、利用者の役に立たないので出さない
    val shown = text.takeIf { !isPage && it.isNotBlank() && it.length <= MAX_SHOWN && code < 500 }
    val detail = shown?.let { " ($it)" }.orEmpty()
    return when {
        code == 413 -> "ファイルが大きすぎます"
        code == 429 -> "操作が多すぎます。少し待ってください"
        code == 500 -> "サーバーが処理できませんでした ($code)"
        code > 500 -> "サーバーが応答していません ($code)。少し待ってから試してください"
        // ログイン画面での URL の間違いのほか、中継や、つないでいる Wi-Fi の案内ページのこともある
        isPage -> "Giracle のサーバーからの返事ではありません ($code)。URL とネットワークを確かめてください"
        code == 401 -> "権限がないか、ログインが切れています$detail"
        code == 404 -> "見つかりません$detail"
        else -> shown ?: "エラー ($code)"
    }
}

private const val MAX_SHOWN = 200

/** 応答の本文から、サーバーの文を取り出す。`{"message":"…"}` の形と、文だけの形がある */
internal fun serverText(body: String): String {
    val t = body.trim()
    if (!t.startsWith("{") && !t.startsWith("\"")) return t
    val text = when (val json = runCatching { AppJson.parseToJsonElement(t) }.getOrNull()) {
        is JsonObject -> json["message"] as? JsonPrimitive
        is JsonPrimitive -> json
        else -> return t
    }
    return text?.contentOrNull.orEmpty()
}

private fun known(text: String): String? = KNOWN[text]
    ?: TOO_LONG.matchEntire(text)?.let { "メッセージが長すぎます (${it.groupValues[1]} 文字まで)" }

private val TOO_LONG = Regex("""Message is too long\. Maximum length is (\d+)""")

/** backend (`ab702f7`) の文。サーバーの文が変わると英語に戻るだけで、壊れはしない */
private val KNOWN = mapOf(
    // ログイン・登録・自分の設定
    "Auth info is incorrect" to "ユーザー名かパスワードが違います",
    "Current password is incorrect" to "現在のパスワードが違います",
    "User is banned" to "このユーザーは利用を止められています",
    "User is deleted" to "このユーザーは削除されています",
    "You cannot login as bot user" to "Bot のユーザーではログインできません",
    "User registration is disabled" to "このサーバーは新規登録を受け付けていません",
    "Invite code is invalid" to "招待コードが違います",
    "Invite code reached maximum limit" to "この招待コードは、使える回数の上限に達しています",
    "User already exists" to "同じ名前のユーザーがいます",
    "Invalid token" to "ログインが切れています",
    "Unauthorized" to "ログインが切れています",
    "You cannot delete your active session" to "今使っているログインは、ここからは消せません",
    // 送信・編集・ファイル
    "Message is empty" to "メッセージが空です",
    "Message is already same" to "内容が変わっていません",
    "Message not found" to "メッセージが見つかりません。削除された可能性があります",
    "Message not found or is private" to "メッセージが見つかりません。削除された可能性があります",
    "Replying message not found" to "返信先のメッセージが見つかりません。削除された可能性があります",
    "Replying message not found in this channel" to "返信先のメッセージが、このチャンネルにありません",
    "Attached file not found" to "添付したファイルがサーバーに見つかりません。付け直してください",
    "Invalid file attachment" to "このファイルは添付できません。付け直してください",
    "You are not sender of this message" to "ほかの人のメッセージは編集できません",
    "You are not owner of this message" to "ほかの人のメッセージは削除できません",
    "File size is too large" to "ファイルが大きすぎます",
    "Emoji's file size is too large" to "ファイルが大きすぎます",
    "File type is invalid" to "この種類のファイルは使えません",
    "You already reacted this message" to "同じリアクションを付けています",
    "You can't react more than 10 times" to "1 人が 1 つのメッセージに付けられるリアクションは 10 個までです",
    "Reaction does not exist" to "リアクションは既に外れています",
    "Already pinned" to "既にピン留めされています",
    "Message is not pinned" to "ピン留めは既に外れています",
    // チャンネル
    "Channel not found" to "チャンネルが見つかりません。削除されたか、見る権限がありません",
    "You are not joined this channel" to "このチャンネルに参加していません",
    "You are not joined to this channel" to "このチャンネルに参加していません",
    "You are not joined this channel or channel not found" to "このチャンネルに参加していません",
    "You are not allowed to view this channel" to "このチャンネルを見る権限がありません",
    "You can't search this channel due to visibility restrictions" to "このチャンネルを見る権限がありません",
    "Already joined" to "既に参加しています",
    // 権限・管理
    "Role level not enough" to "この操作をする権限がありません",
    "Role level not enough or role not found" to "このロールを扱う権限がないか、ロールが見つかりません",
    "Role power is too powerful" to "自分より強いロールにはできません",
    "Role name already exists" to "同じ名前のロールがあります",
    "Role already linked" to "既にこのロールが付いています",
    "Role not linked to user" to "このロールは付いていません",
    "User not found" to "ユーザーが見つかりません",
    "You can't ban higher role level user" to "自分より強いロールのユーザーは BAN できません",
    "You can't unban higher role level user" to "自分より強いロールのユーザーの BAN は解除できません",
    "You can't delete higher role level user" to "自分より強いロールのユーザーは削除できません",
    "You can't reset higher role level user" to "自分より強いロールのユーザーのパスワードは変えられません",
    "Emoji code already exists" to "同じ名前の絵文字があります",
    "Emoji code cannot contain spaces" to "絵文字の名前に空白は使えません",
    "Emoji code cannot contain full-width characters" to "絵文字の名前に全角文字は使えません",
    "Not Found :(" to "サーバーにこの機能がありません。URL が違うか、サーバーが古い可能性があります",
    // 入力の形が合わないとき (長すぎる名前など) も、同じ名前のチャンネル・招待コードがあるときも、サーバーの中の失敗も、この文と 500 で返る
    "somethin went wrong :(" to "サーバーが処理できませんでした (500)。入力が長すぎる、同じ名前が既にある、サーバー側の問題のどれかです",
)
