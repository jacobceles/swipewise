package com.appsoflife.swipewise

import android.content.Context
import java.util.concurrent.Executor

/** Tests opt in explicitly; no production hook or real service is involved. */
internal class AuthorizedDiagnosticsFixture(
    context: Context,
    header: (() -> DiagnosticsController.ReportHeader)? = null,
) : AutoCloseable {
    private val database = DiagnosticsDatabase(context)
    private val field = DiagnosticsController::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private val previous = field.get(null)

    init {
        val origin = "https://diagnostics.example"
        val controller = if (header == null) DiagnosticsController(database, origin, Executor { it.run() })
            else DiagnosticsController(database, origin, Executor { it.run() }, headerSource = header)
        controller.setSharing(true)
        controller.configure(1, "https://diagnostics.example", DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        field.set(null, controller)
        controller.clearInspection()
    }

    override fun close() {
        field.set(null, previous)
        database.close()
    }
}
