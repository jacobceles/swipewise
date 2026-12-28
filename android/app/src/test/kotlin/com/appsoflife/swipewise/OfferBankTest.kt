package com.appsoflife.swipewise

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which pages the bank view opens and reads, and which settings count. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfferBankTest {
    private val chase = OfferSite.CHASE
    private val usBank = OfferSite.US_BANK

    @Test
    fun `only the bank's own https pages open`() {
        fun chaseOwns(url: String) = chase.owns(Uri.parse(url))
        assertTrue(chaseOwns("https://secure.chase.com/web/auth/dashboard"))
        assertTrue(chaseOwns("https://www.chase.com/"))
        assertTrue(usBank.owns(Uri.parse("https://onlinebanking.usbank.com/auth/login/")))
        for (other in listOf(
            "http://secure.chase.com/",
            "https://chase.com.example.org/",
            "https://notchase.com/",
            "https://example.org/chase.com",
            "https://secure.chase.com@example.org/",
            "intent://secure.chase.com/#Intent;end",
            "about:blank",
        )) assertFalse(other, chaseOwns(other))
    }

    @Test
    fun `the script runs only in the signed-in pages`() {
        fun runs(url: String) = chase.runsScriptAt(Uri.parse(url))
        assertTrue(runs("https://secure.chase.com/web/auth/dashboard#/dashboard/overview"))
        for (other in listOf(
            "https://secure.chase.com/web/auth/dashboard#/logon/logon/chaseOnline",
            "https://www.chase.com/web/auth/dashboard#/dashboard/overview",
            "https://secure.chase.com:8443/web/auth/dashboard#/dashboard/overview",
            "https://x@secure.chase.com/web/auth/dashboard#/dashboard/overview",
            "http://secure.chase.com/web/auth/dashboard#/dashboard/overview",
        )) assertFalse(other, runs(other))
        assertFalse(usBank.runsScriptAt(Uri.parse("https://onlinebanking.usbank.com/digital/servicing/customer-dashboard")))
    }

    @Test
    fun `a page from the settings stays in the bank's offers`() {
        val path = "/digital/servicing/dominjection/cashback-deals"
        assertEquals("https://onlinebanking.usbank.com$path", usBank.offersUrl(path))
        for (other in listOf(
            "/digital/servicing/transfers",
            "/digital/servicing/dominjection/../transfers",
            "https://example.org/digital/servicing/dominjection/",
            "@example.org/digital/servicing/dominjection/",
        )) assertNull(other, usBank.offersUrl(other))
    }

    @Test
    fun `an address is passed on without account numbers`() {
        val url = "https://secure.chase.com/web/auth/dashboard?a=1#/dashboard/merchantOffers/offer-hub?accountId=123456"
        assertEquals("/web/auth/dashboard#/dashboard/merchantOffers/offer-hub", OfferSite.place(Uri.parse(url)))
    }

    @Test
    fun `only our signature counts`() {
        assertTrue(OfferSignature.matches(SIGNED, SIGNATURE))
        assertFalse(OfferSignature.matches("$SIGNED ", SIGNATURE))
        assertFalse(OfferSignature.matches(SIGNED, SIGNATURE.replaceRange(20, 21, if (SIGNATURE[20] == 'A') "B" else "A")))
        assertFalse(OfferSignature.matches(SIGNED, ""))
        assertFalse(OfferSignature.matches(SIGNED, null))
        assertFalse(OfferSignature.matches(null, SIGNATURE))
    }

    private companion object {
        /** Signed with the real key, and no settings: useless to anyone who serves it. */
        const val SIGNED = "not a settings file"
        const val SIGNATURE = "MEQCIDLB9aKdkU6e2KB/xnE97hrv32wNWWOvtT76QAAegm0cAiBr/tRUmHjiX70GEdGjTueaATnnMHMlz4gMmisOUZQUWg=="
    }
}
