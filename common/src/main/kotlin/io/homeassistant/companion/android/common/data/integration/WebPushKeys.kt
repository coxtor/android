package io.homeassistant.companion.android.common.data.integration

/**
 * The recipient keys of a push subscription, see
 * [RFC 8291](https://www.rfc-editor.org/rfc/rfc8291). Passed on exactly as received, which is
 * base64url without padding; the app never derives or uses them.
 *
 * @property auth Authentication secret. Secret key material: protected storage only, never a log
 * or an ordinary preference.
 */
data class WebPushKeys(val p256dh: String, val auth: String) {
    init {
        require(p256dh.isNotBlank()) { "A WebPush public key cannot be blank" }
        require(auth.isNotBlank()) { "A WebPush authentication secret cannot be blank" }
    }

    /** Keeps [auth] out of logs and crash reports, which the generated one would not. */
    override fun toString(): String = "WebPushKeys(p256dh=$p256dh, auth=REDACTED)"
}
