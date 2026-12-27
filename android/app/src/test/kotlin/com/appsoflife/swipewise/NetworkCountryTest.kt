package com.appsoflife.swipewise

import android.content.Context
import android.telephony.TelephonyManager
import com.google.android.gms.location.LocationServices
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Offline near a border or abroad, the mobile network is the only thing that knows the country. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NetworkCountryTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun ask(): Any? {
        var answer: Any? = "none"
        GeofencePlugin().apply { initialize(context, LocationServices.getGeofencingClient(context)) }
            .onMethodCall(MethodCall("networkCountry", null), object : MethodChannel.Result {
                override fun success(result: Any?) { answer = result }
                override fun error(code: String, message: String?, details: Any?) = fail(code)
                override fun notImplemented() = fail("not implemented")
            })
        return answer
    }

    @Test
    fun `answers the network's country, not the SIM's, and empty without one`() {
        val phone = shadowOf(context.getSystemService(TelephonyManager::class.java))
        phone.setSimCountryIso("us")
        phone.setNetworkCountryIso("fr")
        assertEquals("fr", ask())
        phone.setNetworkCountryIso("")
        assertEquals("", ask())
    }
}
