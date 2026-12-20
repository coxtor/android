package io.homeassistant.companion.android.common.data

import io.homeassistant.companion.android.common.data.integration.impl.IntegrationService
import io.homeassistant.companion.android.common.data.integration.impl.entities.RateLimitRequest
import io.homeassistant.companion.android.common.data.integration.impl.entities.RegisterDeviceIntegrationRequest
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Invocation

private const val REGISTER_DEVICE = "registerDevice"

/**
 * Whether the call described by [invocation] carries device registration material.
 *
 * Decided from the Retrofit call, never from the body — the body is exactly what may not be read to
 * answer this. [IntegrationService.registerDevice] creates a registration, any call whose body is a
 * [RegisterDeviceIntegrationRequest] updates one, and [RateLimitRequest] carries the push token.
 * All three send the push token and get the stored registration echoed back.
 */
internal fun isSensitiveRegistration(invocation: Invocation?): Boolean {
    if (invocation == null) return false
    return invocation.isRegisterDevice() || invocation.carriesRegistrationBody()
}

private fun Invocation.isRegisterDevice(): Boolean =
    service() == IntegrationService::class.java && method().name == REGISTER_DEVICE

private fun Invocation.carriesRegistrationBody(): Boolean = arguments().any {
    it is RegisterDeviceIntegrationRequest || it is RateLimitRequest
}

/**
 * The debug body logger, with the registration calls routed around it.
 *
 * @param logger where the body logger writes; only a test passes one.
 */
internal fun debugBodyLoggingInterceptor(
    logger: HttpLoggingInterceptor.Logger = HttpLoggingInterceptor.Logger.DEFAULT,
): Interceptor = SensitiveRegistrationLoggingInterceptor(
    HttpLoggingInterceptor(logger).apply {
        level = HttpLoggingInterceptor.Level.BODY
    },
)

/**
 * Passes everything through [delegate] except the registration calls, whose request body and echoed
 * response both have to stay out of the log.
 */
private class SensitiveRegistrationLoggingInterceptor(private val delegate: Interceptor) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        return if (isSensitiveRegistration(request.tag(Invocation::class.java))) {
            chain.proceed(request)
        } else {
            delegate.intercept(chain)
        }
    }
}
