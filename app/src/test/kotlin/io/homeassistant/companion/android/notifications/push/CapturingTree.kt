package io.homeassistant.companion.android.notifications.push

import timber.log.Timber

/**
 * Captures what the code under test logged, so a test can assert what it did *not* say — a
 * `Timber.e(e, …)` added back later still passes every behavioural test.
 */
internal class CapturingTree : Timber.Tree() {
    val messages = mutableListOf<String>()
    val throwables = mutableListOf<Throwable?>()

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        messages += message
        throwables += t
    }

    /** Everything a log sink could end up writing, including the rendering of a throwable. */
    fun emitted(): String = (messages + throwables.map { it?.stackTraceToString().orEmpty() }).joinToString("\n")
}
