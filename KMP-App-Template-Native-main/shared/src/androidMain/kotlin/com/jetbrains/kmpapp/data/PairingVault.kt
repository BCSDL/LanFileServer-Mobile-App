package com.jetbrains.kmpapp.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 配对列表仅以认证密文写入不可备份目录。迁移提交并回读成功后才移除旧值。 */
internal class PairingVault(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "lan-pairings.v1"))
    private val prefs = context.getSharedPreferences("lan_file_server_client", Context.MODE_PRIVATE)
    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create) { "本机配对密钥不可用，请清除应用数据后重新配对" }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    private fun decrypt(data: ByteArray): String {
        require(data.size >= 29 && data[0] == 1.toByte()) { "配对记录损坏" }
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, data, 1, 12))
            doFinal(data, 13, data.size - 13).decodeToString()
        }
    }

    fun read(): String? = synchronized(lock) {
        val data = try { file.readFully() } catch (e: java.io.FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            null
        }
        if (data != null) return@synchronized decrypt(data).also { removeLegacy() }
        prefs.getString(KEY, null)?.also { write(it) }
    }

    fun write(value: String) = synchronized(lock) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        check(cipher.iv.size == 12)
        val sealed = byteArrayOf(1) + cipher.iv + cipher.doFinal(value.encodeToByteArray())
        val out = file.startWrite()
        try { out.write(sealed); file.finishWrite(out) } catch (e: Exception) { file.failWrite(out); throw e }
        check(decrypt(file.readFully()) == value) { "无法确认配对记录已保存" }
        removeLegacy()
    }

    private fun removeLegacy() {
        if (prefs.contains(KEY)) check(prefs.edit().remove(KEY).commit()) { "无法移除旧配对记录" }
    }

    companion object {
        const val KEY = "lan.servers"
        private const val ALIAS = "lanfileserver.pairings.v1"
        private val lock = Any()
    }
}
