package com.lilt.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only these business responses have been treated as credential rejection by Lilt. */
internal fun isLoginRejection(gateway: Int?, business: Int?): Boolean =
    gateway == 0 && (business == 1000 || business == 104400 || business == 104401)

// JSONObject.optInt truncates fractional numbers and wraps out-of-range values.
internal fun JSONObject.statusCode(name: String): Int? = opt(name)?.toString()?.toIntOrNull()

internal data class MusicSession(
    val musicId: String,
    val musicKey: String,
    val loginType: Int,
    val createdAt: Long = 0,
    val expiresIn: Long = 0,
    val name: String = "",
    val avatar: String = "",
    val encryptUin: String = "",
    val openId: String = "",
    val refreshToken: String = "",
    val unionId: String = "",
    val refreshKey: String = "",
    val device: LoginDevice? = null,
    // QQ OAuth metadata is separate from the music key's lifetime. Older installs lack both.
    val accessToken: String = "",
    val accessTokenExpiry: Long = 0,
) {
    val expiresAt: Long? get() = if (createdAt > 0 && expiresIn > 0 && expiresIn <= Long.MAX_VALUE - createdAt)
        createdAt + expiresIn else null
    val renewAt: Long? get() = expiresAt?.minus((expiresIn / 10).coerceAtMost(6 * 3600L))
    fun validAt(now: Long): Boolean = identified && (expiresAt?.let { now < it } ?: true)
    val valid: Boolean get() = validAt(System.currentTimeMillis() / 1000)
    fun sameAccount(other: MusicSession) = musicId == other.musicId && loginType == other.loginType
    /** A musickey's expiry does not imply that its refresh material has expired too. */
    val canRefresh: Boolean get() = identified && (refreshKey.isNotBlank() || refreshToken.isNotBlank())
    private val identified: Boolean get() = musicId.toLongOrNull()?.let { it > 0 } == true && musicKey.isNotBlank() && loginType in 1..2
    val profile: Profile get() = Profile(name.ifBlank { musicId }, avatar, musicId, if (loginType == 1) "微信登录" else "QQ 登录")
    val cookie: String get() = "uin=$musicId; qqmusic_uin=$musicId; qm_keyst=$musicKey; qqmusic_key=$musicKey"

    /** The request identity: the registered login device when there is one, as the official client sends. */
    fun comm(): JSONObject = (device?.comm() ?: JSONObject().put("ct", 11).put("cv", 14090008).put("v", 14090008)
        .put("chid", "10003505").put("tmeAppID", "qqmusic"))
        .put("qq", musicId).put("authst", musicKey).put("tmeLoginType", loginType)

    /** LoginServer.Login uses different wire types for QQ and WeChat. Keep the stored ID as text. */
    fun renewalParameters(): JSONObject = JSONObject().apply {
        put("loginMode", 2)
        put("openid", openId)
        put("refresh_token", refreshToken)
        put("musickey", musicKey)
        put("refresh_key", refreshKey)
        if (loginType == 2) {
            val id = musicId.toLongOrNull()?.takeIf { it > 0 }
                ?: throw MusicApiException("本地登录账号标识无效")
            put("musicid", id)
            put("access_token", accessToken)
            put("expired_in", accessTokenExpiry)
        } else {
            put("str_musicid", musicId)
            put("unionid", unionId)
        }
    }

    /** A renewal can rotate only some credentials or omit display metadata. */
    fun mergeRenewal(fresh: MusicSession): MusicSession {
        if (!sameAccount(fresh)) return fresh // SessionRenewal rejects mismatched replies before saving.
        return fresh.copy(
            openId = fresh.openId.ifEmpty { openId }, refreshToken = fresh.refreshToken.ifEmpty { refreshToken },
            unionId = fresh.unionId.ifEmpty { unionId }, refreshKey = fresh.refreshKey.ifEmpty { refreshKey },
            name = fresh.name.ifEmpty { name }, avatar = fresh.avatar.ifEmpty { avatar },
            encryptUin = fresh.encryptUin.ifEmpty { encryptUin }, device = device,
            accessToken = fresh.accessToken.ifEmpty { accessToken },
            accessTokenExpiry = if (fresh.accessTokenExpiry > 0 || fresh.accessToken.isNotEmpty() && fresh.accessToken != accessToken)
                fresh.accessTokenExpiry else accessTokenExpiry,
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("musicid", musicId); put("musickey", musicKey); put("loginType", loginType)
        put("musickeyCreateTime", createdAt); put("keyExpiresIn", expiresIn)
        put("nick", name); put("logo", avatar); put("encryptUin", encryptUin)
        put("openid", openId); put("refresh_token", refreshToken); put("unionid", unionId); put("refresh_key", refreshKey)
        if (accessToken.isNotEmpty()) put("access_token", accessToken)
        if (accessTokenExpiry > 0) put("expired_at", accessTokenExpiry)
        device?.let { put("device", it.toJson()) }
    }

    companion object {
        fun fromJson(data: JSONObject) = MusicSession(
            data.opt("musicid")?.toString().orEmpty(), data.text("musickey"), data.optInt("loginType"),
            data.number("musickeyCreateTime"), data.number("keyExpiresIn"), data.text("nick"), data.text("logo"),
            data.text("encryptUin"), data.text("openid"), data.text("refresh_token"), data.text("unionid"), data.text("refresh_key"),
            LoginDevice.fromJson(data.optJSONObject("device")), data.text("access_token"), data.number("expired_at"),
        )

        /**
         * Decodes music.login / QQConnectLogin replies. WeChat (type 1) identifies the
         * account by str_musicid; optional expiry fields may arrive as numeric strings.
         */
        fun fromLoginResponse(body: JSONObject, expectedType: Int, key: String = "req"): MusicSession {
            val gateway = body.statusCode("code") ?: throw MusicApiException("QQ 音乐返回的登录状态无效（L202）")
            // A gateway error may have no per-request envelope. It cannot invalidate a session.
            if (gateway != 0) throw MusicApiException("QQ 音乐登录请求失败（服务码 $gateway）", gateway)
            val req = body.optJSONObject(key) ?: throw MusicApiException("QQ 音乐未返回登录状态（L202）")
            val business = req.statusCode("code") ?: throw MusicApiException("QQ 音乐返回的登录状态无效（L202）")
            if (business != 0) {
                throw MusicApiException("QQ 音乐登录请求失败（服务码 $gateway/$business）", business,
                    loginRejected = isLoginRejection(gateway, business))
            }
            val data = req.optJSONObject("data") ?: throw MusicApiException("QQ 音乐未返回登录数据（L203）")
            val id = (if (expectedType == 1) data.text("str_musicid") else "").ifEmpty { data.opt("musicid")?.toString().orEmpty().trim() }
            if ((id.toLongOrNull() ?: 0) <= 0) throw MusicApiException("QQ 音乐返回的账号标识无效（L204）")
            val musicKey = data.text("musickey").ifEmpty { throw MusicApiException("QQ 音乐未返回登录凭据（L205）") }
            val loginType = data.number("loginType").toInt().let { if (it == 0 && expectedType == 1) 1 else it }
            if (loginType != expectedType) throw MusicApiException("QQ 音乐返回未支持的登录类型（$loginType）")
            val session = MusicSession(id, musicKey, loginType, data.number("musickeyCreateTime"), data.number("keyExpiresIn"),
                data.text("nick"), data.text("logo"), data.text("encryptUin"), data.text("openid"), data.text("refresh_token"),
                data.text("unionid"), data.text("refresh_key"),
                accessToken = if (expectedType == 2) data.text("access_token") else "",
                accessTokenExpiry = if (expectedType == 2) data.number("expired_at", "expired_in").coerceAtLeast(0L) else 0L)
            if (!session.valid) throw MusicApiException("QQ 音乐返回的凭据已过期，请稍后重试")
            return session
        }
    }
}

/** Only the service credential is persisted, encrypted using an app-scoped Keystore key. */
internal class MusicSessionStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "music-session.enc"))
    private val keyAlias = "${context.packageName}.music-session"

    fun read(): MusicSession? {
        if (!file.baseFile.exists()) return null
        val buffer = ByteBuffer.wrap(file.readFully())
        val ivLength = buffer.get().toInt()
        require(ivLength == 12)
        val iv = ByteArray(ivLength).also(buffer::get)
        val encrypted = ByteArray(buffer.remaining()).also(buffer::get)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        return MusicSession.fromJson(JSONObject(String(cipher.doFinal(encrypted), Charsets.UTF_8)))
    }

    fun write(session: MusicSession) {
        require(session.valid || session.canRefresh)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(session.toJson().toString().toByteArray(Charsets.UTF_8))
        val bytes = ByteBuffer.allocate(1 + cipher.iv.size + encrypted.size)
            .put(cipher.iv.size.toByte()).put(cipher.iv).put(encrypted).array()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw MusicApiException("无法安全保存登录状态，请重试", cause = error)
        }
    }

    fun clear() { file.delete() }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }
}
