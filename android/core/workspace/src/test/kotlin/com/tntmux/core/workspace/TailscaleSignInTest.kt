package com.tntmux.core.workspace

import com.tntmux.core.connections.tailnetReach
import com.tntmux.core.model.SavedHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TailscaleSignInTest {
    // A Tailscale SSH host is reached only over the tailnet, so one that can't be reached says this
    // phone's Tailscale must be on and signed in (it may be off, or its own sign-in expired);
    // another host's says nothing of it.

    @Test
    fun aTailscaleSshHostThatCantBeReachedSaysThePhoneNeedsTailscale() {
        val tailnet = SavedHost("t", "T", "t.tail")
        assertEquals(
            "Gone. Tailscale must be on and signed in on this phone.",
            tailnetReach(tailnet, "Gone."),
        )
        for (flavor in
            listOf(
                com.tntmux.core.model.AuthFlavor.PASSWORD,
                com.tntmux.core.model.AuthFlavor.SSH_KEY,
            )) {
            assertEquals("Gone.", tailnetReach(tailnet.copy(authFlavor = flavor), "Gone."))
        }
    }

    @Test
    fun linksFollowEachAddressWaitFromRequiredToFinished() {
        val signIns = TailscaleSignIns()
        val devbox = SavedHost("d", "Devbox", "devbox", 22, "dev")
        val otherPort = devbox.copy(id = "o", port = 2222)
        assertEquals(SignInHost("devbox", 22, "dev"), devbox.signInHost)
        assertTrue(signIns.links.value.isEmpty())
        signIns.onSignInRequired(1u, "devbox", 22u, "dev", "https://login.tailscale.com/a/1")
        signIns.onSignInRequired(2u, "devbox", 2222u, "dev", "https://login.tailscale.com/a/2")
        assertEquals("https://login.tailscale.com/a/1", signIns.links.value[devbox.signInHost])
        assertEquals("https://login.tailscale.com/a/2", signIns.links.value[otherPort.signInHost])
        assertNull(signIns.links.value[devbox.copy(user = "root").signInHost])
        // A newer link for the same wait replaces the older one.
        signIns.onSignInRequired(1u, "devbox", 22u, "dev", "https://login.tailscale.com/a/3")
        assertEquals("https://login.tailscale.com/a/3", signIns.links.value[devbox.signInHost])
        signIns.onSignInFinished(1u)
        assertEquals(
            mapOf(otherPort.signInHost to "https://login.tailscale.com/a/2"),
            signIns.links.value,
        )
        signIns.onSignInFinished(1u)
        assertEquals(1, signIns.links.value.size)
    }

    @Test
    fun twoConnectsToOneAddressWaitSeparatelyAndTheNewerLinkShows() {
        val signIns = TailscaleSignIns()
        val key = SignInHost("devbox", 22, "dev")
        signIns.onSignInRequired(5u, "devbox", 22u, "dev", "https://login.tailscale.com/a/older")
        signIns.onSignInRequired(7u, "devbox", 22u, "dev", "https://login.tailscale.com/a/newer")
        assertEquals("https://login.tailscale.com/a/newer", signIns.links.value[key])
        // The older connect ending must not hide the newer one's still-waiting link.
        signIns.onSignInFinished(5u)
        assertEquals("https://login.tailscale.com/a/newer", signIns.links.value[key])
        signIns.onSignInRequired(5u, "devbox", 22u, "dev", "https://login.tailscale.com/a/again")
        assertEquals("https://login.tailscale.com/a/newer", signIns.links.value[key])
        signIns.onSignInFinished(7u)
        assertEquals("https://login.tailscale.com/a/again", signIns.links.value[key])
        signIns.onSignInFinished(5u)
        assertTrue(signIns.links.value.isEmpty())
    }
}
