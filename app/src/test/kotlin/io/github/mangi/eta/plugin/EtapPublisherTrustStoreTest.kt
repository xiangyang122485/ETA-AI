package io.github.mangi.eta.plugin

import io.github.mangi.eta.EtaApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = EtaApp::class, sdk = [36])
class EtapPublisherTrustStoreTest {
    @Test
    fun trustedPublisherKeyPersistsAndRevocationIsVisible() {
        val context = RuntimeEnvironment.getApplication()
        val store = PersistentEtapPublisherTrustStore(context)
        val publicKey = java.util.Base64.getEncoder().encodeToString(
            java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public.encoded,
        )
        val key = EtapPublisherTrustKey("market-test-key", "publisher.test", publicKey)
        try {
            store.put(key)
            val reopened = PersistentEtapPublisherTrustStore(context)
            assertEquals(key, reopened.find(key.keyId))
            assertTrue(reopened.all().any { it.keyId == key.keyId })
            reopened.revoke(key.keyId)
            assertTrue(PersistentEtapPublisherTrustStore(context).find(key.keyId)!!.revoked)
            assertFalse(InMemoryEtapPublisherTrustStore(listOf(key)).find(key.keyId)!!.revoked)
        } finally {
            context.getSharedPreferences("eta_etap_publisher_trust", 0).edit().remove(key.keyId).commit()
        }
    }
}
