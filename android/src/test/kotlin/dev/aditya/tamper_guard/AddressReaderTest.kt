package dev.aditya.tamper_guard

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class AddressReaderTest {
    @Test
    fun acceptsWhatBrowsersShowAsAnAddress() {
        for (address in listOf(
            "example.com",
            "https://example.com/some/path?q=casino",
            "https://example.com/some/path?q=casi…",
            "m.example.co.uk:8080/a#b",
            "192.168.1.1/admin",
            "http://localhost:3000",
            "bücher.example",
        )) {
            assertEquals(address, addressIn(address))
        }
        assertEquals("example.com", addressIn(" \u200Eexample.com\u200E "))
    }

    @Test
    fun refusesOtherText() {
        for (text in listOf("", "Search or type URL", "Example Domain", "casino", "about:blank", "12:59", "v1.2", "e.g. this")) {
            assertNull(addressIn(text), text)
        }
        assertNull(addressIn(null))
    }

    @Test
    fun tellsABrowserPageFromASearch() {
        for (page in listOf("about:blank", "chrome://history", "chrome-native://newtab", "data:text/html,hi")) {
            assertTrue(isBrowserPage(page), page)
        }
        for (search in listOf("site:instagram.com", "casino: best odds", "casino games")) {
            assertFalse(isBrowserPage(search), search)
        }
    }

    @Test
    fun readsTheAddressADescriptionOpensWith() {
        assertEquals(
            "example.com/some/path?q=casino",
            addressAtStart(" example.com/some/path?q=casino. Search or enter address"),
        )
        assertNull(addressAtStart("Search or enter address"))
        assertNull(addressAtStart(null))
    }
}
