package com.appsoflife.swipewise

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Strict, bounded parser for the three closed v1 response shapes. */
internal object DiagnosticsResponse {
    // Not a data class: a generated toString would expose reportId in logs.
    class ReportAck(val reportId: String, val expiry: Long)
    private const val MAX_BODY = 4096
    private val errors = setOf("invalid_report", "unsupported_version", "body_too_large", "unauthorized",
        "conflict", "rate_limited", "unavailable")

    private fun fields(bytes: ByteArray): Map<String, Any>? = try {
        require(bytes.size <= MAX_BODY)
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        JsonReader(StringReader(text)).use { reader ->
            reader.isLenient = false
            val values = mutableMapOf<String, Any>()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                require(!values.containsKey(name))
                values[name] = when (reader.peek()) {
                    JsonToken.STRING -> reader.nextString()
                    JsonToken.NUMBER -> BigDecimal(reader.nextString()).longValueExact()
                    else -> error("Invalid response field")
                }
            }
            reader.endObject()
            require(reader.peek() == JsonToken.END_DOCUMENT)
            values
        }
    } catch (_: Exception) {
        null
    }

    fun reportAck(bytes: ByteArray, expectedId: String): ReportAck? {
        val f = fields(bytes) ?: return null
        if (f.keys != setOf("schemaVersion", "reportId", "status", "expiresAtEpochSeconds") ||
            f["schemaVersion"] != 1L || f["reportId"] != expectedId || f["status"] != "accepted"
        ) return null
        val expiry = f["expiresAtEpochSeconds"] as? Long ?: return null
        return if (expiry in 1..253402300799L) ReportAck(expectedId, expiry) else null
    }

    fun deleteAck(bytes: ByteArray): Boolean {
        val f = fields(bytes) ?: return false
        return f.keys == setOf("schemaVersion", "status") && f["schemaVersion"] == 1L && f["status"] == "processed"
    }

    fun error(bytes: ByteArray): String? {
        val f = fields(bytes) ?: return null
        if (f.keys != setOf("schemaVersion", "error") || f["schemaVersion"] != 1L) return null
        return (f["error"] as? String)?.takeIf { it in errors }
    }
}
