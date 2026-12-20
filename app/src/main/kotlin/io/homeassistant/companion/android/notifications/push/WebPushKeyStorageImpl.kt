package io.homeassistant.companion.android.notifications.push

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.homeassistant.companion.android.common.data.integration.WebPushKeyRecord
import io.homeassistant.companion.android.common.data.integration.WebPushKeyStorage
import io.homeassistant.companion.android.common.data.integration.WebPushKeys
import io.homeassistant.companion.android.common.util.SuspendLazy
import io.homeassistant.companion.android.common.util.kotlinJsonMapper
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import timber.log.Timber

/** Excluded from backups, see `app/src/main/res/xml/backup_rules.xml`. */
private const val ENCRYPTED_FILE_NAME = "webpush_keys_0"

private const val MASTER_KEY_ALIAS = "ha_webpush_keys_master"

/**
 * One stored record. The identity lives inside the record so a read can prove it still describes the
 * state that references it, see [WebPushKeyStorage].
 */
@Serializable
private data class StoredWebPushKeys(val reference: String, val endpoint: String, val p256dh: String, val auth: String)

/**
 * Encodes a record and decides whether a stored one may answer a read. Never logs a throwable or
 * record content: a deserializer reports what it failed on, and that is the authentication secret.
 */
internal object WebPushKeyRecordCodec {

    fun encode(reference: String, endpoint: String, keys: WebPushKeys): String = kotlinJsonMapper.encodeToString(
        StoredWebPushKeys(
            reference = reference,
            endpoint = endpoint,
            p256dh = keys.p256dh,
            auth = keys.auth,
        ),
    )

    /**
     * The keys in [stored], or `null` unless it was written for exactly [reference] and [endpoint]
     * and carries a usable pair. Both identities are needed: keys can be renewed under one URL, and
     * a reference can outlive its endpoint.
     */
    fun decode(stored: String?, reference: String, endpoint: String): WebPushKeys? = stored
        ?.let { parse(it) }
        ?.takeIf { it.reference == reference && it.endpoint == endpoint }
        ?.toKeys()

    private fun parse(stored: String): StoredWebPushKeys? = try {
        kotlinJsonMapper.decodeFromString<StoredWebPushKeys>(stored)
    } catch (ignored: IllegalArgumentException) {
        // Neither the throwable nor its message may be logged: a deserializer quotes the secret it
        // choked on.
        Timber.w("Discarding a WebPush key record that could not be read")
        null
    }

    /**
     * The key pair, or `null` when a blank half makes it unusable. Treated like a missing record
     * rather than letting [WebPushKeys] throw out of a read.
     */
    private fun StoredWebPushKeys.toKeys(): WebPushKeys? = if (p256dh.isBlank() || auth.isBlank()) {
        Timber.w("Discarding a WebPush key record with an incomplete key pair")
        null
    } else {
        WebPushKeys(p256dh = p256dh, auth = auth)
    }
}

/**
 * A failed write to the protected store, carrying only the kind of failure: encryption quotes what
 * it was working on, and the caller that logs this does not know it holds a secret.
 */
internal class WebPushKeyStorageException(cause: Throwable) :
    GeneralSecurityException("The WebPush key store could not be written (${cause::class.simpleName})")

/**
 * [WebPushKeyStorage] on an [EncryptedSharedPreferences] file of its own, so it can be excluded from
 * backups and device transfers on its own. Its master key lives in the Android keystore.
 *
 * A read fails closed and reports no keys for anything it cannot open, decrypt or parse, because it
 * runs on the very paths that repair a broken registration. A write does the opposite and reports
 * the failure, so nothing claims a protected record exists when it does not.
 */
@Singleton
internal class WebPushKeyStorageImpl @VisibleForTesting constructor(
    private val backgroundDispatcher: CoroutineDispatcher,
    preferencesProvider: suspend () -> SharedPreferences,
) : WebPushKeyStorage {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        Dispatchers.IO,
        { encryptedPreferences(context) },
    )

    /**
     * Opens the encrypted file once; creating it touches the keystore, so never on the main thread.
     * A failure is not remembered.
     */
    private val preferences = SuspendLazy { preferencesProvider() }

    override suspend fun put(record: WebPushKeyRecord, reference: String, endpoint: String, keys: WebPushKeys) {
        val encoded = WebPushKeyRecordCodec.encode(reference, endpoint, keys)
        write { preferences.get().edit { putString(record.preferenceKey, encoded) } }
    }

    override suspend fun get(record: WebPushKeyRecord, reference: String, endpoint: String): WebPushKeys? {
        val stored = readStored(record) ?: return null
        return WebPushKeyRecordCodec.decode(stored, reference, endpoint)
    }

    override suspend fun clear(record: WebPushKeyRecord) {
        write { preferences.get().edit { remove(record.preferenceKey) } }
    }

    /**
     * Runs [block] and reports a failure as [WebPushKeyStorageException], without the original
     * throwable: encryption quotes the secret it was working on.
     */
    private suspend fun write(block: suspend () -> Unit) {
        val cause = try {
            withContext(backgroundDispatcher) { block() }
            null
        } catch (e: GeneralSecurityException) {
            e
        } catch (e: IOException) {
            e
        } catch (e: SecurityException) {
            // What EncryptedSharedPreferences raises when a value cannot be encrypted.
            e
        }
        if (cause != null) throw WebPushKeyStorageException(cause)
    }

    /**
     * The stored record, or `null` when the keystore or the decryption fails. Only those three
     * exceptions are caught, so a programmer error is not mistaken for a lost key, and none of them
     * is ever logged: they quote what they were working on.
     */
    private suspend fun readStored(record: WebPushKeyRecord): String? = try {
        withContext(backgroundDispatcher) {
            preferences.get().getString(record.preferenceKey, null)
        }
    } catch (e: GeneralSecurityException) {
        logUnreadableStore(e)
        null
    } catch (e: IOException) {
        logUnreadableStore(e)
        null
    } catch (e: SecurityException) {
        // What EncryptedSharedPreferences raises when a value cannot be decrypted.
        logUnreadableStore(e)
        null
    }

    /** Names the kind of failure without its message, which can quote the value it was reading. */
    private fun logUnreadableStore(cause: Throwable) {
        Timber.w("The WebPush key store cannot be read (${cause::class.simpleName}), continuing without keys")
    }
}

private fun encryptedPreferences(context: Context): SharedPreferences {
    val masterKey = MasterKey.Builder(context, MASTER_KEY_ALIAS)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()
    return EncryptedSharedPreferences.create(
        context,
        ENCRYPTED_FILE_NAME,
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
}

// Locale.ROOT, because this is an identifier: a Turkish locale would lowercase DESIRED to a
// dotless i and the stored keys would no longer be found.
private val WebPushKeyRecord.preferenceKey: String get() = name.lowercase(Locale.ROOT)

@Module
@InstallIn(SingletonComponent::class)
internal interface WebPushKeyStorageModule {

    @Binds
    fun bindWebPushKeyStorage(storage: WebPushKeyStorageImpl): WebPushKeyStorage
}
