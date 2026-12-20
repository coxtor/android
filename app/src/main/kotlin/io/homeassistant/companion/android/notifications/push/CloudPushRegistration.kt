package io.homeassistant.companion.android.notifications.push

private const val INSTANCE_PREFIX = "unifiedpush-"

/**
 * One endpoint a distributor handed out, with the key material that belongs to it. A distributor may
 * renew either without the other, so the pair is replaced as a whole and never merged: the keys of
 * one callback can never end up paired with the URL of another.
 *
 * @property snapshotId Opaque id of this pair. `null` for an endpoint stored before the app kept key
 * material, where whether keys exist is unknown rather than known to be no.
 * @property keysPresent Whether keys are expected in protected storage under [snapshotId].
 */
data class EndpointSnapshot(val url: String, val snapshotId: String?, val keysPresent: Boolean)

/** The cloud push transport the user asked for. */
sealed interface DesiredCloudPushTransport {

    /** Notifications go through the push proxy built into the app. */
    data object Firebase : DesiredCloudPushTransport

    /**
     * Notifications go through a UnifiedPush distributor.
     *
     * @property endpoint Endpoint of this registration, `null` until a distributor handed one out.
     */
    data class UnifiedPush(val endpoint: EndpointSnapshot?) : DesiredCloudPushTransport
}

/**
 * Which cloud push registration the app currently wants. [generation] grows with every choice the
 * user makes and identifies the one registration allowed to change anything, because a distributor
 * answers asynchronously and a callback can belong to one the user already replaced.
 */
data class CloudPushRegistration(val generation: Int, val desired: DesiredCloudPushTransport) {

    /** Connector instance for this registration; the connector passes it back with every callback. */
    val instance: String get() = "$INSTANCE_PREFIX$generation"

    /** Whether a callback carrying [callbackInstance] belongs to this registration. */
    fun owns(callbackInstance: String): Boolean =
        desired is DesiredCloudPushTransport.UnifiedPush && callbackInstance == instance
}
