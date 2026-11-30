package com.panomc.platform.ui

import com.panomc.platform.UIManager.Companion.demoCachePolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DemoThemeManagerTest {
    @Test
    fun `shared theme paths are never stored`() {
        assertEquals("no-store", demoCachePolicy("/", 200, "text/html; charset=utf-8"))
        assertEquals("no-store", demoCachePolicy("/style.css", 200, "text/css"))
        assertEquals("no-store", demoCachePolicy("/_app/version.json", 200, "application/json"))
        assertEquals("no-store", demoCachePolicy("/runtime/svelte/index.js", 200, "text/javascript"))
        assertEquals("no-store", demoCachePolicy("/_app/immutable/chunks/x.js", 404, "text/plain"))
    }

    @Test
    fun `content hashed files keep their caching`() {
        assertNull(demoCachePolicy("/_app/immutable/chunks/abc.js", 200, "text/javascript"))
        assertEquals(
            "public, max-age=31536000, immutable",
            demoCachePolicy("/lib/be8641ae3b66de78/bootstrap.js", 200, "text/javascript")
        )
    }

    @Test
    fun `banner goes before the last body end and is escaped`() {
        val html = "<html><body><div>x</div></body></html>"
        val out = DemoThemeManager.injectBanner(html, "<Moon & \"Sun\">")

        assertTrue(out.indexOf("pano-demo-theme-bar") < out.indexOf("</body>"))
        assertTrue(out.contains("&lt;Moon &amp; &quot;Sun&quot;&gt;"))
        assertFalse(out.contains("<Moon"))
        assertTrue(out.contains("href=\"/theme/exit\""))
    }

    @Test
    fun `html without a body is left alone`() {
        assertEquals("{\"a\":1}", DemoThemeManager.injectBanner("{\"a\":1}", "Moon"))
    }
}
