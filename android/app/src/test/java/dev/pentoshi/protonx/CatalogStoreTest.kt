package dev.pentoshi.protonx

import dev.pentoshi.protonx.data.CatalogStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogStoreTest {
    @Test
    fun theServerListIsStaleAfterTenMinutes() {
        val now = 1_000_000_000L
        assertFalse(CatalogStore.isStale(now - CatalogStore.TTL_MS, now))
        assertTrue(CatalogStore.isStale(now - CatalogStore.TTL_MS - 1, now))
        assertTrue(CatalogStore.isStale(0, now))
    }
}
