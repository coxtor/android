package io.homeassistant.companion.android.notifications.push

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.hilt.EntryPoint
import dagger.hilt.EntryPoints
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.homeassistant.companion.android.common.data.integration.CloudPushTransport
import io.homeassistant.companion.android.common.data.integration.DeviceRegistration
import io.homeassistant.companion.android.common.data.integration.PushWebsocketSupport
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.util.MessagingToken
import io.homeassistant.companion.android.common.util.MessagingTokenProvider
import io.homeassistant.companion.android.database.server.Server
import io.homeassistant.companion.android.notifications.push.UnifiedPushRegisterWorker.Companion.enqueueUnifiedPushRegister
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import timber.log.Timber

/**
 * Registers the cloud push transport the user wants with every server.
 *
 * Runs as a worker because the endpoint arrives in [UnifiedPushService], whose lifetime ends with
 * that event, and an unreachable server has to be retried. Only the identity of the registration is
 * passed in: a retried worker has to use the registration the user wants now.
 */
class CloudPushSyncWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context.applicationContext, params) {

    companion object {
        private const val UNIQUE_WORK_PREFIX = "CloudPushSync"
        private const val KEY_GENERATION = "generation"
        private const val KEY_SNAPSHOT_ID = "snapshot_id"
        private const val NO_GENERATION = -1

        /**
         * A bug in the AndroidX Hilt compiler that caused a StackOverflow in our codebase
         * tracked in https://github.com/google/dagger/issues/4702 forces us to use an entry point.
         */
        @EntryPoint
        @InstallIn(SingletonComponent::class)
        internal interface CloudPushSyncWorkerEntryPoint {
            fun serverManager(): ServerManager
            fun messagingTokenProvider(): MessagingTokenProvider
            fun opaquePushTokenProvider(): OpaquePushTokenProvider
            fun cloudPushRegistrationRepository(): CloudPushRegistrationRepository
            fun workManager(): WorkManager

            @PushWebsocketSupport
            fun pushWebsocketSupport(): Boolean
        }

        /**
         * Identifies the work of one accepted snapshot, so a renewal is different work even when the
         * generation and the URL did not change. Firebase and a generation without an endpoint keep
         * the plain name.
         */
        @VisibleForTesting
        internal fun uniqueWorkName(generation: Int, snapshotId: String?): String = if (snapshotId == null) {
            "$UNIQUE_WORK_PREFIX-$generation"
        } else {
            "$UNIQUE_WORK_PREFIX-$generation-$snapshotId"
        }

        /**
         * Registers the snapshot [snapshotId] of generation [generation]. A queued one is kept
         * rather than replaced, so a newer snapshot does not wait behind an older retry backoff and
         * the run that happens last still decides, because every run rereads the current state.
         */
        fun WorkManager.enqueueCloudPushSync(generation: Int, snapshotId: String?) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED).build()

            val worker = OneTimeWorkRequestBuilder<CloudPushSyncWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_GENERATION to generation, KEY_SNAPSHOT_ID to snapshotId))
                .build()

            enqueueUniqueWork(uniqueWorkName(generation, snapshotId), ExistingWorkPolicy.KEEP, worker)
        }
    }

    override suspend fun doWork(): Result {
        val entryPoints = EntryPoints.get(applicationContext, CloudPushSyncWorkerEntryPoint::class.java)
        val repository = entryPoints.cloudPushRegistrationRepository()
        return repository.withSyncLock { sync(entryPoints, repository) }
    }

    private suspend fun sync(
        entryPoints: CloudPushSyncWorkerEntryPoint,
        repository: CloudPushRegistrationRepository,
    ): Result = coroutineScope {
        val generation = inputData.getInt(KEY_GENERATION, NO_GENERATION)
        val snapshotId = inputData.getString(KEY_SNAPSHOT_ID)

        val registration = repository.current()
        if (!registration.describes(generation, snapshotId)) {
            Timber.i("Skipping a cloud push registration the user replaced")
            return@coroutineScope Result.success()
        }

        val serverManager = entryPoints.serverManager()
        if (!serverManager.isRegistered()) {
            Timber.i("No server registered, skipping cloud push registration")
            return@coroutineScope Result.success()
        }
        val servers = serverManager.servers()
        val referenceServer = servers.firstOrNull() ?: return@coroutineScope Result.success()
        val deviceRegistration = buildRegistration(
            desired = registration.desired,
            storedRegistration = serverManager.integrationRepository(referenceServer.id).getRegistration(),
            entryPoints = entryPoints,
            repository = repository,
        ) ?: return@coroutineScope Result.success()

        // Reading the servers and the stored registration suspends, so the user may have made
        // another choice in the meantime.
        if (!repository.current().describes(generation, snapshotId)) {
            Timber.i("Skipping a cloud push registration that was replaced while preparing it")
            return@coroutineScope Result.success()
        }

        val registered = servers.map { server ->
            async { registerWith(serverManager, server, deviceRegistration) }
        }.awaitAll()

        if (registered.all { it }) Result.success() else Result.retry()
    }

    /**
     * The registration sent to every server, or `null` when there is nothing to register yet. It is
     * built once so that a newly created token is the same everywhere.
     */
    private suspend fun buildRegistration(
        desired: DesiredCloudPushTransport,
        storedRegistration: DeviceRegistration,
        entryPoints: CloudPushSyncWorkerEntryPoint,
        repository: CloudPushRegistrationRepository,
    ): DeviceRegistration? = when (desired) {
        DesiredCloudPushTransport.Firebase -> DeviceRegistration(
            pushToken = entryPoints.messagingTokenProvider()(),
            pushWebsocket = entryPoints.pushWebsocketSupport(),
            cloudPush = CloudPushTransport.Firebase,
        )
        is DesiredCloudPushTransport.UnifiedPush -> desired.endpoint?.let { snapshot ->
            val keys = repository.endpointKeys(snapshot)
            if (snapshot.keysPresent && keys == null) {
                // Registering an endpoint without its promised keys would hand the servers a
                // subscription no sender can address.
                Timber.w("The keys of the wanted endpoint are gone, registering with the distributor again")
                entryPoints.workManager().enqueueUnifiedPushRegister(requiresNetwork = false)
                return@let null
            }
            DeviceRegistration(
                pushToken = endpointToken(storedRegistration, entryPoints.opaquePushTokenProvider()),
                pushWebsocket = entryPoints.pushWebsocketSupport(),
                cloudPush = CloudPushTransport.Endpoint(snapshot.url, keys),
            )
        }
    }

    /**
     * Keeps the token of an endpoint that is already registered, so renewing its URL stays the same
     * registration, and creates one for a new registration.
     */
    private fun endpointToken(
        storedRegistration: DeviceRegistration,
        opaquePushTokenProvider: OpaquePushTokenProvider,
    ): MessagingToken {
        val registeredToken = storedRegistration.pushToken?.takeIf {
            storedRegistration.cloudPush is CloudPushTransport.Endpoint && !it.isBlank()
        }
        return registeredToken ?: opaquePushTokenProvider()
    }
}

/** Registers [deviceRegistration] with [server]; `false` when the work has to be retried. */
private suspend fun registerWith(
    serverManager: ServerManager,
    server: Server,
    deviceRegistration: DeviceRegistration,
): Boolean = try {
    serverManager.integrationRepository(server.id).updateRegistration(deviceRegistration)
    true
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Timber.e(e, "Failed to register cloud push transport for server ${server.id}")
    false
}

/**
 * Whether this is still the registration the work was started for. The snapshot has to match too:
 * keys can be renewed while the URL stays the same, and the generation does not change for that.
 */
private fun CloudPushRegistration.describes(generation: Int, snapshotId: String?): Boolean {
    if (this.generation != generation) return false
    val currentSnapshotId = (desired as? DesiredCloudPushTransport.UnifiedPush)?.endpoint?.snapshotId
    return currentSnapshotId == snapshotId
}
