package com.appsoflife.swipewise

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.MessageDigest

/** Pins the reviewed contract independently of whatever happens to be in the app checkout. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticsFixtureTest {
    private fun fixture(name: String, version: String = "v1"): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/diagnostics_protocol/$version/$name")).use { it.readBytes() }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun canonical(value: Any): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
            "${JSONObject.quote(it)}:${canonical(value.get(it))}"
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        is Boolean -> value.toString()
        is Number -> {
            val decimal = value.toString().toBigDecimal()
            decimal.toBigIntegerExact().toString()
        }
        else -> error("Unsupported canonical value")
    }

    private fun reportHash(report: JSONObject): String {
        val input = JSONObject()
            .put("schemaVersion", report.get("schemaVersion"))
            .put("reportId", report.get("reportId"))
            .put("content", report.get("content"))
        // kind only when present, so alert reports keep their pre-health hashes.
        if (report.has("kind")) input.put("kind", report.get("kind"))
        return digest(canonical(input).toByteArray(Charsets.UTF_8))
    }

    @Test fun `manifest and every frozen fixture match the approved hashes`() {
        val manifestBytes = fixture("manifest.json")
        assertEquals("9790c7fc1fea70d85546c907b15dabf2d6721bfa3e172eb06a07016e892cddc5", digest(manifestBytes))
        val files = JSONObject(String(manifestBytes, Charsets.UTF_8)).getJSONObject("files")
        for (name in files.keys()) assertEquals(name, files.getString(name), digest(fixture(name)))
    }

    @Test fun `v2 manifest pins every fixture and the v1 freeze it extends`() {
        val manifestBytes = fixture("manifest.json", "v2")
        assertEquals("019a2bd2c14992256158f1874859d37e832ebac8bcf97483f93c26077968a024", digest(manifestBytes))
        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        assertEquals(digest(fixture("manifest.json")), manifest.getString("v1FreezeId"))
        val files = manifest.getJSONObject("files")
        for (name in files.keys()) assertEquals(name, files.getString(name), digest(fixture(name, "v2")))
    }

    @Test fun `canonical hashes match both report fixtures`() {
        for (version in listOf("v1", "v2")) {
            val manifest = JSONObject(String(fixture("manifest.json", version), Charsets.UTF_8))
            val hashes = manifest.getJSONObject("canonicalReportHashes")
            for (name in hashes.keys()) {
                val report = JSONObject(String(fixture(name, version), Charsets.UTF_8))
                assertEquals(name, hashes.getString(name), reportHash(report))
            }
        }
    }

    @Test fun `a health check fixture is pinned and its hash covers the kind`() {
        val manifest = JSONObject(String(fixture("manifest.json", "v2"), Charsets.UTF_8))
        val report = JSONObject(String(fixture("valid-health-check.json", "v2"), Charsets.UTF_8))
        val hash = reportHash(report)
        assertEquals(manifest.getJSONObject("canonicalReportHashes").getString("valid-health-check.json"), hash)
        report.put("kind", "other")
        assertNotEquals(hash, reportHash(report))
    }

    @Test fun `capability is excluded but content remains covered`() {
        val report = JSONObject(String(fixture("valid-report.json"), Charsets.UTF_8))
        val original = reportHash(report)
        report.put("deletionCapability", "ignored for report hash")
        assertEquals(original, reportHash(report))
        report.getJSONObject("content").put("appBuild", 40)
        assertNotEquals(original, reportHash(report))
    }

    @Test fun `canonical form sorts nested keys and normalizes integral numbers`() {
        val value = JSONObject("""{"z":[1.0,{"b":true,"a":2}],"a":"text"}""")
        assertEquals("""{"a":"text","z":[1,{"a":2,"b":true}]}""", canonical(value))
    }
}
