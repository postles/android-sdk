package com.postles.android

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

internal interface InboxStore {
    fun getString(key: String): String?
    fun setString(key: String, value: String?)
    fun readNotifications(): String?
    fun writeNotifications(value: String?)
}

internal class PersistentInboxStore(
    private val preferences: Preferences,
    private val file: File,
) : InboxStore {
    override fun getString(key: String): String? = preferences.getString(key)
    override fun setString(key: String, value: String?) = preferences.setString(key, value)
    override fun readNotifications(): String? = if (file.exists()) file.readText() else null
    override fun writeNotifications(value: String?) {
        if (value == null) file.delete() else file.writeText(value)
    }
}

internal class InAppInbox(
    private val store: InboxStore,
    private val gson: Gson,
    private val fetchPage: suspend (cursor: String?) -> Result<Page<JsonObject>>,
    private val sendConsume: suspend (id: Long) -> Result<Unit>,
    private val maxAgeMs: Long = Constants.IN_APP_CACHE_MAX_AGE_MS,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Entry(val raw: JsonObject, val notification: PostlesNotification)

    private val mutex = Mutex()
    private var loaded = false
    private var entries: MutableList<Entry> = mutableListOf()
    private var pending: MutableSet<Long> = mutableSetOf()
    private var fetchedAt: Long? = null

    @Volatile
    internal var stale = false

    suspend fun fetchFirstPage(owner: String): Result<Page<PostlesNotification>> = locked {
        load(owner)
        retryPending()
        fetchPage(null).map { page ->
            val fetched = page.results.map { parse(it) }
            if (page.nextCursor == null) {
                replace(fetched)
            } else {
                val ids = fetched.map { it.notification.id }.toSet()
                entries = (fetched + entries.filterNot { it.notification.id in ids })
                    .filterNot { it.notification.id in pending }
                    .take(Constants.IN_APP_CACHE_LIMIT)
                    .toMutableList()
                saveEntries()
            }
            Page(fetched.map { it.notification }, page.nextCursor)
        }
    }

    suspend fun notifications(owner: String, screen: String): Result<List<PostlesNotification>> = locked {
        load(owner)
        val age = fetchedAt?.let { now() - it }
        if (stale || age == null || age < 0 || age >= maxAgeMs) {
            stale = false
            sync().onFailure {
                stale = true
                return@locked Result.failure(it)
            }
        }
        val name = screen.normalizedScreen()
        val time = now()
        Result.success(
            entries.map { it.notification }.filter { notification ->
                notification.id !in pending &&
                    (notification.expiresAt?.let { it.time > time } ?: true) &&
                    notification.content.screens.any { it.normalizedScreen() == name }
            }
        )
    }

    suspend fun consume(owner: String, id: Long): Result<Unit> {
        locked {
            load(owner)
            entries.removeAll { it.notification.id == id }
            saveEntries()
            pending.add(id)
            savePending()
        }
        return sendConsume(id).onSuccess {
            locked {
                pending.remove(id)
                savePending()
            }
        }
    }

    fun markStale() {
        stale = true
    }

    suspend fun claim(owner: String) = locked { load(owner) }

    suspend fun clear() = locked { wipe() }

    private suspend fun <T> locked(block: suspend () -> T): T =
        mutex.withLock { withContext(Dispatchers.IO) { block() } }

    private fun wipe() {
        entries = mutableListOf()
        pending = mutableSetOf()
        fetchedAt = null
        loaded = true
        store.writeNotifications(null)
        store.setString(KEY_PENDING, null)
        store.setString(KEY_FETCHED_AT, null)
        store.setString(KEY_OWNER, null)
    }

    private suspend fun sync(): Result<Unit> {
        retryPending()
        val fetched = mutableListOf<Entry>()
        var cursor: String? = null
        do {
            val page = fetchPage(cursor).getOrElse { return Result.failure(it) }
            fetched += page.results.map { parse(it) }
            cursor = page.nextCursor
        } while (cursor != null && fetched.size < Constants.IN_APP_CACHE_LIMIT)
        replace(fetched)
        return Result.success(Unit)
    }

    private suspend fun retryPending() {
        val sent = pending.filter { sendConsume(it).isSuccess }
        if (sent.isEmpty()) return
        pending.removeAll(sent.toSet())
        savePending()
    }

    private fun replace(fetched: List<Entry>) {
        entries = fetched.filterNot { it.notification.id in pending }
            .take(Constants.IN_APP_CACHE_LIMIT)
            .toMutableList()
        fetchedAt = now()
        saveEntries()
        store.setString(KEY_FETCHED_AT, fetchedAt.toString())
    }

    private fun parse(raw: JsonObject): Entry =
        Entry(raw, gson.fromJson(raw.deepCopy(), PostlesNotification::class.java))

    private fun load(owner: String) {
        if (store.getString(KEY_OWNER) != owner) {
            wipe()
            store.setString(KEY_OWNER, owner)
            return
        }
        if (loaded) return
        loaded = true
        fetchedAt = store.getString(KEY_FETCHED_AT)?.toLongOrNull()
        pending = store.getString(KEY_PENDING)
            ?.split(",")
            ?.mapNotNull { it.toLongOrNull() }
            ?.toMutableSet()
            ?: mutableSetOf()
        entries = runCatching {
            JsonParser.parseString(store.readNotifications().orEmpty()).asJsonArray
                .map { parse(it.asJsonObject) }
                .toMutableList()
        }.getOrElse {
            fetchedAt = null
            mutableListOf()
        }
    }

    private fun saveEntries() {
        store.writeNotifications(JsonArray().apply { entries.forEach { add(it.raw) } }.toString())
    }

    private fun savePending() {
        store.setString(KEY_PENDING, pending.takeIf { it.isNotEmpty() }?.joinToString(","))
    }

    private companion object {
        const val KEY_OWNER = "POSTLES_IN_APP_CACHE_OWNER"
        const val KEY_FETCHED_AT = "POSTLES_IN_APP_CACHE_FETCHED_AT"
        const val KEY_PENDING = "POSTLES_IN_APP_PENDING_CONSUMES"
    }
}

internal fun String.normalizedScreen(): String = trim().lowercase()
