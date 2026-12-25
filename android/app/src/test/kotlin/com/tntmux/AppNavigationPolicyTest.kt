package com.tntmux

import androidx.navigation3.runtime.NavKey
import org.junit.Assert.assertEquals
import org.junit.Test

class AppNavigationPolicyTest {
    @Test
    fun legacyTileKeysRoundTripWithoutChangingTheirSavedTargetOrIdentity() {
        val original = TileRoute("saved-tile-42")
        val json = kotlinx.serialization.json.Json
        val restored =
            json.decodeFromString(
                TileRoute.serializer(),
                json.encodeToString(TileRoute.serializer(), original),
            )
        assertEquals("saved-tile-42", restored.tileId)
        assertEquals(original, restored)
        assertEquals(original.hashCode(), restored.hashCode())
        assertEquals(original.toString(), restored.toString())
    }

    @Test
    fun desktopEntryFromNotificationsAndOldRoutesCannotDuplicateAPresenter() {
        val stack =
            mutableListOf<NavKey>(
                CollectionRoute,
                ConnectionsRoute,
                SessionsRoute("alpha"),
                TileRoute("a"),
            )
        returnToCollection(stack)
        assertEquals(listOf(CollectionRoute), stack)
        returnToCollection(stack)
        assertEquals(listOf(CollectionRoute), stack)
    }

    @Test
    fun backPreservesRootAndRemovesOnlyTheCurrentChild() {
        val stack = mutableListOf<NavKey>(CollectionRoute)
        popChildRoute(stack)
        assertEquals(listOf(CollectionRoute), stack)
        val sessions = SessionsRoute("alpha")
        val terminal = TileRoute("alpha-7")
        stack.addAll(listOf(sessions, terminal))
        popChildRoute(stack)
        assertEquals(listOf(CollectionRoute, sessions), stack)
        popChildRoute(stack)
        popChildRoute(stack)
        assertEquals(listOf(CollectionRoute), stack)
        stack.clear()
        popChildRoute(stack)
        assertEquals(emptyList<NavKey>(), stack)
    }

    @Test
    fun repeatedCurrentRouteIsSingleFlightButDistinctHostAndSessionRemainDistinct() {
        val stack = mutableListOf<NavKey>(CollectionRoute)
        val routes =
            listOf(
                SessionsRoute("alpha"),
                TileRoute("alpha-7"),
                TileRoute("alpha-8"),
                TileRoute("beta-8"),
                HostPinsRoute("beta"),
            )
        for (route in routes) {
            pushDistinctRoute(stack, route)
            pushDistinctRoute(stack, route)
            assertEquals(listOf(CollectionRoute) + routes.takeWhile { it != route } + route, stack)
        }
        popChildRoute(stack)
        assertEquals(TileRoute("beta-8"), stack.last())
    }

    @Test
    fun returningToAnEarlierRouteCreatesANewChildRatherThanDestroyingHistory() {
        val sessions = SessionsRoute("alpha")
        val pins = HostPinsRoute("alpha")
        val stack = mutableListOf<NavKey>(CollectionRoute, sessions, pins)
        pushDistinctRoute(stack, sessions)
        assertEquals(listOf(CollectionRoute, sessions, pins, sessions), stack)
        popChildRoute(stack)
        assertEquals(listOf(CollectionRoute, sessions, pins), stack)
        stack.clear()
        pushDistinctRoute(stack, CollectionRoute)
        assertEquals(listOf(CollectionRoute), stack)
    }
}
