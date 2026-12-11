package com.postles.android

import com.google.gson.JsonObject
import com.google.gson.reflect.TypeToken
import com.postles.android.network.NetworkManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class InAppInboxTest {
    private val gson = NetworkManager(Config(apiKey = "pk_test", urlEndpoint = "https://postles.test")).gson
    private val pageType = object : TypeToken<Page<JsonObject>>() {}.type

    private val store = object : InboxStore {
        val values = mutableMapOf<String, String>()
        var notifications: String? = null
        override fun getString(key: String) = values[key]
        override fun setString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
        override fun readNotifications() = notifications
        override fun writeNotifications(value: String?) {
            notifications = value
        }
    }

    private var clock = 1_767_225_600_000L
    private val pages = mutableMapOf<String?, String>()
    private val requests = mutableListOf<String?>()
    private val consumeResults = ArrayDeque<Result<Unit>>()
    private val consumed = mutableListOf<Long>()

    private val inbox = newInbox()

    private fun newInbox(maxAgeMs: Long = Constants.IN_APP_CACHE_MAX_AGE_MS) = InAppInbox(
        store = store,
        gson = gson,
        fetchPage = { cursor ->
            requests += cursor
            Result.success(gson.fromJson<Page<JsonObject>>(pages.getValue(cursor), pageType))
        },
        sendConsume = { id ->
            consumed += id
            consumeResults.removeFirstOrNull() ?: Result.success(Unit)
        },
        maxAgeMs = maxAgeMs,
        now = { clock },
    )

    private fun notification(id: Long, screens: List<String>? = null, expiresAt: String? = null): String {
        val screensJson = screens?.let { list -> ""","screens":[${list.joinToString(",") { "\"$it\"" }}]""" }.orEmpty()
        val expiresJson = expiresAt?.let { "\"$it\"" } ?: "null"
        return """{"id":$id,"content_type":"html","content":{"title":"t","body":"b","html":"<p></p>"$screensJson},"read_at":null,"expires_at":$expiresJson}"""
    }

    private fun page(vararg notifications: String, nextCursor: String? = null): String =
        """{"results":[${notifications.joinToString(",")}]${nextCursor?.let { ",\"nextCursor\":\"$it\"" }.orEmpty()},"limit":25}"""

    private fun ids(result: Result<List<PostlesNotification>>) = result.getOrThrow().map { it.id }

    @Test
    fun freshCacheServesScreenLookupWithoutNetwork() = runBlocking {
        pages[null] = page(notification(1, listOf(" Home ")), notification(2, listOf("profile")))
        inbox.notifications(OWNER, "profile")
        requests.clear()
        clock += Constants.IN_APP_CACHE_MAX_AGE_MS - 1

        assertEquals(listOf(1L), ids(inbox.notifications(OWNER, "Home")))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun unscopedNotificationIsOnlyReturnedWithoutAScreen() = runBlocking {
        pages[null] = page(notification(1, listOf("home")), notification(2))

        assertEquals(listOf(1L, 2L), inbox.fetchFirstPage(OWNER).getOrThrow().results.map { it.id })
        assertEquals(listOf(1L), ids(inbox.notifications(OWNER, "home")))
    }

    @Test
    fun expiredNotificationIsNotReturned() = runBlocking {
        pages[null] = page(
            notification(1, listOf("home"), expiresAt = "2025-12-31T23:59:59.000Z"),
            notification(2, listOf("home"), expiresAt = "2026-01-02T00:00:00.000Z"),
        )

        assertEquals(listOf(2L), ids(inbox.notifications(OWNER, "home")))
    }

    @Test
    fun failedConsumeIsHiddenAndRetriedOnNextFetch() = runBlocking {
        pages[null] = page(notification(1, listOf("home")), notification(2, listOf("home")))
        inbox.notifications(OWNER, "home")
        consumeResults.add(Result.failure(IOException("offline")))

        assertTrue(inbox.consume(OWNER, 1).isFailure)
        assertEquals(listOf(2L), ids(inbox.notifications(OWNER, "home")))

        inbox.fetchFirstPage(OWNER)
        assertEquals(listOf(1L, 1L), consumed)
        assertNull(store.values.keys.firstOrNull { it.contains("PENDING") })
    }

    @Test
    fun clearEmptiesTheCache() = runBlocking {
        pages[null] = page(notification(1, listOf("home")))
        inbox.notifications(OWNER, "home")

        inbox.clear()

        assertNull(store.notifications)
        requests.clear()
        inbox.notifications(OWNER, "home")
        assertEquals(listOf<String?>(null), requests)
    }

    @Test
    fun staleMarkFetchesOnNextLookupWithinMaxAge() = runBlocking {
        pages[null] = page(notification(1, listOf("home")))
        inbox.notifications(OWNER, "home")
        requests.clear()

        inbox.markStale()
        inbox.notifications(OWNER, "home")
        inbox.notifications(OWNER, "home")

        assertEquals(listOf<String?>(null), requests)
    }

    @Test
    fun configuredMaxAgeDecidesWhenToFetch() = runBlocking {
        val shortLived = newInbox(maxAgeMs = 60_000)
        pages[null] = page(notification(1, listOf("home")))
        shortLived.notifications(OWNER, "home")
        requests.clear()

        clock += 59_000
        shortLived.notifications(OWNER, "home")
        assertTrue(requests.isEmpty())

        clock += 2_000
        shortLived.notifications(OWNER, "home")
        assertEquals(listOf<String?>(null), requests)
    }

    @Test
    fun syncFollowsNextCursorAcrossPages() = runBlocking {
        pages[null] = page(notification(1, listOf("home")), nextCursor = "page-2")
        pages["page-2"] = page(notification(2, listOf("home")))

        assertEquals(listOf(1L, 2L), ids(inbox.notifications(OWNER, "home")))
        assertEquals(listOf(null, "page-2"), requests)
    }

    private companion object {
        const val OWNER = "anon-1:user-1"
    }
}
