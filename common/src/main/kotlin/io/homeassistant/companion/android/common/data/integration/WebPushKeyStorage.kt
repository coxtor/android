package io.homeassistant.companion.android.common.data.integration

/** Which of the two records a [WebPushKeyStorage] call addresses. */
enum class WebPushKeyRecord {

    /** The keys of the endpoint the app accepted last. */
    DESIRED,

    /**
     * The keys of the endpoint registered with the servers. Kept apart from [DESIRED] because a
     * newly accepted endpoint does not replace the registered one until it reached the servers.
     */
    REGISTERED,
}

/**
 * Protected storage of the recipient keys of a push subscription — not a place for arbitrary
 * secrets.
 *
 * Keys live here and never in an ordinary preference, while the reference pointing at them is an
 * ordinary value. The two stores cannot share one transaction, so a read returns the keys only when
 * both the reference and the endpoint match what the record was written for: a process death can
 * cost the keys, never pair them with the wrong endpoint.
 */
interface WebPushKeyStorage {

    /** Stores [keys] as [record], as the keys of [endpoint] under [reference]. */
    suspend fun put(record: WebPushKeyRecord, reference: String, endpoint: String, keys: WebPushKeys)

    /**
     * The keys of [record], or `null` unless it was stored for exactly [reference] and [endpoint].
     */
    suspend fun get(record: WebPushKeyRecord, reference: String, endpoint: String): WebPushKeys?

    /** Forgets [record]. */
    suspend fun clear(record: WebPushKeyRecord)
}
