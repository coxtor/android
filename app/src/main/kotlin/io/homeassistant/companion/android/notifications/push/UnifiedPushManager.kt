package io.homeassistant.companion.android.notifications.push

import androidx.annotation.VisibleForTesting
import androidx.work.WorkManager
import io.homeassistant.companion.android.common.data.integration.CloudPushTransport
import io.homeassistant.companion.android.common.data.integration.WebPushKeys
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.frontend.permissions.FcmSupport
import io.homeassistant.companion.android.notifications.push.CloudPushSyncWorker.Companion.enqueueCloudPushSync
import io.homeassistant.companion.android.notifications.push.UnifiedPushRegisterWorker.Companion.enqueueUnifiedPushRegister
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.data.PushEndpoint
import timber.log.Timber

/**
 * Owns the UnifiedPush registration and the state the cloud push settings show.
 *
 * Every distributor callback is checked against [CloudPushRegistrationRepository], so only the
 * generation the user currently wants may change anything. Registering with Home Assistant goes to
 * [CloudPushSyncWorker] and retrying to [UnifiedPushRegisterWorker].
 */
@Singleton
class UnifiedPushManager @VisibleForTesting constructor(
    private val connector: UnifiedPushConnector,
    private val registrationRepository: CloudPushRegistrationRepository,
    private val serverManager: ServerManager,
    private val workManager: WorkManager,
    private val firebaseAvailable: Boolean,
    private val backgroundDispatcher: CoroutineDispatcher,
) {

    @Inject
    constructor(
        connector: UnifiedPushConnector,
        registrationRepository: CloudPushRegistrationRepository,
        serverManager: ServerManager,
        workManager: WorkManager,
        @FcmSupport firebaseAvailable: Boolean,
    ) : this(connector, registrationRepository, serverManager, workManager, firebaseAvailable, Dispatchers.IO)

    /**
     * Owns the handling of distributor events; [UnifiedPushService] cannot, see its documentation.
     * Lives as long as the process, so it needs no cancellation.
     */
    private val scope = CoroutineScope(SupervisorJob() + backgroundDispatcher)

    /**
     * Serializes a lifecycle operation together with the connector mutations it causes, so an
     * operation that was superseded cannot still select a distributor afterwards. The connector
     * reports an unregistration when its primary distributor changes, so the operation that
     * supersedes another is itself what triggers the superseded one.
     *
     * Held over connector IPC, never over network I/O, and taken before the desired-state mutex.
     * [refresh] and the state-only callbacks are not serialized by it: they mutate no selection.
     */
    private val lifecycleMutex = Mutex()

    private val _state = MutableStateFlow<UnifiedPushState>(UnifiedPushState.Disabled)

    /** Resolved by [refresh] and updated by the callbacks of [UnifiedPushService]. */
    val state: StateFlow<UnifiedPushState> = _state.asStateFlow()

    /**
     * Events waiting to be handled. Unbounded because [onEvent] must not suspend and an event
     * carries the endpoint the server needs, so it may never be dropped.
     */
    private val events = Channel<UnifiedPushEvent>(Channel.UNLIMITED)

    init {
        // One consumer keeps the order onEvent() accepted. Each event is guarded on its own so a
        // failing handler cannot end the loop; SupervisorJob would not help, this is one coroutine.
        scope.launch {
            for (event in events) {
                try {
                    when (event) {
                        is UnifiedPushEvent.NewEndpoint -> onNewEndpoint(event.endpoint, event.instance)
                        is UnifiedPushEvent.Unregistered -> onUnregistered(event.instance)
                        is UnifiedPushEvent.TemporarilyUnavailable -> onTemporarilyUnavailable(event.instance)
                        is UnifiedPushEvent.RegistrationFailed -> onRegistrationFailed(event.reason, event.instance)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Failed to handle a distributor event")
                }
            }
        }
    }

    /**
     * The distributors installed on this device, with the one the user picked marked as selected.
     * A selected distributor may still be waiting to acknowledge the registration.
     */
    suspend fun distributors(): List<UnifiedPushDistributor> = withContext(backgroundDispatcher) {
        val selected = connector.savedDistributor()
        connector.availableDistributors().map { packageName ->
            UnifiedPushDistributor(
                packageName = packageName,
                label = connector.distributorLabel(packageName),
                selected = packageName == selected,
            )
        }
    }

    /** Resolves [state] from the desired registration and the distributor, and heals both gaps. */
    suspend fun refresh() {
        val registration = registrationRepository.current()
        val state = resolveState(registration)
        // Resolving asks the distributor, so a selection can complete in between. Neither the stale
        // state nor the healing below may act on a registration that was replaced meanwhile.
        if (registrationRepository.current().generation != registration.generation) return
        _state.value = state

        val desired = registration.desired as? DesiredCloudPushTransport.UnifiedPush ?: return
        val endpoint = desired.endpoint
        val keys = endpoint?.let { registrationRepository.endpointKeys(it) }
        when {
            // Wanting UnifiedPush without ever having received an endpoint: the process can die
            // between asking the distributor and its answer, and nobody else would ask again.
            endpoint == null -> if (state == UnifiedPushState.Registering) {
                workManager.enqueueUnifiedPushRegister(requiresNetwork = false)
            }
            // Stored before the app kept key material, so only the distributor can say whether this
            // endpoint has keys, and only with a new snapshot.
            endpoint.snapshotId == null -> workManager.enqueueUnifiedPushRegister(requiresNetwork = false)
            // Registering an endpoint without the keys it promises would claim a subscription no
            // sender can address. A snapshot that never had keys does not reach here, so no loop.
            endpoint.keysPresent && keys == null -> {
                Timber.w("The keys of the wanted endpoint are gone, registering with the distributor again")
                workManager.enqueueUnifiedPushRegister(requiresNetwork = false)
            }
            // The process can die after an endpoint was accepted but before its sync was queued, so
            // this is the only place that notices.
            !serverManager.registeredTransport().isUpToDateFor(endpoint, keys) ->
                workManager.enqueueCloudPushSync(registration.generation, endpoint.snapshotId)
        }
    }

    /**
     * Saves [distributor] and asks it to register under a new generation, which invalidates the
     * callbacks of the previous one. The registration is only usable once [onNewEndpoint] delivered
     * an endpoint, so the state stays [UnifiedPushState.Registering].
     */
    suspend fun enable(distributor: String) = lifecycleMutex.withLock {
        val previous = registrationRepository.current()
        val registration = registrationRepository.startUnifiedPush()
        withContext(backgroundDispatcher) {
            // Drop the previous registration so the app never holds two of them.
            if (previous.desired is DesiredCloudPushTransport.UnifiedPush) {
                connector.unregister(previous.instance)
            }
            connector.saveDistributor(distributor)
            connector.register(registration.instance)
        }
        _state.value = UnifiedPushState.Registering
    }

    /** Unregisters from the distributor and gives the registration back to Firebase. */
    suspend fun disable() = lifecycleMutex.withLock {
        val previous = registrationRepository.current()
        val registration = registrationRepository.startFirebase()
        withContext(backgroundDispatcher) {
            if (previous.desired is DesiredCloudPushTransport.UnifiedPush) {
                connector.unregister(previous.instance)
            }
            connector.removeDistributor()
        }
        _state.value = UnifiedPushState.Disabled
        workManager.enqueueCloudPushSync(registration.generation, snapshotId = null)
    }

    /** Queues what a distributor reported; neither suspends nor runs on the caller's lifetime. */
    fun onEvent(event: UnifiedPushEvent) {
        events.trySend(event).onFailure { cause ->
            Timber.e(cause, "Dropped a distributor event")
        }
    }

    /** A distributor handed out an endpoint, which has to reach every server. */
    suspend fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        val registration = registrationRepository.current()
        if (!registration.owns(instance)) {
            Timber.i("Ignoring an endpoint of a registration that is no longer wanted")
            return
        }
        val snapshot = registrationRepository.acceptEndpoint(
            generation = registration.generation,
            url = endpoint.url,
            keys = endpoint.webPushKeys(),
        )
        if (snapshot == null) {
            Timber.i("Ignoring an endpoint that was replaced while it was stored")
            return
        }
        Timber.i(
            "Received a push endpoint, temporary=${endpoint.temporary}, keys=${snapshot.keysPresent}",
        )
        _state.value = UnifiedPushState.Registered(temporary = endpoint.temporary)
        workManager.enqueueCloudPushSync(registration.generation, snapshot.snapshotId)
    }

    /**
     * The distributor dropped the registration, so this device needs another transport.
     *
     * A distributor also reports this when it was uninstalled or disabled, which the connector
     * notices while resolving the saved distributor.
     */
    suspend fun onUnregistered(instance: String) = lifecycleMutex.withLock {
        val previous = registrationRepository.current()
        if (!previous.owns(instance)) {
            Timber.i("Ignoring the unregistration of a registration that is no longer wanted")
            return@withLock
        }
        Timber.i("The distributor unregistered this app")

        // Without Firebase there is nothing to fall back to, so the registration is renewed with
        // the distributor instead. The servers keep the previous endpoint either way: the empty
        // Firebase token of this build would leave them with no transport at all.
        val distributor = if (firebaseAvailable) {
            null
        } else {
            withContext(backgroundDispatcher) { connector.savedDistributor() }
        }

        val renewed = registrationRepository.startIfCurrent(
            generation = previous.generation,
            unifiedPushDesired = !firebaseAvailable,
        )
        if (renewed == null) {
            Timber.i("Ignoring an unregistration that was replaced while it was handled")
            return@withLock
        }

        when {
            firebaseAvailable -> {
                _state.value = UnifiedPushState.Disabled
                workManager.enqueueCloudPushSync(renewed.generation, snapshotId = null)
            }

            distributor != null -> {
                withContext(backgroundDispatcher) {
                    connector.unregister(previous.instance)
                    connector.saveDistributor(distributor)
                    connector.register(renewed.instance)
                }
                _state.value = UnifiedPushState.Registering
            }

            else -> _state.value = UnifiedPushState.NoDistributor
        }
    }

    /**
     * Asks the saved distributor to register the generation wanted right now, for
     * [UnifiedPushRegisterWorker]. The check and the connector call are one step, so a retry that
     * waited for a network cannot register an instance a selection replaced meanwhile.
     *
     * @return `false` when UnifiedPush is no longer wanted.
     */
    suspend fun registerCurrentGeneration(): Boolean = lifecycleMutex.withLock {
        val registration = registrationRepository.current()
        if (registration.desired !is DesiredCloudPushTransport.UnifiedPush) {
            Timber.i("Skipping a distributor registration the user replaced")
            return@withLock false
        }
        withContext(backgroundDispatcher) { connector.register(registration.instance) }
        true
    }

    /** The distributor cannot deliver at the moment, the registration itself stays valid. */
    suspend fun onTemporarilyUnavailable(instance: String) {
        if (!registrationRepository.current().owns(instance)) return
        Timber.i("The distributor reported itself as temporarily unavailable")
        _state.value = UnifiedPushState.Unavailable
    }

    /** Retries what the distributor called transient and leaves the rest to the user. */
    suspend fun onRegistrationFailed(reason: FailedReason, instance: String) {
        if (!registrationRepository.current().owns(instance)) return
        Timber.w("Registering with the distributor failed: $reason")
        _state.value = UnifiedPushState.Failed(reason)
        when (reason) {
            FailedReason.NETWORK -> workManager.enqueueUnifiedPushRegister(requiresNetwork = true)
            FailedReason.INTERNAL_ERROR -> workManager.enqueueUnifiedPushRegister(requiresNetwork = false)
            // Retrying these would only repeat the failure, the user has to act in the distributor.
            FailedReason.ACTION_REQUIRED, FailedReason.VAPID_REQUIRED -> Unit
        }
    }

    private suspend fun resolveState(registration: CloudPushRegistration): UnifiedPushState {
        val desired = registration.desired as? DesiredCloudPushTransport.UnifiedPush
            ?: return UnifiedPushState.Disabled

        return withContext(backgroundDispatcher) {
            val distributor = connector.savedDistributor()
            when {
                // The choice outlives the distributor being uninstalled or having its data cleared.
                distributor == null || distributor !in connector.availableDistributors() -> {
                    UnifiedPushState.NoDistributor
                }
                desired.endpoint == null || connector.acknowledgedDistributor() == null -> {
                    UnifiedPushState.Registering
                }
                // Whether the endpoint is a temporary fallback is only known from the callback.
                else -> UnifiedPushState.Registered(temporary = false)
            }
        }
    }
}

/**
 * The cloud push transport the servers are registered with, `null` while there is none to ask.
 *
 * Stored per device, so every server reports the same one and the first is enough.
 */
private suspend fun ServerManager.registeredTransport(): CloudPushTransport? {
    val server = if (isRegistered()) servers().firstOrNull() else null
    return server?.let { integrationRepository(it.id).getRegistration().cloudPush }
}

/**
 * Whether the servers already have exactly [endpoint] with [keys]. The whole tuple has to match: a
 * previous endpoint, rotated keys under the same URL and a lost key association all look like "some
 * endpoint is registered". The opaque token is not part of it, a renewal keeps the one it renews.
 */
private fun CloudPushTransport?.isUpToDateFor(endpoint: EndpointSnapshot, keys: WebPushKeys?): Boolean {
    val registered = this as? CloudPushTransport.Endpoint ?: return false
    return registered.url == endpoint.url && registered.webPushKeys == keys
}

/**
 * The recipient keys this endpoint came with, `null` when none are usable. An incomplete set counts
 * as keyless: a keyless endpoint still delivers, a half pair only produces a registration no sender
 * can address.
 */
private fun PushEndpoint.webPushKeys(): WebPushKeys? = pubKeySet?.let { keys ->
    if (keys.pubKey.isBlank() || keys.auth.isBlank()) {
        Timber.w("The distributor supplied an incomplete key set, treating the endpoint as keyless")
        null
    } else {
        WebPushKeys(p256dh = keys.pubKey, auth = keys.auth)
    }
}
