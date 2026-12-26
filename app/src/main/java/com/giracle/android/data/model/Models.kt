package com.giracle.android.data.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * バックエンド (giracle-backend) の応答に合わせたモデル。
 * 余計なキーは無視し (Json.ignoreUnknownKeys)、欠けやすいキーには既定値を置く。
 * Compose の再コンポジションを減らすため、表示に使うものは @Immutable を付ける。
 */

@Serializable
data class ApiResponse<T>(val message: String = "", val data: T)

@Serializable
data class MessageOnly(val message: String = "")

@Immutable
@Serializable
data class ServerConfig(
    val name: String = "Giracle",
    val introduction: String = "",
    @SerialName("RegisterAvailable") val registerAvailable: Boolean = true,
    @SerialName("RegisterInviteOnly") val registerInviteOnly: Boolean = false,
    @SerialName("RegisterAnnounceChannelId") val registerAnnounceChannelId: String = "",
    @SerialName("MessageMaxLength") val messageMaxLength: Int = 3000,
    @SerialName("MessageMaxFileSize") val messageMaxFileSize: Long = 512_000,
    @SerialName("BotEnabled") val botEnabled: Boolean = false,
    val isFirstUser: Boolean = false,
    /** サーバーが返さないとき null。backend 90f67fb (#187) 以降は返らない (D-133) */
    val defaultJoinChannel: List<Channel>? = null,
)

@Immutable
@Serializable
data class ChannelRef(val channelId: String)

@Immutable
@Serializable
data class RoleRef(val roleId: String)

@Immutable
@Serializable
data class User(
    val id: String,
    val name: String? = null,
    val selfIntroduction: String = "",
    val isBanned: Boolean = false,
    val isBot: Boolean = false,
    val isDeleted: Boolean = false,
    val createdAt: String? = null,
    @SerialName("ChannelJoin") val channelJoin: List<ChannelRef> = emptyList(),
    @SerialName("RoleLink") val roleLink: List<RoleRef> = emptyList(),
) {
    val displayName: String get() = name ?: "不明なユーザー"
}

@Immutable
@Serializable
data class Channel(
    val id: String,
    val name: String = "",
    val description: String = "",
    val isArchived: Boolean = false,
    val createdUserId: String = "",
    @SerialName("ChannelViewableRole") val viewableRole: List<RoleRef> = emptyList(),
)

@Immutable
@Serializable
data class UrlPreview(
    val id: Int = 0,
    val url: String = "",
    val type: String = "UNKNOWN",
    val title: String = "",
    val description: String = "",
    val faviconLink: String? = null,
    val imageLink: String? = null,
    val videoLink: String? = null,
)

@Immutable
@Serializable
data class FileAttached(
    val id: String,
    val userId: String = "",
    val channelId: String = "",
    val messageId: String? = null,
    val actualFileName: String = "",
    val savedFileName: String = "",
    val size: Long = 0,
    val type: String = "",
) {
    val isImage: Boolean get() = type.startsWith("image/")
}

@Immutable
@Serializable
data class ReactionSummary(
    val emojiCode: String,
    val count: Int,
    val includingYou: Boolean = false,
)

@Immutable
@Serializable
data class Message(
    val id: String,
    val channelId: String,
    val userId: String,
    val content: String = "",
    val isSystemMessage: Boolean = false,
    val isEdited: Boolean = false,
    val replyingMessageId: String? = null,
    val createdAt: String,
    @SerialName("MessageUrlPreview") val urlPreviews: List<UrlPreview> = emptyList(),
    @SerialName("MessageFileAttached") val files: List<FileAttached> = emptyList(),
    val reactionSummary: List<ReactionSummary> = emptyList(),
    /**
     * ピン留めされているか (backend #183)。null は、サーバーがこの項目を返さなかったこと
     * (ピン留めの無い古いサーバー、または WebSocket の新着のように項目が付かない応答)。D-091
     */
    val isPinned: Boolean? = null,
    /**
     * 送信を押した直後に、サーバーの応答を待たずに手元で出している仮のもの (D-071)。id はサーバーのものではない。
     * 保存しない (スナップショットにも入れない)
     */
    @kotlinx.serialization.Transient val pending: Boolean = false,
) {
    /** ピン留めされているか (分からなければ false) */
    val pinned: Boolean get() = isPinned == true
}

/** ピン留め一覧 (GET /message/pin) の 1 件。[pinnedBy] はピン留めした人の ID、[pinnedAt] はピン留めした時刻 */
@Immutable
data class PinnedMessage(val message: Message, val pinnedBy: String, val pinnedAt: String)

@Immutable
@Serializable
data class ImageSize(val width: Int, val height: Int)

@Serializable
data class HistoryResult(
    val history: List<Message> = emptyList(),
    @SerialName("ImageDimensions") val imageDimensions: Map<String, ImageSize> = emptyMap(),
    val atTop: Boolean = false,
    val atEnd: Boolean = false,
)

@Immutable
@Serializable
data class Reaction(
    val id: String = "",
    val userId: String,
    val channelId: String,
    val messageId: String,
    val emojiCode: String,
)

@Immutable
@Serializable
data class InboxItem(
    val type: String = "mention",
    val userId: String = "",
    val messageId: String,
    @SerialName("Message") val message: Message,
    val happendAt: String = "",
)

@Serializable
data class ReadTime(val userId: String = "", val channelId: String, val readTime: String)

@Immutable
@Serializable
data class Role(
    val id: String,
    val name: String = "",
    val color: String = "#ffffff",
    val createdUserId: String = "",
    val createdAt: String? = null,
    val manageServer: Boolean = false,
    val manageChannel: Boolean = false,
    val manageRole: Boolean = false,
    val manageUser: Boolean = false,
    val manageEmoji: Boolean = false,
)

@Immutable
@Serializable
data class CustomEmoji(val id: String = "", val code: String, val uploadedUserId: String = "")

@Serializable
data class NotificationConfig(
    /** 空なら、まだサーバーから取れていない (サーバーは必ず入れて返す) */
    val userId: String = "",
    val enabled: Boolean = true,
    val mode: String = "mention",
)

@Serializable
data class MutedChannel(val channelId: String, val mutedAt: String = "")

@Immutable
@Serializable
data class Session(
    val id: Int,
    val name: String = "",
    val userId: String = "",
    val thisIsYou: Boolean = false,
    val createdAt: String = "",
)

@Immutable
@Serializable
data class Invite(
    val id: Int,
    val inviteCode: String,
    val isActive: Boolean = true,
    val createdUserId: String = "",
    val usedCount: Int = 0,
    val maxUsage: Int = 0,
)

@Immutable
@Serializable
data class BotInfo(
    val id: String,
    val remoteUserId: String = "",
    val createdAt: String = "",
    val createdBy: String = "",
    val isApproved: Boolean = false,
    val remoteUserName: String? = null,
    val tokenCode: String? = null,
)

@Serializable
data class RequestLog(
    val id: String,
    val method: String = "",
    val path: String = "",
    val status: Int = 0,
    val userId: String? = null,
    val createdAt: String = "",
)

@Serializable
data class RequestLogCount(
    val date: String,
    val successCount: Int = 0,
    val errorCount: Int = 0,
    val otherCount: Int = 0,
)

/** DELETE server/delete-old-files の応答。1 回の上限 (500 件 × 10 回) に達すると hasMoreFiles = true */
@Serializable
data class DeleteOldFilesResult(val hasMoreFiles: Boolean = false)

@Serializable
data class LogGroupResult(
    val group: List<RequestLogCount> = emptyList(),
    val firstDayLog: List<RequestLog>? = null,
)

@Serializable
data class SignInResult(val userId: String)

@Serializable
data class ChannelIdResult(val channelId: String)

/** システムメッセージ本文 (JSON 文字列) */
@Serializable
data class SystemMessageBody(val targetUserId: String = "", val messageTerm: String = "") {
    /** 対象の人の名前の後ろに続ける文 (チャンネルの画面とホームの最後の発言で同じ文を使う。D-105) */
    val suffix: String get() = when (messageTerm) {
        "WELCOME" -> "さんが参加しました！ようこそ"
        "CHANNEL_JOIN" -> "さんがチャンネルへ参加しました！"
        "CHANNEL_LEFT" -> "さんがチャンネルを退出しました。"
        "CHANNEL_INVITED" -> "さんが招待されました！"
        "CHANNEL_KICKED" -> "さんがチャンネルからキックされました。"
        else -> " (システムメッセージ)"
    }
}

/** WebSocket の受信フレーム */
@Serializable
data class WsFrame(val signal: String, val data: kotlinx.serialization.json.JsonElement? = null)

@Serializable
data class VapidKey(val publicKey: String)

/** 管理者がパスワードをリセットしたときの、新しいパスワード (`POST /user/reset-password`) */
@Serializable
data class NewPassword(val newPassword: String)

/** サーバーが Web Push で送る通知の中身 (giracle-backend の PushPayload) */
@Serializable
data class PushPayload(
    val title: String = "",
    val body: String = "",
    val tag: String? = null,
    val data: PushData? = null,
)

@Serializable
data class PushData(
    val channelId: String? = null,
    val messageId: String? = null,
    /** "mention" / "reply" / "message" (「すべての新着」の、自分宛てでないもの) */
    val type: String? = null,
) {
    /** 自分へのメンション・返信か。種類が分からなければ、鳴る方に倒して自分宛てとみなす (D-161) */
    val forMe: Boolean get() = type != "message"
}
