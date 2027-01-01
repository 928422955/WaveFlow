package dev.waveflow.android

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.waveflow_mobile.MediaLibrary
import uniffi.waveflow_mobile.connectSource
import uniffi.waveflow_mobile.restoreSource

internal data class SavedServer(
    val id: String,
    val type: Provider,
    val address: String,
    val username: String,
    val savedAt: Long,
) {
    val label get() = address.substringAfter("://").trimEnd('/')
}

private const val SERVER_KEY = "server_sessions_v1"

/** 只在用户选择保持登录时保存媒体令牌。每个账号独立加密，界面只持有展示信息。 */
internal class SavedServers(context: Context) {
    private val records = context.getSharedPreferences(SERVER_KEY, Context.MODE_PRIVATE)

    /** 系统密钥不可用时不回退到明文存储。 */
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(SERVER_KEY, null) as? SecretKey
        if (existing != null) {
            return existing
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(SERVER_KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    /** 区分协议、服务器和实际用户 ID，不依赖显示名或登录时的设备编号。 */
    fun identity(connection: MediaLibrary): String =
        UUID.nameUUIDFromBytes(connection.downloadScope().toByteArray()).toString()

    /** 记录编号参与认证，防止不同服务器之间误用登录信息。 */
    private fun read(id: String, secret: SecretKey): JSONObject {
        val bytes = Base64.decode(requireNotNull(records.getString(id, null)), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(id.toByteArray())
        return JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
    }

    /** 冷启动只读本机目录，损坏的单条记录不影响其他服务器或本地影片。 */
    suspend fun list(): List<SavedServer> = withContext(Dispatchers.IO) {
        val ids = records.all.keys
        if (ids.isEmpty()) {
            return@withContext emptyList()
        }
        val secret = runCatching { key() }.getOrNull() ?: return@withContext emptyList()
        ids.mapNotNull { id ->
            runCatching {
                val data = read(id, secret)
                val type = Provider.entries.first { it.persistent && it.key == data.getString("provider") }
                val address = data.getString("address")
                require(mediaAddress(address, type)?.toString() == address)
                SavedServer(id, type, address, data.getString("username"), data.getLong("savedAt"))
            }.getOrNull()
        }.sortedByDescending { it.savedAt }
    }

    /** 仅点选对应服务器后恢复会话；校验完成前不发出网络请求。 */
    suspend fun restore(server: SavedServer): MediaLibrary {
        val connection = if (server.type.mediaServer) {
            val session = withContext(Dispatchers.IO) {
                runCatching { read(server.id, key()).getString("session") }.getOrNull()
            } ?: throw DownloadError(R.string.server_expired)
            restoreSource(server.type.key, server.address, session)
        } else {
            connectSource(server.type.key, server.address, "", "")
        }
        if (identity(connection) != server.id) {
            connection.close()
            throw DownloadError(R.string.server_expired)
        }
        return connection
    }

    /** 每次登录都使用新随机向量；必须核对 commit 返回值才能提示保存成功。 */
    @SuppressLint("UseKtx")
    suspend fun save(type: Provider, address: String, username: String, connection: MediaLibrary): SavedServer? =
        withContext(Dispatchers.IO) {
            runCatching {
                require(type.persistent)
                val server = SavedServer(identity(connection), type, address, username, System.currentTimeMillis())
                val session = if (type.mediaServer) { connection.sessionData() } else { "" }
                val data = JSONObject().put("provider", type.key).put("address", address)
                    .put("username", username).put("savedAt", server.savedAt).put("session", session)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key())
                cipher.updateAAD(server.id.toByteArray())
                val bytes = cipher.iv + cipher.doFinal(data.toString().toByteArray())
                val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
                check(records.edit().putString(server.id, encoded).commit())
                server
            }.getOrNull()
        }

    /** 移除登录状态不触碰本机影片、断点或下载队列。 */
    fun remove(server: SavedServer) {
        records.edit { remove(server.id) }
    }
}
