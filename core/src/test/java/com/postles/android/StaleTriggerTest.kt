package com.postles.android

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.os.bundleOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RobolectricConfig

class StaleTriggerTestActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(androidx.appcompat.R.style.Theme_AppCompat)
        super.onCreate(savedInstanceState)
    }
}

@RunWith(RobolectricTestRunner::class)
@RobolectricConfig(sdk = [34])
class StaleTriggerTest {
    private val delegate = object : InAppDelegate {
        override val autoShow = false
        override fun handle(action: InAppAction, context: Map<String, Any>, notification: PostlesNotification) = Unit
    }

    private fun launch(): Postles = Postles.initialize(
        RuntimeEnvironment.getApplication(),
        Config(apiKey = "pk_test", urlEndpoint = "https://postles.test", inAppDelegate = delegate),
    )

    @Test
    fun launchMarksCacheStale() {
        assertTrue(launch().inbox.stale)
    }

    @Test
    fun foregroundMarksCacheStaleWithAutoShowOff() {
        val postles = launch().apply { inbox.stale = false }

        Robolectric.buildActivity(StaleTriggerTestActivity::class.java).setup()

        assertTrue(postles.inbox.stale)
    }

    @Test
    fun onlyPostlesPushMarksCacheStale() {
        val postles = launch().apply { inbox.stale = false }

        postles.pushReceived(bundleOf("google.message_id" to "1"))
        assertFalse(postles.inbox.stale)

        postles.pushReceived(bundleOf(Constants.POSTLES_KEY to "true"))
        assertTrue(postles.inbox.stale)
    }
}
