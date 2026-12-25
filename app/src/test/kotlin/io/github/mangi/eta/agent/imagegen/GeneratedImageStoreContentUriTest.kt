package io.github.mangi.eta.agent.imagegen

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GeneratedImageStoreContentUriTest {
    private val pngBytes = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAFgwJ/lxxc4QAAAABJRU5ErkJggg==",
    )

    @Test
    fun decodesContentUriThroughInjectedReader() {
        var requested: String? = null
        val decoded = GeneratedImageStore.decodeSourceBytes(
            source = "content://eta.test.images/preview/42",
            contentReader = { uri ->
                requested = uri
                pngBytes to "image/png"
            },
        )
        assertEquals("content://eta.test.images/preview/42", requested)
        assertArrayEquals(pngBytes, decoded?.first)
        assertEquals("image/png", decoded?.second)
    }

    @Test
    fun contentUriWithoutContextOrReaderIsRejectedSafely() {
        assertNull(GeneratedImageStore.decodeSourceBytes("content://eta.test.images/preview/42"))
    }

    @Test
    fun failedContentReaderReturnsNull() {
        assertNull(
            GeneratedImageStore.decodeSourceBytes(
                source = "content://eta.test.images/missing/7",
                contentReader = { null },
            ),
        )
    }

    @Test
    fun sniffingNeverReliesOnMimeDeclaredByContentProvider() {
        assertEquals("image/png", GeneratedImageStore.normalizeMimeType("image/jpeg", pngBytes))
    }
}
