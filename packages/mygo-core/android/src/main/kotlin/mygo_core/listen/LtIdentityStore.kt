package mygo_core.listen

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.io.File
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Accountless persistent ML-DSA-44 seed store (Phase 2, spec §3.2, §7).
 * Wraps a 32-byte random seed with an Android Keystore AES-256-GCM key and persists
 * ciphertext under [Context.getNoBackupFilesDir]/lt/identity.bin (never synced to cloud/ADB backup).
 * Preserves existing ciphertext on transient Keystore failures instead of silently rotating identity.
 */
internal object LtIdentityStore {
    private const val TAG = "MyGoListenId"
    private const val KEY_ALIAS = "mygo_lt_identity_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val SUBDIR = "lt"
    private const val FILE_NAME = "identity.bin"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128
    private const val SEED_LEN = 32

    @Volatile private var cachedSeedB64: String = ""
    @Volatile private var cachedPeerId: String = ""

    private sealed class LoadResult {
        data class Ok(val seed: ByteArray) : LoadResult()
        object MissingOrCorrupted : LoadResult()
        object TransientFailure : LoadResult()
    }

    /** Returns the persisted 32-byte seed as base64url, or "" if persistent Keystore storage is unavailable. */
    fun getOrCreateSeedBase64(context: Context): String {
        val existing = cachedSeedB64
        if (existing.isNotEmpty()) return existing
        synchronized(this) {
            if (cachedSeedB64.isNotEmpty()) return cachedSeedB64
            val dir = File(context.noBackupFilesDir, SUBDIR)
            val file = File(dir, FILE_NAME)
            val seed = when (val loaded = loadWrappedSeed(file)) {
                is LoadResult.Ok -> loaded.seed
                LoadResult.TransientFailure -> return ""
                LoadResult.MissingOrCorrupted -> generateAndPersistSeed(file) ?: return ""
            }
            val b64 = Base64.encodeToString(seed, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
            cachedSeedB64 = b64
            return b64
        }
    }

    fun getOrResolvePeerId(context: Context): String {
        val cached = cachedPeerId
        if (cached.isNotEmpty()) return cached
        val seedB64 = getOrCreateSeedBase64(context)
        if (seedB64.isEmpty()) return ""
        val peerId = LtBridgeClient.getIdentity(seedB64)
        if (peerId.length == 43) cachedPeerId = peerId
        return peerId
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun isDeterministicCryptoFailure(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is AEADBadTagException ||
                cur is KeyPermanentlyInvalidatedException ||
                cur is UnrecoverableKeyException ||
                cur is InvalidKeyException
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun loadWrappedSeed(file: File): LoadResult {
        if (!file.isFile) return LoadResult.MissingOrCorrupted
        return try {
            val blob = file.readBytes()
            if (blob.size <= GCM_IV_LEN) return LoadResult.MissingOrCorrupted
            val iv = blob.copyOfRange(0, GCM_IV_LEN)
            val ct = blob.copyOfRange(GCM_IV_LEN, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(ct)
            if (plain.size == SEED_LEN) LoadResult.Ok(plain) else LoadResult.MissingOrCorrupted
        } catch (t: Throwable) {
            if (isDeterministicCryptoFailure(t)) {
                Log.w(TAG, "Keystore LT identity permanently invalidated; regenerating: ${t.javaClass.simpleName}")
                LoadResult.MissingOrCorrupted
            } else {
                Log.w(TAG, "transient Keystore failure; preserving existing identity file: ${t.javaClass.simpleName}")
                LoadResult.TransientFailure
            }
        }
    }

    private fun generateAndPersistSeed(file: File): ByteArray? {
        val seed = ByteArray(SEED_LEN)
        SecureRandom().nextBytes(seed)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(seed)
            val out = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, out, 0, iv.size)
            System.arraycopy(ct, 0, out, iv.size, ct.size)
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            java.io.FileOutputStream(tmp).use { it.write(out); it.fd.sync() }
            if (!tmp.renameTo(file)) {
                tmp.delete()
                return null
            }
            seed
        } catch (t: Throwable) {
            Log.w(TAG, "failed to persist wrapped LT seed: ${t.javaClass.simpleName}")
            null
        }
    }
}
