package com.appsoflife.swipewise

import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Sends one immutable report per call. Synchronous: call off the main thread.
 * Never logs bodies, tokens, report IDs, capabilities or exception text.
 */
internal class DiagnosticsUploader(
    private val controller: DiagnosticsController,
    private val tokens: TokenProvider,
    client: OkHttpClient = OkHttpClient(),
    private val deadlineMs: Long = DEADLINE_MS,
    private val elapsed: () -> Long = { SystemClock.elapsedRealtime() },
) {
    /** App Check only; implementations bound their own wait and return null on failure. */
    fun interface TokenProvider {
        fun token(forceRefresh: Boolean): String?
    }

    enum class Result { NOTHING, NO_TOKEN, ACKNOWLEDGED, TERMINAL, RETRY }

    /** [body] is null unless the status is 200 and the body fits the bound. */
    private class Response(val code: Int, val body: ByteArray?)

    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    fun sendNextReport(): Result {
        // No App Check (Play Integrity) call when nothing could be claimed, e.g. sharing off.
        if (!controller.hasClaimableReport()) return Result.NOTHING
        val token = tokens.token(false) ?: return Result.NO_TOKEN
        val claim = controller.claimNextReport() ?: return Result.NOTHING
        val response = send(claim, token)
        if (response?.code != 401) return finish(claim, response)
        // One forced refresh; the retry is a new claim and spends another transmission.
        controller.completeClaim(claim, DiagnosticsController.ClaimResult.RETRY)
        val fresh = tokens.token(true) ?: return Result.RETRY
        val retry = controller.claimNextReport(claim.reportId) ?: return Result.RETRY
        return finish(retry, send(retry, fresh))
    }

    /**
     * Capability-only deletion: no App Check token, consent or account is needed, so it keeps
     * working while sharing is off, signed out or attestation is broken. Not cancelled by revocation.
     */
    fun sendDeletions(): Result {
        val batch = controller.nextDeletionBatch() ?: return Result.NOTHING
        val origin = controller.deletionOrigin() ?: return Result.RETRY
        val call = client.newCall(Request.Builder()
            .url("$origin$DELETE_PATH")
            .post(batch.bytes().toRequestBody(JSON))
            .build())
        call.timeout().timeout(deadlineMs, TimeUnit.MILLISECONDS)
        val verified = try {
            call.execute().use { response ->
                response.code == 200 && response.body.source().let { source ->
                    !source.request(MAX_BODY + 1L) && DiagnosticsResponse.deleteAck(source.buffer.readByteArray())
                }
            }
        } catch (_: IOException) {
            false
        }
        if (!verified) return Result.RETRY
        controller.completeDeletion(batch)
        return Result.ACKNOWLEDGED
    }

    /** Null when no response was received (not started, cancelled, network or timeout). */
    private fun send(claim: DiagnosticsController.ReportClaim, token: String): Response? {
        val origin = controller.trustedReportOrigin() ?: return null
        val request = Request.Builder()
            .url("$origin$REPORTS_PATH")
            .header("X-Firebase-AppCheck", token)
            .post(claim.bytes().toRequestBody(JSON))
            .build()
        val call = client.newCall(request)
        // Absolute deadline covering DNS, connect, write and read, never past the claim's lease.
        val remaining = claim.deadlineElapsedMillis - elapsed()
        call.timeout().timeout(minOf(deadlineMs, remaining).coerceAtLeast(1), TimeUnit.MILLISECONDS)
        // attachClaimCall rechecks the claim under the controller lock and registers the
        // cancel, so a revocation from then on cancels the call (even before execute).
        if (!controller.attachClaimCall(claim) { call.cancel() }) return null
        return try {
            call.execute().use { response ->
                val body = if (response.code != 200) null else response.body.source().let { source ->
                    if (source.request(MAX_BODY + 1L)) null else source.buffer.readByteArray()
                }
                Response(response.code, body)
            }
        } catch (_: IOException) {
            null
        } finally {
            controller.detachClaimCall(claim)
        }
    }

    private fun finish(claim: DiagnosticsController.ReportClaim, response: Response?): Result {
        if (response?.code == 200 && response.body != null) {
            val ack = DiagnosticsResponse.reportAck(response.body, claim.reportId)
            if (ack != null && controller.acknowledgeClaim(claim, ack.reportId, ack.expiry)) {
                return Result.ACKNOWLEDGED
            }
        }
        // Invalid, oversized or conflicting content is terminal for this upload; the
        // deletion receipt is retained. Everything else (incl. a second 401) retries later.
        return if (response?.code == 400 || response?.code == 409 || response?.code == 413) {
            controller.completeClaim(claim, DiagnosticsController.ClaimResult.TERMINAL)
            Result.TERMINAL
        } else {
            controller.completeClaim(claim, DiagnosticsController.ClaimResult.RETRY)
            Result.RETRY
        }
    }

    companion object {
        const val REPORTS_PATH = "/diagnostics/v1/reports"
        const val DELETE_PATH = "/diagnostics/v1/delete"
        const val DEADLINE_MS = 30_000L
        private const val MAX_BODY = 4096
        private val JSON = "application/json".toMediaType()
    }
}
