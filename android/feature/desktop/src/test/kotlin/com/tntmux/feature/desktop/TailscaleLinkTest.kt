package com.tntmux.feature.desktop

import com.tntmux.core.connections.signInSite
import com.tntmux.core.ui.signInMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class TailscaleLinkTest {
    @Test
    fun messageNamesOnlyTheSiteTheLinkOpens() {
        assertEquals("login.tailscale.com", signInSite("https://login.tailscale.com/a/abc?x=1"))
        assertEquals("login.example", signInSite("https://login.example?next=/a"))
        assertEquals("login.example", signInSite("https://login.example#a/b"))
        assertEquals("login.example", signInSite("https://login.example"))
        val message =
            RuntimeEnvironment.getApplication()
                .resources
                .signInMessage("https://login.tailscale.com/a/abc")
        assertTrue(message, message.contains("Sign in at login.tailscale.com "))
        assertFalse(message, message.contains("/a/abc"))
    }
}
