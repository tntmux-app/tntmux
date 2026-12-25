package com.tntmux

import com.tntmux.core.testing.SessionListingFixtures
import com.tntmux.feature.settings.AboutDocumentKind
import kotlinx.serialization.json.Json
import org.junit.Test

class AppNavigationSerializationTest : SessionListingFixtures() {

    @Test
    fun navigationRouteSerializationRoundTripsStableUnicodeId() {
        val route = SessionsRoute("host-λ-🚀")
        val encoded = Json.encodeToString(SessionsRoute.serializer(), route)
        assertEquals(
            route,
            Json.decodeFromString(SessionsRoute.serializer(), encoded),
            "route round trip",
        )
        assertFalse(encoded.contains("authFlavor"), "route serialized host configuration")
    }

    @Test
    fun sealedAppRoutePolymorphicSerializationRoundTripsEveryRoute() {
        val routes: List<AppRoute> =
            listOf(
                CollectionRoute,
                ConnectionsRoute,
                ChooseHostRoute("tile-1"),
                EditHostRoute("host-1"),
                SessionsRoute("host-1", "tile-1"),
                HostPinsRoute("host-1"),
                SettingsRoute,
                SupportRoute,
                BugReportRoute(),
                BugReportRoute("crash-1"),
                AboutRoute,
                AboutDocumentRoute(AboutDocumentKind.LICENSE),
                AboutDocumentRoute(AboutDocumentKind.THIRD_PARTY_NOTICES),
                SshKeysRoute,
                TileRoute("tile-1"),
            )
        for (route in routes) {
            val encoded = Json.encodeToString(AppRoute.serializer(), route)
            assertEquals(
                route,
                Json.decodeFromString(AppRoute.serializer(), encoded),
                "sealed route round trip for $route",
            )
        }
    }
}
