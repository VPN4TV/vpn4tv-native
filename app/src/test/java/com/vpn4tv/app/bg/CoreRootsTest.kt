package com.vpn4tv.app.bg

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CoreRootsTest {
    @Test
    fun theCoreUsesItsOwnList() {
        val config = JSONObject().put("outbounds", JSONArray().put(JSONObject().put("type", "direct"))).toString()
        val out = JSONObject(CoreRoots.applyTo(config))
        assertEquals("chrome", out.getJSONObject("certificate").getString("store"))
        assertEquals("direct", out.getJSONArray("outbounds").getJSONObject(0).getString("type"))
    }

    @Test
    fun aRootOfSomebodysOwnConfigStays() {
        val config = JSONObject().put("certificate", JSONObject().put("certificate", JSONArray().put("PEM"))).toString()
        val certificate = JSONObject(CoreRoots.applyTo(config)).getJSONObject("certificate")
        assertEquals("chrome", certificate.getString("store"))
        assertEquals("PEM", certificate.getJSONArray("certificate").getString(0))
    }

    @Test
    fun aStoreNamedInTheConfigIsKept() {
        val config = JSONObject().put("certificate", JSONObject().put("store", "system")).toString()
        assertSame(config, CoreRoots.applyTo(config))
    }
}
