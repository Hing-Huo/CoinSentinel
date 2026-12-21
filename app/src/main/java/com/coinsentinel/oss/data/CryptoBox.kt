package com.coinsentinel.oss.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 基于 Android Keystore 的 AES/GCM 加密盒。
 *
 * 密钥由系统 Keystore 托管、不可导出，用于落盘前加密推送凭证（Telegram Token 等）。
 * 密文统一加 `enc1:` 前缀，便于与旧版明文数据区分，实现向后兼容。
 * 加密失败时只返回 null（由调用方决定不写盘），**任何路径都不降级明文**。
 */
object CryptoBox {

    private const val TAG = "CryptoBox"
    private const val KEY_ALIAS = "coinsentinel_cfg_key"
    private const val PREFIX = "enc1:"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_LEN = 12

    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    }

    @Synchronized
    private fun key(): SecretKey {
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun isEncrypted(v: String): Boolean = v.startsWith(PREFIX)

    /**
     * 加密为带前缀的 Base64 字符串；空串原样返回，失败时返回 null（绝不写明文）。
     *
     * 旧的 `encrypt` 在 Keystore 异常时会降级返回明文，已删除：任何路径都不能
     * 把凭证以明文写进 SharedPreferences。调用方拿到 null 时应保留磁盘旧值。
     */
    fun encryptOrNull(plain: String): String? {
        if (plain.isEmpty()) return plain
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            val iv = c.iv
            val enc = c.doFinal(plain.toByteArray(Charsets.UTF_8))
            val out = ByteArray(iv.size + enc.size)
            System.arraycopy(iv, 0, out, 0, iv.size)
            System.arraycopy(enc, 0, out, iv.size, enc.size)
            PREFIX + Base64.encodeToString(out, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(TAG, "encrypt failed", e)
            null
        }
    }

    /** 解密；非本格式（旧明文）原样返回，解密失败返回空串避免泄露半成品。 */
    fun decrypt(value: String): String {
        if (!isEncrypted(value)) return value
        return try {
            val raw = Base64.decode(value.removePrefix(PREFIX), Base64.NO_WRAP)
            if (raw.size <= GCM_IV_LEN) return ""
            val iv = raw.copyOfRange(0, GCM_IV_LEN)
            val enc = raw.copyOfRange(GCM_IV_LEN, raw.size)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(c.doFinal(enc), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "decrypt failed", e)
            ""
        }
    }

    /**
     * 解密，失败时返回 null。
     *
     * 用来区分「解出空串」和「根本解不开」：
     * Keystore 密钥失效（换机恢复、ROM 重置）时，[decrypt] 返回空串，
     * 调用方会以为凭证本来就是空的，从而把空串写回去覆盖掉原密文——
     * 用户的 Token 就此永久丢失。返回 null 才能让调用方保住原密文。
     */
    fun decryptOrNull(value: String): String? {
        if (!isEncrypted(value)) return value
        return try {
            val raw = Base64.decode(value.removePrefix(PREFIX), Base64.NO_WRAP)
            if (raw.size <= GCM_IV_LEN) return null
            val iv = raw.copyOfRange(0, GCM_IV_LEN)
            val enc = raw.copyOfRange(GCM_IV_LEN, raw.size)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(c.doFinal(enc), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "decrypt failed", e)
            null
        }
    }
}
