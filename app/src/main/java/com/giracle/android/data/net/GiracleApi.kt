package com.giracle.android.data.net

import com.giracle.android.data.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InterruptedIOException

private val JSON_TYPE = "application/json".toMediaType()

/** アップロードするファイル (端末内の Uri を読み出した結果) */
class UploadFile(val name: String, val mime: String, val body: RequestBody)

/**
 * giracle-backend の HTTP API。
 * 関数名・引数は Web 版 (giracle-frontend-solid/src/api/domains) にそろえている。
 * JSON の解析は Dispatchers.Default で行い、UI スレッドを止めない。
 */
class GiracleApi(private val client: OkHttpClient, @Volatile var endpoint: Endpoint) {

    // ---------- 低レベル ----------

    private fun url(path: String, query: Map<String, Any?> = emptyMap()): HttpUrl =
        endpoint.api(path).apply {
            for ((k, v) in query) if (v != null) addQueryParameter(k, v.toString())
        }.build()

    private suspend fun raw(method: String, path: String, body: JsonElement? = null, query: Map<String, Any?> = emptyMap(), kind: RequestBudget.Kind? = null): String {
        val rb = when {
            body != null -> AppJson.encodeToString(JsonElement.serializer(), body).toRequestBody(JSON_TYPE)
            method == "GET" -> null
            else -> "{}".toRequestBody(JSON_TYPE)
        }
        val req = Request.Builder().url(url(path, query)).method(method, rb).apply { if (kind != null) tag(RequestBudget.Kind::class.java, kind) }.build()
        return client.fetchString(req)
    }

    // 通信から解析までを 1 つの withContext で囲み、呼んだ側 (多くはメインスレッド) へ戻るのを終わりの 1 回にする。
    // 別々に囲むと間で一度メインに戻り、メインが描画などで塞がっている間は解析が始まらない (D-068 の記録、D-078)。
    // 本文の読み出しは fetchString の中で IO に移り、終われば Default に戻る (メインは通らない)
    private suspend inline fun <reified T> call(method: String, path: String, body: JsonElement? = null, query: Map<String, Any?> = emptyMap(), kind: RequestBudget.Kind? = null): T =
        withContext(Dispatchers.Default) {
            val text = raw(method, path, body, query, kind)
            AppJson.decodeFromString(ApiResponse.serializer(serializer<T>()), text).data
        }

    private suspend fun callUnit(method: String, path: String, body: JsonElement? = null) {
        withContext(Dispatchers.Default) { raw(method, path, body) }
    }

    /**
     * サーバーが [refusal] の文で断ったら、頼んだとおりの状態に既になっているので、できたものとして扱う (#329、D-193)。
     * 応答だけが失われると OkHttp が同じ要求を送り直し、できているのに断られる。ほかの人や別の端末が先にしたときも同じ文で、結果は変わらない。
     * 文から言い切れない操作 (作成など) には使わない
     */
    private suspend fun orAlready(refusal: String, call: suspend () -> Unit) {
        try { call() } catch (e: ApiException) { if (serverText(e.body) != refusal) throw e }
    }

    private suspend fun multipart(method: String, path: String, fields: Map<String, String>, fileField: String, file: UploadFile): String {
        val mb = MultipartBody.Builder().setType(MultipartBody.FORM).apply {
            for ((k, v) in fields) addFormDataPart(k, v)
            addFormDataPart(fileField, file.name, file.body)
        }.build()
        return client.fetchString(Request.Builder().url(url(path)).method(method, mb).build())
    }

    private fun obj(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
        for ((k, v) in pairs) when (v) {
            null -> Unit
            is String -> put(k, v)
            is Number -> put(k, v)
            is Boolean -> put(k, v)
            is JsonElement -> put(k, v)
            is List<*> -> put(k, JsonArray(v.map { JsonPrimitive(it.toString()) }))
            else -> put(k, v.toString())
        }
    }

    // ---------- サーバー ----------

    suspend fun serverConfig(): ServerConfig = call("GET", "server/config")
    suspend fun customEmoji(): List<CustomEmoji> = call("GET", "server/custom-emoji")
    suspend fun changeServerInfo(name: String, introduction: String) =
        callUnit("POST", "server/change-info", obj("name" to name, "introduction" to introduction))

    /** [defaultJoinChannel] が null なら `DefaultJoinChannel` を送らない (送ると、サーバーは参加チャンネルを入れ直す。D-133) */
    suspend fun changeServerConfig(
        registerAvailable: Boolean, registerInviteOnly: Boolean, announceChannelId: String,
        messageMaxLength: Int, messageMaxFileSize: Long, defaultJoinChannel: List<String>?, botEnabled: Boolean,
    ) = callUnit(
        "POST", "server/change-config",
        obj(
            "RegisterAvailable" to registerAvailable, "RegisterInviteOnly" to registerInviteOnly,
            "RegisterAnnounceChannelId" to announceChannelId, "MessageMaxLength" to messageMaxLength,
            "MessageMaxFileSize" to messageMaxFileSize, "DefaultJoinChannel" to defaultJoinChannel,
            "BotEnabled" to botEnabled,
        ),
    )

    suspend fun changeServerBanner(file: UploadFile) { multipart("POST", "server/change-banner", emptyMap(), "banner", file) }
    suspend fun invites(): List<Invite> = call("GET", "server/get-invite")
    /** [maxUsage] は 1 以上か、無制限の -1 */
    suspend fun createInvite(code: String, maxUsage: Int) =
        callUnit("PUT", "server/create-invite", obj("inviteCode" to code, "maxUsage" to maxUsage))

    suspend fun deleteInvite(id: Int) = callUnit("DELETE", "server/delete-invite", obj("inviteId" to id))
    suspend fun uploadCustomEmoji(code: String, file: UploadFile) {
        multipart("PUT", "server/custom-emoji/upload", mapOf("emojiCode" to code), "emoji", file)
    }

    suspend fun deleteCustomEmoji(code: String) = callUnit("DELETE", "server/custom-emoji/delete", obj("emojiCode" to code))
    suspend fun storageUsage(): Long = call("GET", "server/storage-usage")

    /**
     * [olderThan] 以前 (ちょうども含む) に上げられた添付ファイルを、ファイルと記録の両方とも消す (manageServer)。
     * サーバーは ISO 8601 の文字列を受け付ける (LiveServerTest で確認)。まだ残っていれば true を返す
     */
    suspend fun deleteOldFiles(olderThan: java.time.Instant): Boolean =
        call<DeleteOldFilesResult>("DELETE", "server/delete-old-files", obj("deleteOlderThan" to olderThan.toString())).hasMoreFiles
    suspend fun logs(targetDate: String, cursorLogId: String?): List<RequestLog> =
        call("GET", "server/log", query = mapOf("targetDate" to targetDate, "cursorLogId" to cursorLogId))

    suspend fun logGroup(type: String?, userId: String?, cursorLogDate: String?, includeFirstLogs: Boolean): LogGroupResult =
        call(
            "GET", "server/log-group",
            query = mapOf("type" to type, "userId" to userId, "cursorLogDate" to cursorLogDate, "includeFirstLogs" to includeFirstLogs),
        )

    suspend fun setBotApproved(botId: String, approved: Boolean) =
        callUnit("POST", "server/bot/set-approve", obj("botId" to botId, "isApproved" to approved))

    // ---------- ユーザー ----------

    suspend fun signIn(username: String, password: String): SignInResult =
        call("POST", "user/sign-in", obj("username" to username, "password" to password))

    suspend fun signUp(username: String, password: String, inviteCode: String?) =
        callUnit("PUT", "user/sign-up", obj("username" to username, "password" to password, "inviteCode" to inviteCode?.ifBlank { null }))

    suspend fun signOut() = callUnit("POST", "user/sign-out")
    suspend fun verifyToken(): SignInResult = call("GET", "user/verify-token")
    /** [bulk] は、発言した人の名前などをまとめて取るとき。履歴・一覧の分をふさがない (D-209) */
    suspend fun userInfo(userId: String, bulk: Boolean = false): User =
        call("GET", "user/info/$userId", kind = if (bulk) RequestBudget.Kind.Name else null)
    suspend fun onlineUsers(): List<String> = call("GET", "user/get-online")
    suspend fun userList(length: Int = 30, cursorUserId: String? = null, username: String? = null, joinedChannel: String? = null): List<User> =
        call("GET", "user/list", query = mapOf("length" to length, "cursorUserId" to cursorUserId, "username" to username, "joinedChannel" to joinedChannel))

    suspend fun changeIcon(file: UploadFile) { multipart("POST", "user/change-icon", emptyMap(), "icon", file) }
    suspend fun changeBanner(file: UploadFile) { multipart("POST", "user/change-banner", emptyMap(), "banner", file) }
    /**
     * 「現在のパスワードが違う」と断られたら、もう [new] に変わっていないかを確かめる (#329、D-193)。応答だけが失われると、変わっているのに
     * そう断られ、利用者は前のパスワードのままだと思ってしまう。[new] から [new] へ変えられれば、今のパスワードは [new]
     */
    suspend fun changePassword(current: String, new: String) {
        suspend fun change(from: String) = callUnit("POST", "user/change-password", obj("currentPassword" to from, "newPassword" to new))
        try {
            change(current)
        } catch (e: ApiException) {
            if (serverText(e.body) != "Current password is incorrect" || current == new) throw e
            try { change(new) } catch (_: ApiException) { throw e }
        }
    }

    suspend fun profileUpdate(name: String?, selfIntroduction: String?) =
        callUnit("POST", "user/profile-update", obj("name" to name, "selfIntroduction" to selfIntroduction))

    suspend fun sessions(cursor: Int = 1): List<Session> = call("GET", "user/session", query = mapOf("cursor" to cursor))
    suspend fun changeSessionName(sessionId: Int, name: String) =
        callUnit("POST", "user/change-session-name", obj("sessionId" to sessionId, "name" to name))

    suspend fun deleteSession(sessionId: Int) = callUnit("DELETE", "user/session", obj("sessionId" to sessionId))
    suspend fun ban(userId: String) = callUnit("POST", "user/ban", obj("userId" to userId))
    suspend fun unban(userId: String) = callUnit("POST", "user/unban", obj("userId" to userId))
    /** ユーザーの削除 (論理削除。メッセージは残り、セッション・通知・その人の Bot は消える)。manageUser 権限。#43 */
    suspend fun deleteUser(userId: String) = callUnit("DELETE", "user", obj("userId" to userId))

    /** 管理者 (manageServer) が、自分より下のロールのユーザーのパスワードを作り直す。新しいパスワードを返す */
    suspend fun resetPassword(userId: String): String =
        call<com.giracle.android.data.model.NewPassword>("POST", "user/reset-password", obj("targetUserId" to userId)).newPassword

    fun iconUrl(userId: String) = endpoint.apiUrl("user/icon/$userId")
    fun bannerUrl(userId: String) = endpoint.apiUrl("user/banner/$userId")
    fun fileUrl(fileId: String) = endpoint.apiUrl("message/file/$fileId")
    fun customEmojiUrl(code: String) = endpoint.apiUrl("server/custom-emoji/$code")
    fun serverBannerUrl() = endpoint.apiUrl("server/banner")
    fun urlThumbnail(target: String, favicon: Boolean = false): String =
        endpoint.api("message/url-thumbnail").addQueryParameter("targetUrl", target)
            .addQueryParameter("forFavicon", favicon.toString()).build().toString()

    // ---------- チャンネル ----------

    suspend fun channelList(): List<Channel> = call("GET", "channel/list")
    suspend fun channelInfo(channelId: String): Channel = call("GET", "channel/get-info/$channelId")
    suspend fun joinChannel(channelId: String) =
        orAlready("Already joined") { callUnit("POST", "channel/join", obj("channelId" to channelId)) }

    suspend fun leaveChannel(channelId: String) =
        orAlready("You are not joined this channel") { callUnit("POST", "channel/leave", obj("channelId" to channelId)) }

    suspend fun createChannel(name: String, description: String): ChannelIdResult =
        call("PUT", "channel/create", obj("channelName" to name, "description" to description))

    suspend fun deleteChannel(channelId: String) = callUnit("DELETE", "channel/delete", obj("channelId" to channelId))
    suspend fun updateChannel(channelId: String, name: String? = null, description: String? = null, isArchived: Boolean? = null, viewableRole: List<String>? = null) =
        callUnit(
            "POST", "channel/update",
            obj("channelId" to channelId, "name" to name, "description" to description, "isArchived" to isArchived, "viewableRole" to viewableRole),
        )

    suspend fun invite(channelId: String, userId: String) = callUnit("POST", "channel/invite", obj("channelId" to channelId, "userId" to userId))
    suspend fun kick(channelId: String, userId: String) = callUnit("POST", "channel/kick", obj("channelId" to channelId, "userId" to userId))

    /**
     * 履歴取得。応答は常に新しい順。fetchLength はサーバー側で最大 30。
     * POST だが、回数制限では読み込みとして数える (D-209)。送ったものが届いたかの確かめ [forSend] は、送信の続きとして先に通す
     */
    suspend fun history(channelId: String, messageIdFrom: String? = null, messageTimeFrom: String? = null, fetchLength: Int = 30, direction: String = "older", forSend: Boolean = false): HistoryResult =
        call(
            "POST", "channel/get-history/$channelId",
            obj("messageIdFrom" to messageIdFrom, "messageTimeFrom" to messageTimeFrom, "fetchLength" to fetchLength, "fetchDirection" to direction),
            kind = if (forSend) RequestBudget.Kind.Write else RequestBudget.Kind.Read,
        )

    // ---------- メッセージ ----------

    suspend fun message(messageId: String): Message = call("GET", "message/$messageId")
    suspend fun hasNew(): Map<String, Boolean> = call("GET", "message/get-new")
    suspend fun readTimes(): List<ReadTime> = call("GET", "message/read-time/get")
    suspend fun updateReadTime(channelId: String, readTime: String) =
        callUnit("POST", "message/read-time/update", obj("channelId" to channelId, "readTime" to readTime))

    /**
     * 発言を送る。2 回届くと二重の発言になるので、OkHttp に内側で送り直させない (#327、D-176)。
     * 届いたか分からない切れ方をしたら [MaybeDeliveredException] を投げる
     */
    suspend fun send(channelId: String, text: String, fileIds: List<String>, replyingMessageId: String?): Message {
        // 通信から解析までを 1 つの withContext で囲み、メインスレッドへ戻るのを終わりの 1 回にする (D-078)。
        // 以前は通信 (IO) と解析 (Default) を別々に囲んでいて、間でメインに戻っていた。押した直後はメインが描画で塞がりやすく、
        // その間解析が始まらなかった (D-068 の記録)。http_body は本文を読み終えた時点、parsed は解析を終えた時点で、どちらもメインに戻る前に記録する (#70)
        return withContext(Dispatchers.Default) {
            val json = obj("channelId" to channelId, "message" to text, "fileIds" to fileIds, "replyingMessageId" to replyingMessageId)
            val body = SendOnceBody(AppJson.encodeToString(JsonElement.serializer(), json).toRequestBody(JSON_TYPE))
            val res = try {
                client.fetchString(Request.Builder().url(url("message/send")).post(body).build())
            } catch (e: IOException) {
                // 時間切れは含めない (サーバーがまだ処理しているかもしれず、すぐ確かめても分からない。送信待ちに任せる)
                if (body.started && e !is ApiException && e !is InterruptedIOException) throw MaybeDeliveredException(e)
                throw e
            }
                .also { com.giracle.android.data.SendTrace.mark("http_body") }
            AppJson.decodeFromString(ApiResponse.serializer(Message.serializer()), res).data
                .also { com.giracle.android.data.SendTrace.mark("parsed") }
        }
    }

    suspend fun edit(messageId: String, text: String) =
        orAlready("Message is already same") { callUnit("POST", "message/edit", obj("messageId" to messageId, "message" to text)) }

    suspend fun delete(messageId: String) =
        orAlready("Message not found") { callUnit("DELETE", "message/delete", obj("messageId" to messageId)) }

    suspend fun react(messageId: String, channelId: String, emojiCode: String) =
        orAlready("You already reacted this message") {
            callUnit("POST", "message/emoji-reaction", obj("messageId" to messageId, "channelId" to channelId, "emojiCode" to emojiCode))
        }

    suspend fun unreact(messageId: String, channelId: String, emojiCode: String) =
        orAlready("Reaction does not exist") {
            callUnit("DELETE", "message/delete-emoji-reaction", obj("messageId" to messageId, "channelId" to channelId, "emojiCode" to emojiCode))
        }

    suspend fun whoReacted(messageId: String, emojiCode: String, cursor: Int = 1): List<String> =
        call("GET", "message/who-reacted", query = mapOf("messageId" to messageId, "emojiCode" to emojiCode, "cursor" to cursor))

    // ---------- ピン留め (backend #183、D-091) ----------

    suspend fun pin(messageId: String) = orAlready("Already pinned") { callUnit("POST", "message/pin", obj("messageId" to messageId)) }
    suspend fun unpin(messageId: String) = orAlready("Message is not pinned") { callUnit("DELETE", "message/pin", obj("messageId" to messageId)) }

    /**
     * チャンネルのピン留め一覧。ピン留めした順 (新しい順)。[cursorMessageId] より後 (古い側) を返す (それ自身は含まない)。
     * 各要素は履歴と同じメッセージの形に pinnedBy・pinnedAt が付いたもの。fetchLength は 1〜30
     */
    suspend fun pinned(channelId: String, cursorMessageId: String? = null, fetchLength: Int = 30): List<PinnedMessage> =
        withContext(Dispatchers.Default) {
            val text = raw("GET", "message/pin", query = mapOf("channelId" to channelId, "cursorMessageId" to cursorMessageId, "fetchLength" to fetchLength))
            val items = AppJson.decodeFromString(ApiResponse.serializer(JsonArray.serializer()), text).data
            items.map { e ->
                val o = e.jsonObject
                PinnedMessage(
                    message = AppJson.decodeFromJsonElement(Message.serializer(), o),
                    pinnedBy = o["pinnedBy"]?.jsonPrimitive?.content.orEmpty(),
                    pinnedAt = o["pinnedAt"]?.jsonPrimitive?.content.orEmpty(),
                )
            }
        }

    suspend fun inbox(): List<InboxItem> = call("GET", "message/inbox")
    suspend fun inboxRead(messageId: String) = callUnit("POST", "message/inbox/read", obj("messageId" to messageId))
    suspend fun inboxClear() = callUnit("POST", "message/inbox/clear")

    /**
     * backend `1bf0ee6` では、[hasUrlPreview] か [hasFileAttachment] を付けると必ず 500 になる (S-15、D-217)。
     * [scan] は、応答をアプリで絞るために続けて取るとき。履歴・一覧の分を使い切らない
     */
    suspend fun search(
        content: String?, channelId: String?, userId: String?, hasUrlPreview: Boolean?, hasFileAttachment: Boolean?,
        loadIndex: Int, sort: String, scan: Boolean = false,
    ): List<Message> = call(
        "GET", "message/search",
        query = mapOf(
            "content" to content?.ifBlank { null }, "channelId" to channelId?.ifBlank { null },
            "userId" to userId?.ifBlank { null }, "hasUrlPreview" to hasUrlPreview,
            "hasFileAttachment" to hasFileAttachment, "loadIndex" to loadIndex, "sort" to sort,
        ),
        kind = if (scan) RequestBudget.Kind.Scan else null,
    )

    /** ファイルをアップロードし、ファイル ID を返す */
    suspend fun uploadFile(channelId: String, file: UploadFile): String {
        // call と同じく、通信から解析までを 1 つの withContext で囲む (D-078)
        return withContext(Dispatchers.Default) {
            val text = multipart("POST", "message/file/upload", mapOf("channelId" to channelId), "file", file)
            val root = AppJson.parseToJsonElement(text).jsonObject
            root["data"]!!.jsonObject["fileId"]!!.jsonObject["id"]!!.jsonPrimitive.content
        }
    }

    // ---------- ロール ----------

    suspend fun roles(): List<Role> = call("GET", "role/list")
    suspend fun role(roleId: String): Role = call("GET", "role/$roleId")
    suspend fun createRole(name: String) = callUnit("PUT", "role/create", obj("roleName" to name, "rolePower" to JsonObject(emptyMap())))
    suspend fun updateRole(role: Role) = callUnit(
        "POST", "role/update",
        obj(
            "roleId" to role.id,
            "roleData" to obj(
                "name" to role.name, "color" to role.color, "manageServer" to role.manageServer,
                "manageChannel" to role.manageChannel, "manageRole" to role.manageRole,
                "manageUser" to role.manageUser, "manageEmoji" to role.manageEmoji,
            ),
        ),
    )

    suspend fun deleteRole(roleId: String) = callUnit("DELETE", "role/delete", obj("roleId" to roleId))
    suspend fun linkRole(userId: String, roleId: String) = callUnit("POST", "role/link", obj("userId" to userId, "roleId" to roleId))
    suspend fun unlinkRole(userId: String, roleId: String) = callUnit("POST", "role/unlink", obj("userId" to userId, "roleId" to roleId))

    // ---------- 通知 ----------

    suspend fun notificationConfig(): NotificationConfig = call("GET", "notification/config")
    suspend fun updateNotificationConfig(enabled: Boolean?, mode: String?): NotificationConfig =
        call("POST", "notification/config", obj("enabled" to enabled, "mode" to mode))

    /** Web Push 用の VAPID 公開鍵。サーバーで未設定なら 503 */
    suspend fun vapidPublicKey(): String = call<VapidKey>("GET", "notification/vapid-public-key").publicKey

    /** プッシュ通知の端末登録。UnifiedPush の宛先は Web Push と同じ形式なので platform は "web" */
    suspend fun deviceRegister(endpoint: String, p256dh: String, auth: String, deviceName: String) = callUnit(
        "POST", "notification/device/register",
        obj("token" to endpoint, "platform" to "web", "keys" to obj("p256dh" to p256dh, "auth" to auth), "deviceName" to deviceName),
    )

    suspend fun deviceUnregister(endpoint: String) = callUnit("POST", "notification/device/unregister", obj("token" to endpoint))

    suspend fun mutedChannels(): List<MutedChannel> = call("GET", "notification/muted-channels")
    suspend fun muteChannel(channelId: String) = callUnit("POST", "notification/mute-channel", obj("channelId" to channelId))
    suspend fun unmuteChannel(channelId: String) = callUnit("POST", "notification/unmute-channel", obj("channelId" to channelId))

    // ---------- Bot ----------

    suspend fun myBots(query: String? = null, cursorBotId: String? = null): List<BotInfo> =
        call("GET", "bot/list", query = mapOf("length" to 50, "query" to query?.ifBlank { null }, "cursorBotId" to cursorBotId))

    suspend fun allBots(query: String? = null, cursorBotId: String? = null): List<BotInfo> =
        call("GET", "bot/all", query = mapOf("length" to 50, "query" to query?.ifBlank { null }, "cursorBotId" to cursorBotId))

    suspend fun botByRemoteUser(remoteUserId: String): BotInfo = call("GET", "bot/$remoteUserId")
    suspend fun createBot(name: String, introduction: String?) =
        callUnit("PUT", "bot", obj("name" to name, "introduction" to introduction?.ifBlank { null }))

    suspend fun updateBot(botId: String, name: String?, selfIntroduction: String?) =
        callUnit("POST", "bot", obj("botId" to botId, "name" to name, "selfIntroduction" to selfIntroduction))

    suspend fun deleteBot(botId: String) = callUnit("DELETE", "bot", obj("botId" to botId))
    suspend fun changeBotIcon(botId: String, file: UploadFile) { multipart("POST", "bot/change-icon", mapOf("botId" to botId), "icon", file) }
}
