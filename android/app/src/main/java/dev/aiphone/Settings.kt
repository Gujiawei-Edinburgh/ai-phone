package dev.aiphone

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

fun preferences(context: Context): SharedPreferences =
    context.getSharedPreferences("controls", Context.MODE_PRIVATE)

fun SharedPreferences.mode() = Mode(
    video = false,
    offline = BuildConfig.DEBUG && getBoolean("offline", true)
)

// Only non-secret preferences are cached. The agent process reads a fresh
// encrypted file every session so it never observes stale SharedPreferences.
object Settings {
    private const val ALIAS = "phone-provider-keys"
    private const val CIPHER = "AES/GCM/NoPadding"
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "providers"))
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key() = store().getKey(ALIAS, null) as SecretKey?

    fun exists(context: Context) = file(context).baseFile.isFile

    fun save(context: Context, json: String) {
        val secret = key() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        check(cipher.iv.size == 12)
        val data = cipher.iv + cipher.doFinal(json.toByteArray())
        val target = file(context)
        val stream = target.startWrite()
        try {
            stream.write(data)
            target.finishWrite(stream)
            preferences(context).resetHistory()
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
    }

    fun read(context: Context): String {
        val data = file(context).readFully()
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, checkNotNull(key()), GCMParameterSpec(128, data, 0, 12))
        return cipher.doFinal(data, 12, data.size - 12).decodeToString()
    }

    fun forget(context: Context) {
        file(context).delete()
        store().deleteEntry(ALIAS)
        preferences(context).resetHistory()
        preferences(context).edit().remove("configured").apply()
    }
}
