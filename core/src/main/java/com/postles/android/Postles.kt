package com.postles.android

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.gson.JsonObject
import com.postles.android.network.NetworkManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID

open class Postles protected constructor(
    app: Application,
    val config: Config
) {

    // A custom setter would otherwise clash with the public setExternalId on the JVM
    @set:JvmName("assignExternalId")
    private var externalId: String? = null
        set(value) {
            field = value
            libraryScope.launch { inbox.claim(cacheOwner()) }
        }
    private var network: NetworkManager = NetworkManager(config)
    private val preferences: Preferences = Preferences(app)
    private val libraryScope: CoroutineScope = CoroutineScope(
        ProcessLifecycleOwner.get().lifecycleScope.coroutineContext +
            CoroutineExceptionHandler { _, error ->
                Log.e(LOG_TAG, "Unexpected error in Postles", error)
                config.inAppDelegate?.onError(error)
            }
    )

    private var currentActivity: WeakReference<AppCompatActivity?> = WeakReference(null)
    private var needsForegroundCheck: Boolean = true
    private var resumedActivities: Int = 0
    private var lastInAppFetch: Long = 0
    private val skipNotificationSet: MutableSet<Long> = mutableSetOf()
    internal val inbox = InAppInbox(
        store = PersistentInboxStore(preferences, File(app.noBackupFilesDir, IN_APP_CACHE_FILE)),
        gson = network.gson,
        fetchPage = { cursor ->
            network.get<Page<JsonObject>>(path = "notifications", user = currentAlias(), cursor = cursor)
        },
        sendConsume = { id ->
            network.put<Unit>(path = "notifications/$id", body = currentAlias())
        },
        maxAgeMs = config.inAppCacheMaxAgeMs,
    )

    private val inAppDelegate: InAppDelegate?
        get() = config.inAppDelegate

    init {
        libraryScope.launch(Dispatchers.IO) { File(app.filesDir, IN_APP_CACHE_FILE).delete() }
        inbox.markStale()
        app.registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityCreated(p0: Activity, p1: Bundle?) = Unit
                override fun onActivityDestroyed(p0: Activity) = Unit
                override fun onActivityPaused(p0: Activity) {
                    if (p0 is AppCompatActivity) resumedActivities = (resumedActivities - 1).coerceAtLeast(0)
                }
                override fun onActivitySaveInstanceState(p0: Activity, p1: Bundle) = Unit
                override fun onActivityStarted(p0: Activity) = Unit
                override fun onActivityStopped(p0: Activity) = Unit

                override fun onActivityResumed(p0: Activity) {
                    if (p0 is AppCompatActivity) {
                        currentActivity = WeakReference(p0)
                        resumedActivities += 1
                        if (needsForegroundCheck) {
                            needsForegroundCheck = false
                            inbox.markStale()
                            if (inAppDelegate?.autoShow == true) showLatestNotificationIfNeeded()
                        }
                    }
                }
            }
        )
        libraryScope.launch {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStop(owner: LifecycleOwner) {
                        needsForegroundCheck = true
                    }
                }
            )
        }
    }

    /**
     * Identify a given user
     *
     * This can be used either for anonymous or known users. When a user transitions from
     * anonymous to known, call identify again to automatically alias ther users together.
     *
     * Call identify whenever user traits (attributes) change to make sure they are updated.
     *
     * @param id An optional known user identifier
     * @param email Optional email address of the user
     * @param phone Optional phone number of the user
     * @param traits Attributes of the user
     */
    suspend fun identify(
        id: String?,
        email: String? = null,
        phone: String? = null,
        traits: Map<String, Any> = emptyMap()
    ) {
        identify(
            identity = Identity(
                anonymousId = getOrAndOrSetAnonymousId(),
                externalId = id,
                phone = phone,
                email = email,
                traits = traits
            )
        )
    }

    /**
     * Identify a given user
     *
     * This can be used either for anonymous or known users. When a user transitions from
     * anonymous to known, call identify again to automatically alias ther users together.
     *
     * Call identify whenever user traits (attributes) change to make sure they are updated.
     *
     * @param identity An object representing a Postles user identity
     */
    suspend fun identify(identity: Identity) {
        if (externalId == null) {
            identity.externalId?.let {
                alias(anonymousId = getOrAndOrSetAnonymousId(), externalId = it)
            }
        }

        externalId = identity.externalId
        network.post<Unit>(path = "identify", body = identity)
    }

    /**
     * Manually set the external identifier of the user
     *
     * This should be used if the app manages user identities outside of the identify/alias flow.
     *
     * @param id A string representing the external identifier of the user
     */
    fun setExternalId(id: String) {
        externalId = id
    }

    /**
     * Alias an anonymous user to a known user
     *
     * Calling alias will only work once, repeated calls will do nothing.
     *
     * **This method is automatically called by `identify` and should not need to be manually called**
     *
     * @param anonymousId The internal anonymous identifier of the user
     * @param externalId The known user identifier
     */
    suspend fun alias(anonymousId: String, externalId: String) {
        this.externalId = externalId
        network.post<Unit>(
            path = "alias",
            body = Alias(
                anonymousId = anonymousId,
                externalId = externalId
            )
        )
    }

    /**
     * Clears out the externalId and stored anonymousId
     *
     * It is suggested that you call this when a user logs out of your app
     */
    fun reset() {
        this.externalId = null
        preferences.anonymousId = null
        libraryScope.launch { inbox.clear() }
    }

    /**
     * Track an event
     *
     * Send events for both anonymous and identified users to Postles to
     * trigger journeys or lists.
     *
     * @param event A string name of the event
     * @param properties A dictionary of attributes associated to the event
     * @param geo Where the event happened. Leave as `null` to use the location
     * the request came from, or pass [EventLocation.NoLocation] to store none
     */
    fun track(event: String, properties: Map<String, Any> = emptyMap(), geo: EventLocation? = null) {
        val event = Event(
            name = event,
            anonymousId = getOrAndOrSetAnonymousId(),
            externalId = externalId,
            properties = properties,
            geo = geo,
        )
        libraryScope.launch {
            postEvent(listOf(event))
        }
    }

    /**
     * Register device and push notifications
     *
     * This method registers the current device. It is intended to send up the
     * push notification token, but can also be used to know what device the
     * user is using.
     *
     * @param token An optional push notification token
     */
    fun register(
        token: String,
        appBuild: Int,
        appVersion: String
    ) {
        val deviceId = preferences.deviceUuid ?: UUID.randomUUID().toString().apply {
            preferences.deviceUuid = this
        }

        val device = Device(
            anonymousId = getOrAndOrSetAnonymousId(),
            externalId = externalId,
            token = token,
            deviceId = deviceId,
            appBuild = appBuild,
            appVersion = appVersion,
        )
        libraryScope.launch {
            network.post<Unit>(path = "devices", body = device)
        }
    }

    /**
     * Returns a page of notifications
     */
    suspend fun getNotifications(): Result<Page<PostlesNotification>> {
        if (externalId == null) return Result.failure(IllegalStateException(NOT_IDENTIFIED_IN_APP_MESSAGE))
        return inbox.fetchFirstPage(cacheOwner())
    }

    /**
     * Returns cached notifications for a screen, fetching first when the cache is empty, stale or past its max age
     */
    suspend fun getNotifications(screen: String): Result<List<PostlesNotification>> {
        if (externalId == null) return Result.failure(IllegalStateException(NOT_IDENTIFIED_IN_APP_MESSAGE))
        return inbox.notifications(cacheOwner(), screen)
    }

    suspend fun getTopics(): Result<Page<Topic>> {
        val externalId = this.externalId
            ?: return Result.failure(IllegalStateException(NOT_IDENTIFIED_MESSAGE))
        return network.get<Page<Topic>>(
            path = "subscriptions",
            user = currentUser(externalId),
        )
    }

    suspend fun getTopicChannels(): Result<List<TopicChannel>> {
        val externalId = this.externalId
            ?: return Result.failure(IllegalStateException(NOT_IDENTIFIED_MESSAGE))
        return network.get<TopicChannelsResponse>(
            path = "subscriptions/channels",
            user = currentUser(externalId),
        ).map { it.channels }
    }

    suspend fun setTopic(subscriptionId: Long, state: TopicState): Result<Unit> {
        val externalId = this.externalId
            ?: return Result.failure(IllegalStateException(NOT_IDENTIFIED_MESSAGE))
        if (state == TopicState.NOT_OPTED_IN) {
            return Result.failure(
                IllegalArgumentException("Topic updates only accept SUBSCRIBED or UNSUBSCRIBED")
            )
        }
        return network.put<Unit>(
            path = "subscriptions/$subscriptionId",
            body = mapOf("state" to state),
            user = currentUser(externalId)
        )
    }

    suspend fun setTopics(updates: List<TopicUpdate>): Result<Unit> {
        val externalId = this.externalId
            ?: return Result.failure(IllegalStateException(NOT_IDENTIFIED_MESSAGE))
        if (updates.size > 100) {
            return Result.failure(
                IllegalArgumentException("A topic update can contain at most 100 entries")
            )
        }
        return network.put(
            path = "subscriptions",
            body = updates,
            user = currentUser(externalId)
        )
    }

    suspend fun subscribeTopic(subscriptionId: Long): Result<Unit> =
        setTopic(subscriptionId, TopicState.SUBSCRIBED)

    suspend fun unsubscribeTopic(subscriptionId: Long): Result<Unit> =
        setTopic(subscriptionId, TopicState.UNSUBSCRIBED)

    @Deprecated(
        message = "Use getTopics. NOT_OPTED_IN is mapped to SubscriptionState.UNSUBSCRIBED.",
        replaceWith = ReplaceWith("getTopics()")
    )
    suspend fun getSubscriptions(): Result<Page<SubscriptionPreference>> =
        getTopics().map { page ->
            Page(
                results = page.results.map { it.toSubscriptionPreference() },
                nextCursor = page.nextCursor
            )
        }

    @Deprecated(
        message = "Use setTopic. SubscriptionState only represents subscribed and unsubscribed.",
        replaceWith = ReplaceWith(
            "setTopic(subscriptionId, if (state == SubscriptionState.SUBSCRIBED) TopicState.SUBSCRIBED else TopicState.UNSUBSCRIBED)"
        )
    )
    suspend fun setSubscription(subscriptionId: Long, state: SubscriptionState): Result<Unit> =
        setTopic(subscriptionId, state.toTopicState())

    @Deprecated(
        message = "Use subscribeTopic.",
        replaceWith = ReplaceWith("subscribeTopic(subscriptionId)")
    )
    suspend fun subscribe(subscriptionId: Long): Result<Unit> = subscribeTopic(subscriptionId)

    @Deprecated(
        message = "Use unsubscribeTopic.",
        replaceWith = ReplaceWith("unsubscribeTopic(subscriptionId)")
    )
    suspend fun unsubscribe(subscriptionId: Long): Result<Unit> = unsubscribeTopic(subscriptionId)

    /**
     * Fetches the latest notifications and processes them based on the InAppDelegate's response.
     *
     * A SKIP moves to the next notification, and these checks don't offer the skipped one again until the app restarts.
     * A check never replaces a notification that is already open.
     */
    fun showLatestNotification() {
        claimInAppFetch(force = true)
        fetchLatestNotification()
    }

    /**
     * Runs the InAppDelegate over the cached notifications for a screen
     *
     * A SKIP moves to the next match and is not remembered: every call offers all of the screen's unread notifications,
     * including ones skipped by [showLatestNotification] without a screen.
     * A check never replaces a notification that is already open.
     */
    fun showLatestNotification(screen: String) {
        libraryScope.launch {
            try {
                for (notification in getNotifications(screen).getOrThrow()) {
                    when (inAppDelegate?.onNew(notification)) {
                        InAppDisplayState.SHOW -> {
                            present(notification, screen, replaceOpen = false)
                            return@launch
                        }
                        InAppDisplayState.CONSUME -> consume(notification, thenShowNext = false, screen = screen)
                        InAppDisplayState.SKIP -> continue
                        null -> {
                            Log.d(LOG_TAG, "No InAppDelegate to decide on notification: ${notification.id}")
                            return@launch
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(LOG_TAG, "An unexpected error occurred in showLatestNotification", e)
                inAppDelegate?.onError(e)
            }
        }
    }

    private fun showLatestNotificationIfNeeded() {
        if (claimInAppFetch(force = false)) fetchLatestNotification()
    }

    @Synchronized
    private fun claimInAppFetch(force: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!force && lastInAppFetch != 0L && now - lastInAppFetch < Constants.IN_APP_FETCH_THROTTLE_MS) return false
        lastInAppFetch = now
        return true
    }

    private fun fetchLatestNotification() {
        libraryScope.launch {
            try {
                for (notification in getNotifications().getOrThrow().results) {
                    if (skipNotificationSet.contains(notification.id)) continue
                    when (inAppDelegate?.onNew(notification)) {
                        InAppDisplayState.SHOW -> {
                            present(notification, screen = null, replaceOpen = false)
                            return@launch
                        }
                        InAppDisplayState.CONSUME -> {
                            consume(notification)
                            return@launch
                        }
                        InAppDisplayState.SKIP -> skipNotificationSet.add(notification.id)
                        null -> {
                            Log.d(LOG_TAG, "No InAppDelegate to decide on notification: ${notification.id}")
                            return@launch
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(LOG_TAG, "An unexpected error occurred in showLatestNotification", e)
                inAppDelegate?.onError(e)
            }
        }
    }

    /**
     * Shows an in-app notification as a DialogFragment.
     */
    suspend fun show(
        notification: PostlesNotification,
    ) {
        present(notification, screen = null, replaceOpen = true)
    }

    private suspend fun present(notification: PostlesNotification, screen: String?, replaceOpen: Boolean) {
        val shown = withContext(Dispatchers.Main) {
            val fragmentManager = currentActivity.get()?.supportFragmentManager
            if (fragmentManager == null) {
                val state = IllegalStateException("No fragment manager available to show in-app notification.")
                Log.e(LOG_TAG, "Exception", state)
                inAppDelegate?.onError(state)
                return@withContext false
            }

            val existingDialog = fragmentManager.findFragmentByTag(InAppDialogFragment.DIALOG_TAG) as? DialogFragment
            if (existingDialog != null) {
                if (!replaceOpen) {
                    Log.d(LOG_TAG, "Leaving the open InAppDialogFragment up instead of showing: ${notification.id}")
                    return@withContext false
                }
                Log.d(LOG_TAG, "Dismissing existing InAppDialogFragment.")
                existingDialog.dismissAllowingStateLoss()
            }

            InAppDialogFragment.newInstance(
                notification = notification,
                delegate = object : InAppDelegate {

                    override val autoShow: Boolean
                        get() = inAppDelegate?.autoShow == true

                    override val useDarkMode: Boolean
                        get() = inAppDelegate?.useDarkMode == true

                    override fun handle(
                        action: InAppAction,
                        context: Map<String, Any>,
                        notification: PostlesNotification
                    ) {
                        if (action == InAppAction.DISMISS) {
                            libraryScope.launch {
                                consume(notification, thenShowNext = true, screen = screen)
                            }
                        }
                        inAppDelegate?.handle(action, context, notification)
                    }

                    override fun onError(error: Throwable) {
                        inAppDelegate?.onError(error)
                    }

                    override fun onNotificationShown(notification: PostlesNotification) {
                        inAppDelegate?.onNotificationShown(notification)
                    }
                }
            ).show(fragmentManager, InAppDialogFragment.DIALOG_TAG)
            Log.i(LOG_TAG, "Showing in-app notification dialog: ${notification.id}")
            true
        }

        if (shown && notification.content.readOnShow == true) {
            consume(notification, thenShowNext = screen == null, screen = screen)
        }
    }

    /**
     * Marks a notification as consumed/read on the backend.
     * (consume function remains largely the same as before)
     */
    suspend fun consume(
        notification: PostlesNotification,
        thenShowNext: Boolean = true,
    ) {
        consume(notification, thenShowNext, screen = null)
    }

    private suspend fun consume(
        notification: PostlesNotification,
        thenShowNext: Boolean,
        screen: String?,
    ) {
        val result = inbox.consume(cacheOwner(), notification.id).onSuccess {
            Log.i(LOG_TAG, "Notification ${notification.id} consumed successfully (via DialogFragment flow).")
        }.onFailure { error ->
            Log.e(LOG_TAG, "Failed to consume notification ${notification.id}", error)
            inAppDelegate?.onError(error)
        }
        if (!thenShowNext) return
        if (screen != null) showLatestNotification(screen) else if (result.isSuccess) showLatestNotification()
    }

    /**
     * Dismisses the currently shown in-app notification dialog.
     * This might be called programmatically by the app.
     */
    suspend fun dismiss(
        fragmentManager: FragmentManager,
        notification: PostlesNotification,
    ) {
        withContext(Dispatchers.Main) {
            val dialog = fragmentManager.findFragmentByTag(InAppDialogFragment.DIALOG_TAG) as? InAppDialogFragment
            dialog?.dismissAllowingStateLoss()
            Log.i(LOG_TAG, "Dismissed InAppDialogFragment for: ${notification.id}")
        }
    }


    /**
     * Handle deeplink navigation
     *
     * To allow for click tracking, all emails are click-wrapped in a Postles url
     * that then needs to be unwrapped for navigation purposes. This method
     * checks to see if a given URL is a Postles URL and if so, unwraps the url,
     * triggers the unwrapped URL and calls the Postles API to register that the
     * URL was executed.
     *
     * @param context The Android Context.
     * @param universalLink The URL that the app is trying to open.
     * @return True if the link was handled, false otherwise.
     */
    fun handle(universalLink: Uri): Boolean {
        val redirectUrl = trackRedirect(universalLink) ?: return false
        openUrl(redirectUrl)
        return true
    }

    /**
     * Handle push notification message refresh.
     *
     * Push notifications may come with an internal command to
     * check for in-app messages. This method should be called
     * from your push notification handler to allow the library
     * to process the command and show any in-app messages if needed.
     *
     * @param bundle The payload from the push notification.
     */
    fun pushReceived(bundle: Bundle) {
        if (isPostlesPush(bundle)) inbox.markStale()
        libraryScope.launch {
            val hasScreen = resumedActivities > 0
            if (isCheckMessagePush(bundle)) {
                // Silent check pushes exist only to trigger the fetch, so they skip the throttle
                if (hasScreen) showLatestNotification() else fetchLatestNotification()
            } else if (isPostlesPush(bundle) && inAppDelegate?.autoShow == true) {
                if (hasScreen) {
                    showLatestNotificationIfNeeded()
                } else {
                    needsForegroundCheck = true
                }
            }
        }
    }

    private fun openUrl(url: Uri) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, url).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                selector = null
            }
            currentActivity.get()!!.startActivity(intent)
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Error opening redirect", e)
            inAppDelegate?.onError(e)
        }
    }

    /**
     * Handle deeplink navigation
     *
     * To allow for click tracking, all emails are click-wrapped in a Postles url
     * that then needs to be unwrapped for navigation purposes. This method
     * checks to see if a given URL is a Postles URL and if so, unwraps the url,
     * triggers the unwrapped URL and calls the Postles API to register that the
     * URL was executed.
     *
     * @param universalLink The URL that the app is trying to open
     */
    fun getUriRedirect(universalLink: Uri): Uri? = trackRedirect(universalLink)

    fun isPostlesDeepLink(uri: Uri): Boolean {
        if (uri.getQueryParameter("r") == null) return false
        if (uri.path?.endsWith("/c") != true && uri.path?.contains("/c/") != true) return false
        val link = uri.toString().toHttpUrlOrNull() ?: return false
        val endpoint = config.urlEndpoint.toHttpUrlOrNull() ?: return false
        return link.isHttps && link.host == endpoint.host && link.port == endpoint.port
    }

    private fun trackRedirect(universalLink: Uri): Uri? {
        if (!isPostlesDeepLink(universalLink)) return null
        val redirect = universalLink.getQueryParameter("r")?.toUri() ?: return null
        if (!isAllowedRedirect(redirect)) {
            Log.w(LOG_TAG, "Ignoring a redirect whose scheme is not https or in allowedSchemes")
            return null
        }
        val link = universalLink.toString().toHttpUrlOrNull() ?: return null
        libraryScope.launch { network.click(link) }
        return redirect
    }

    private fun isAllowedRedirect(redirect: Uri): Boolean {
        val scheme = redirect.scheme?.lowercase() ?: return false
        return scheme == "https" || config.allowedSchemes.any { it.equals(scheme, ignoreCase = true) }
    }

    private suspend fun postEvent(events: List<Event>, retries: Int = 3) {
        network.post<Unit>(path = "events", body = events).onFailure { error ->
            if (retries <= 0) {
                return
            }
            postEvent(events, retries = retries - 1)
        }
    }

    private fun getOrAndOrSetAnonymousId(): String =
        preferences.anonymousId ?: UUID.randomUUID().toString().apply {
            preferences.anonymousId = this
        }

    private fun currentAlias(): Alias = Alias(
        anonymousId = getOrAndOrSetAnonymousId(),
        externalId = externalId
    )

    private fun cacheOwner(): String = "${getOrAndOrSetAnonymousId()}:${externalId.orEmpty()}"

    private fun currentUser(externalId: String): Alias = Alias(
        anonymousId = getOrAndOrSetAnonymousId(),
        externalId = externalId
    )

    companion object {
        private const val LOG_TAG = "Postles"
        private const val IN_APP_CACHE_FILE = "postles_in_app_cache.json"
        private const val NOT_IDENTIFIED_MESSAGE =
            "A user must be identified (via identify) before managing topic preferences"
        private const val NOT_IDENTIFIED_IN_APP_MESSAGE =
            "A user must be identified (via identify) before reading in-app notifications"

        /**
         * Initialize the library with the required API key and URL endpoint
         * **This must be called before any other methods**
         *
         * @param apiKey A generated public API key
         * @param urlEndpoint The based domain of the hosted Postles instance
         *
         */
        fun initialize(
            app: Application,
            apiKey: String,
            urlEndpoint: String,
            inAppDelegate: InAppDelegate? = null,
            isDebug: Boolean = false,
            inAppCacheMaxAgeMs: Long = Constants.IN_APP_CACHE_MAX_AGE_MS,
            allowedSchemes: Set<String> = emptySet(),
        ): Postles {
            require(apiKey.isNotEmpty())
            require(urlEndpoint.isNotEmpty())
            return initialize(
                app,
                Config(apiKey, urlEndpoint, inAppDelegate, isDebug, inAppCacheMaxAgeMs, allowedSchemes),
            )
        }

        /**
         * Initialize the library with a config
         * **This must be called before any other methods**
         *
         * @param config An initialized <code>Config</code>
         *
         */
        fun initialize(app: Application, config: Config): Postles = Postles(app, config)

        fun isPostlesPush(extras: Bundle?): Boolean =
            extras?.getString(Constants.POSTLES_KEY)?.toBoolean() ?: (extras?.getBoolean(Constants.POSTLES_KEY) == true)

        fun isCheckMessagePush(extras: Bundle?): Boolean =
            isPostlesPush(extras) &&
                extras?.getString(Constants.IN_APP_CHECK_MESSAGE_KEY)?.toBoolean() ?: (extras?.getBoolean(Constants.IN_APP_CHECK_MESSAGE_KEY) == true)
    }
}

internal fun Topic.toSubscriptionPreference(): SubscriptionPreference = SubscriptionPreference(
    subscriptionId = subscriptionId,
    name = name,
    channel = channel,
    state = when (state) {
        TopicState.SUBSCRIBED -> SubscriptionState.SUBSCRIBED
        TopicState.UNSUBSCRIBED, TopicState.NOT_OPTED_IN -> SubscriptionState.UNSUBSCRIBED
    }
)

private fun SubscriptionState.toTopicState(): TopicState = when (this) {
    SubscriptionState.SUBSCRIBED -> TopicState.SUBSCRIBED
    SubscriptionState.UNSUBSCRIBED -> TopicState.UNSUBSCRIBED
}
