package com.postles.android

import android.os.Looper
import androidx.core.net.toUri
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config as RobolectricConfig
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@RobolectricConfig(sdk = [34])
class InAppDisplayTest {
    private class Message(val id: Long, val screen: String? = null)

    private val server = MockWebServer()
    private val unread: MutableList<Message> = Collections.synchronizedList(mutableListOf())
    private val fetches = AtomicInteger()
    private val offered: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    private var decide: (PostlesNotification) -> InAppDisplayState = { InAppDisplayState.SHOW }

    private val delegate = object : InAppDelegate {
        override val autoShow = false
        override fun onNew(notification: PostlesNotification): InAppDisplayState {
            offered += notification.id
            return decide(notification)
        }
        override fun handle(action: InAppAction, context: Map<String, Any>, notification: PostlesNotification) = Unit
    }

    private lateinit var postles: Postles
    private lateinit var activity: StaleTriggerTestActivity

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "PUT") {
                    val id = request.url.pathSegments.last().toLong()
                    unread.removeAll { it.id == id }
                    return MockResponse(code = 204)
                }
                fetches.incrementAndGet()
                return MockResponse(body = """{"results":[${unread.toList().joinToString(",") { it.json() }}]}""")
            }
        }
        server.start()
        postles = Postles.initialize(
            RuntimeEnvironment.getApplication(),
            Config(
                apiKey = "pk_test",
                urlEndpoint = server.url("").toString().trimEnd('/'),
                inAppDelegate = delegate,
            ),
        )
        postles.setExternalId("user")
        activity = Robolectric.buildActivity(StaleTriggerTestActivity::class.java).setup().get()
    }

    @After
    fun tearDown() = server.close()

    @Test
    fun messageSkippedByTheGeneralCheckIsStillOfferedOnItsScreen() {
        unread += Message(1, screen = "church")
        decide = { InAppDisplayState.SKIP }
        postles.showLatestNotification()
        waitUntil { offered.toList() == listOf(1L) }

        decide = { InAppDisplayState.SHOW }
        postles.showLatestNotification(screen = "church")

        waitUntil { shownId() == 1L }
    }

    @Test
    fun messageSkippedOnItsScreenIsOfferedThereAgain() {
        unread += Message(1, screen = "church")
        decide = { InAppDisplayState.SKIP }
        postles.showLatestNotification(screen = "church")
        waitUntil { offered.toList() == listOf(1L) }

        decide = { InAppDisplayState.SHOW }
        postles.showLatestNotification(screen = "church")

        waitUntil { shownId() == 1L }
    }

    @Test
    fun generalCheckSkipsToTheNextMessageWithoutFetchingAgain() {
        unread += listOf(Message(1, screen = "church"), Message(2, screen = "church"), Message(3))
        decide = { if (it.content.screens.isEmpty()) InAppDisplayState.SHOW else InAppDisplayState.SKIP }
        postles.showLatestNotification()

        waitUntil { shownId() == 3L }
        assertEquals(1, fetches.get())
    }

    @Test
    fun generalCheckDoesNotOfferASkippedMessageAgain() {
        unread += Message(1)
        decide = { InAppDisplayState.SKIP }
        postles.showLatestNotification()
        waitUntil { offered.toList() == listOf(1L) }

        postles.showLatestNotification()
        waitUntil { fetches.get() >= 2 }
        settle()

        assertEquals(listOf(1L), offered.toList())
    }

    @Test
    fun checkDoesNotReplaceAnOpenMessage() {
        unread += listOf(Message(1, screen = "church"), Message(2))
        postles.showLatestNotification(screen = "church")
        waitUntil { shownId() == 1L }
        waitUntil { unread.none { it.id == 1L } }

        postles.showLatestNotification()
        waitUntil { 2L in offered }
        settle()

        assertEquals(1L, shownId())
        assertTrue(unread.any { it.id == 2L })
    }

    @Test
    fun nextMessageShowsOnceTheOpenOneIsDismissed() {
        unread += listOf(Message(1), Message(2))
        postles.showLatestNotification()
        waitUntil { shownId() == 1L }
        settle()
        assertEquals(1L, shownId())

        dismissShown()

        waitUntil { shownId() == 2L }
    }

    private fun Message.json(): String {
        val screens = screen?.let { ""","screens":["$it"]""" }.orEmpty()
        return """{"id":$id,"content_type":"html","read_at":null,"expires_at":null,""" +
            """"content":{"title":"t","body":"b","html":"<p></p>","read_on_show":true$screens}}"""
    }

    private fun shown(): InAppDialogFragment? = activity.supportFragmentManager
        .findFragmentByTag(InAppDialogFragment.DIALOG_TAG) as? InAppDialogFragment

    private fun shownId(): Long? =
        shown()?.arguments?.parcelable<PostlesNotification>("arg_notification")?.id

    private fun dismissShown() {
        val container = shown()!!.requireView().findViewById<android.view.ViewGroup>(R.id.webview_container)
        val webView = container.getChildAt(0) as android.webkit.WebView
        val request = object : android.webkit.WebResourceRequest {
            override fun getUrl() = "postles://dismiss".toUri()
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = true
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        shadowOf(webView).webViewClient.shouldOverrideUrlLoading(webView, request)
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue("Timed out. Offered $offered, showing ${shownId()}", System.nanoTime() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    // Lets work that should not change anything run before asserting that it didn't.
    private fun settle() = repeat(60) {
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(5)
    }
}
