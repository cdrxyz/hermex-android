package com.uzairansar.hermex.core.network

import com.uzairansar.hermex.data.secure.SecretStore
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class SecurityHardeningTest {
    @Test
    fun rejectsIpv4MappedAndTranslationPrivateAddresses() {
        val mappedLoopback = InetAddress.getByAddress(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 127, 0, 0, 1),
        )
        val mappedMetadata = InetAddress.getByAddress(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()),
        )
        val nat64Private = InetAddress.getByAddress(
            byteArrayOf(0x00, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 10, 0, 0, 1),
        )
        val sixToFourPrivate = InetAddress.getByAddress(
            byteArrayOf(0x20, 0x02, 192.toByte(), 168.toByte(), 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
        )
        val publicIpv6 = InetAddress.getByName("2606:4700:4700::1111")

        assertFalse(isPublicNetworkAddress(mappedLoopback))
        assertFalse(isPublicNetworkAddress(mappedMetadata))
        assertFalse(isPublicNetworkAddress(nat64Private))
        assertFalse(isPublicNetworkAddress(sixToFourPrivate))
        assertTrue(isPublicNetworkAddress(publicIpv6))
    }
}
