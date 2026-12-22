package com.postles.android

import android.net.Uri
import android.os.Looper
import androidx.core.net.toUri
import com.postles.android.network.NetworkManager
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config as RobolectricConfig
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@RobolectricConfig(sdk = [34])
class DeepLinkTest {
    private val server = MockWebServer()

    @After
    fun tearDown() = server.close()

    private fun postles(allowedSchemes: Set<String> = emptySet()) = Postles.initialize(
        RuntimeEnvironment.getApplication(),
        Config(apiKey = "pk_test", urlEndpoint = ENDPOINT, allowedSchemes = allowedSchemes),
    )

    private fun trackedLink(redirect: String): Uri = "$ENDPOINT/c?r=${Uri.encode(redirect)}".toUri()

    @Test
    fun linkToAnotherHostIsNotAPostlesLink() {
        val postles = postles()
        val link = "https://evil.example/c?r=x".toUri()

        assertFalse(postles.isPostlesDeepLink(link))
        assertNull(postles.getUriRedirect(link))
        assertFalse(postles.handle(link))
    }

    @Test
    fun clickRequestCarriesNoCredentialsOrIds() {
        server.enqueue(MockResponse(code = 204))
        server.start()
        val network = NetworkManager(Config(apiKey = "pk_test", urlEndpoint = server.url("").toString()))

        runBlocking { network.click(server.url("/c?r=https%3A%2F%2Fexample.com")) }

        val headers = server.takeRequest().headers
        assertNull(headers["Authorization"])
        assertNull(headers["x-anonymous-id"])
        assertNull(headers["x-external-id"])
    }

    @Test
    fun nonHttpLinkAndAnonymousTrackedLinkDoNotThrow() {
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val thread = Thread.currentThread()
        val previous = thread.uncaughtExceptionHandler
        thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> errors += error }
        try {
            val postles = postles()
            Robolectric.buildActivity(StaleTriggerTestActivity::class.java).setup()

            postles.handle("myapp://open/c?r=https%3A%2F%2Fexample.com".toUri())
            postles.handle(trackedLink("https://example.com"))
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            thread.uncaughtExceptionHandler = previous
        }

        assertEquals(emptyList<Throwable>(), errors.toList())
    }

    @Test
    fun customSchemeRedirectOpensOnlyWhenAllowed() {
        val blocked = postles()
        val allowed = postles(allowedSchemes = setOf("myapp"))
        val activity = Robolectric.buildActivity(StaleTriggerTestActivity::class.java).setup().get()
        val link = trackedLink("myapp://internal")

        assertFalse(blocked.handle(link))
        assertNull(shadowOf(activity).nextStartedActivity)

        assertTrue(allowed.handle(link))
        assertEquals("myapp://internal".toUri(), shadowOf(activity).nextStartedActivity.data)
    }

    private companion object {
        const val ENDPOINT = "https://postles.test"
    }
}
