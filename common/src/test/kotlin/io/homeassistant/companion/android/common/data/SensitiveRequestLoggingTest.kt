package io.homeassistant.companion.android.common.data

import io.homeassistant.companion.android.common.data.integration.impl.IntegrationService
import io.homeassistant.companion.android.common.data.integration.impl.entities.RateLimitRequest
import io.homeassistant.companion.android.common.data.integration.impl.entities.RegisterDeviceIntegrationRequest
import io.homeassistant.companion.android.common.data.integration.impl.entities.RegisterDeviceRequest
import io.homeassistant.companion.android.common.data.integration.impl.entities.UpdateLocationIntegrationRequest
import io.homeassistant.companion.android.common.data.integration.impl.entities.UpdateLocationRequest
import io.mockk.every
import io.mockk.mockk
import java.lang.reflect.Method
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import retrofit2.Invocation

// Unique enough to be recognisable anywhere in a log, and each one stands for a different thing the
// registration traffic carries.
private const val SECRET_AUTH_SENTINEL = "AUTH-91c4e7b0d5a2-MUST-NEVER-BE-LOGGED"
private const val PUBLIC_P256DH_SENTINEL = "P256DH-3f8a1d62c04e-MUST-NEVER-BE-LOGGED"
private const val PUSH_TOKEN_SENTINEL = "TOKEN-7e25b9af13dc-MUST-NEVER-BE-LOGGED"
private const val WEBHOOK_SENTINEL = "WEBHOOK-c6b84f03e9a7-MUST-NEVER-BE-LOGGED"
private const val ENDPOINT_SENTINEL = "ENDPOINT-5a90d27fb1e3-MUST-NEVER-BE-LOGGED"

/** A value of an ordinary call, which a debug build is supposed to keep logging. */
private const val ORDINARY_SENTINEL = "ORDINARY-2d7c05e4a8b1-EXPECTED-IN-THE-LOG"

private val SENTINELS = listOf(
    SECRET_AUTH_SENTINEL,
    PUBLIC_P256DH_SENTINEL,
    PUSH_TOKEN_SENTINEL,
    WEBHOOK_SENTINEL,
    ENDPOINT_SENTINEL,
)

private val JSON = "application/json; charset=utf-8".toMediaType()

/** The `app_data` a registration sends, which is where the recipient keys travel. */
private val APP_DATA = """
    {"push_url":"$ENDPOINT_SENTINEL","push_token":"$PUSH_TOKEN_SENTINEL",
    "push_webpush_keys":{"p256dh":"$PUBLIC_P256DH_SENTINEL","auth":"$SECRET_AUTH_SENTINEL"}}
""".trimIndent()

/** What Home Assistant answers a registration with: the stored registration, echoed back. */
private val REGISTRATION_RESPONSE = """
    {"webhook_id":"$WEBHOOK_SENTINEL","secret":"$SECRET_AUTH_SENTINEL","app_data":$APP_DATA}
""".trimIndent()

/**
 * What the debug body logger really emits. Both directions of a registration call have to stay out
 * of the log and everything else has to keep being logged, so the cases assert on the emitted log.
 */
class SensitiveRequestLoggingTest {

    private val emitted = mutableListOf<String>()
    private val logger = HttpLoggingInterceptor.Logger { emitted += it }

    /** The production interceptor, with only its sink replaced. */
    private val interceptor = debugBodyLoggingInterceptor(logger)

    private fun log(): String = emitted.joinToString("\n")

    private fun method(name: String): Method = IntegrationService::class.java.methods.first { it.name == name }

    private fun invocation(name: String, vararg arguments: Any): Invocation = Invocation.of(method(name), arguments.toList())

    private fun request(invocation: Invocation?, url: String, body: String): Request = Request.Builder()
        .url(url)
        .post(body.toRequestBody(JSON))
        .apply { invocation?.let { tag(Invocation::class.java, it) } }
        .build()

    private fun run(request: Request, responseBody: String) {
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(responseBody.toResponseBody(JSON))
            .build()
        val chain = mockk<Interceptor.Chain>(relaxed = true)
        every { chain.request() } returns request
        every { chain.proceed(any()) } returns response
        every { chain.connection() } returns null

        interceptor.intercept(chain).close()
    }

    private fun assertNothingSensitiveLogged() {
        SENTINELS.forEach { sentinel ->
            assertFalse(log().contains(sentinel), "A registration value reached the log: ${log()}")
        }
    }

    @Test
    fun `Given the initial registration when it is sent then neither direction is logged`() {
        val registration = RegisterDeviceRequest(
            deviceName = "Pixel",
            appData = mapOf(
                "push_url" to ENDPOINT_SENTINEL,
                "push_token" to PUSH_TOKEN_SENTINEL,
                "push_webpush_keys" to mapOf("p256dh" to PUBLIC_P256DH_SENTINEL, "auth" to SECRET_AUTH_SENTINEL),
            ),
        )

        run(
            request(
                invocation("registerDevice", "https://home.example.com/api/mobile_app/registrations", "Bearer token", registration),
                "https://home.example.com/api/mobile_app/registrations",
                APP_DATA,
            ),
            REGISTRATION_RESPONSE,
        )

        assertNothingSensitiveLogged()
    }

    @Test
    fun `Given a registration update through the webhook when it is sent then neither direction is logged`() {
        val update = RegisterDeviceIntegrationRequest(
            RegisterDeviceRequest(appData = mapOf("push_token" to PUSH_TOKEN_SENTINEL)),
        )

        run(
            request(
                invocation("callWebhook", "https://home.example.com/api/webhook/$WEBHOOK_SENTINEL", update),
                "https://home.example.com/api/webhook/$WEBHOOK_SENTINEL",
                APP_DATA,
            ),
            REGISTRATION_RESPONSE,
        )

        assertNothingSensitiveLogged()
    }

    @Test
    fun `Given a registration whose response echoes the keys when it is answered then the response is not logged`() {
        val update = RegisterDeviceIntegrationRequest(RegisterDeviceRequest(deviceName = "Pixel"))

        // The request itself carries nothing here, so only the echoed response can leak.
        run(
            request(
                invocation("callWebhook", "https://home.example.com/api/webhook/$WEBHOOK_SENTINEL", update),
                "https://home.example.com/api/webhook/$WEBHOOK_SENTINEL",
                """{"type":"update_registration","data":{"device_name":"Pixel"}}""",
            ),
            REGISTRATION_RESPONSE,
        )

        assertNothingSensitiveLogged()
    }

    @Test
    fun `Given an ordinary call when it is sent then its body is still logged in both directions`() {
        val location = UpdateLocationIntegrationRequest(UpdateLocationRequest(locationName = ORDINARY_SENTINEL))

        run(
            request(
                invocation("callWebhook", "https://home.example.com/api/webhook/ordinary", location),
                "https://home.example.com/api/webhook/ordinary",
                """{"type":"update_location","data":{"location_name":"$ORDINARY_SENTINEL"}}""",
            ),
            """{"result":"$ORDINARY_SENTINEL"}""",
        )

        // Proves the suppression is selective instead of a debug build that logs nothing.
        assertTrue(log().contains(ORDINARY_SENTINEL), "An ordinary body stopped being logged: ${log()}")
        assertTrue(log().contains("--> POST"), "The request line stopped being logged: ${log()}")
        assertTrue(log().contains("<-- 200"), "The response line stopped being logged: ${log()}")
    }

    @Test
    fun `Given a request Retrofit did not build when it is sent then it is logged like any other`() {
        run(
            request(null, "https://home.example.com/anything", """{"value":"$ORDINARY_SENTINEL"}"""),
            """{"value":"$ORDINARY_SENTINEL"}""",
        )

        assertTrue(log().contains(ORDINARY_SENTINEL), "A request without a Retrofit call was suppressed: ${log()}")
    }

    @Test
    fun `Given a rate limit request when it is sent then the push token is not logged`() {
        // Carries the push token in its body, so the same suppression applies.
        run(
            request(
                invocation("getRateLimit", "https://push.example.com/rate", RateLimitRequest(PUSH_TOKEN_SENTINEL)),
                "https://push.example.com/rate",
                """{"push_token":"$PUSH_TOKEN_SENTINEL"}""",
            ),
            """{"rateLimits":{"successful":1}}""",
        )

        assertNothingSensitiveLogged()
    }

    @Test
    fun `Given the registration calls when they are classified then only those count as sensitive`() {
        val registration = RegisterDeviceRequest(deviceName = "Pixel")

        assertTrue(isSensitiveRegistration(invocation("registerDevice", "url", "auth", registration)))
        assertTrue(
            isSensitiveRegistration(invocation("callWebhook", "url", RegisterDeviceIntegrationRequest(registration))),
        )
        assertFalse(
            isSensitiveRegistration(
                invocation("callWebhook", "url", UpdateLocationIntegrationRequest(UpdateLocationRequest())),
            ),
        )
        assertFalse(isSensitiveRegistration(invocation("getConfig", "url")))
        assertFalse(isSensitiveRegistration(null))
    }
}
