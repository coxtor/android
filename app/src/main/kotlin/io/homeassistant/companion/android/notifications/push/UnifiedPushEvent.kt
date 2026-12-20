package io.homeassistant.companion.android.notifications.push

import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.data.PushEndpoint

/**
 * What a distributor reported, on its way from [UnifiedPushService] to [UnifiedPushManager].
 *
 * @property instance Identifies the registration the event belongs to, see
 * [CloudPushRegistration.instance].
 */
sealed interface UnifiedPushEvent {

    val instance: String

    data class NewEndpoint(val endpoint: PushEndpoint, override val instance: String) : UnifiedPushEvent

    data class Unregistered(override val instance: String) : UnifiedPushEvent

    data class TemporarilyUnavailable(override val instance: String) : UnifiedPushEvent

    data class RegistrationFailed(val reason: FailedReason, override val instance: String) : UnifiedPushEvent
}
