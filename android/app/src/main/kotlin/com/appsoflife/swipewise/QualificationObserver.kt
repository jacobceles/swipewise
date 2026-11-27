package com.appsoflife.swipewise

/** Transient qualification-only observations; never a policy input or persistent recorder. */
internal object QualificationObserver {
    enum class Stage { REGISTERED, ENTER, EXIT, DECISION, OUTCOME }
    data class Event(
        val stage: Stage,
        val fence: String,
        val token: Long?,
        val verdict: ArrivalVerdict? = null,
        val outcome: DwellOutcome? = null,
    )

    @Volatile var listener: ((Event) -> Unit)? = null

    fun emit(event: Event) {
        try {
            listener?.invoke(event)
        } catch (_: Throwable) {
            // Qualification must never alter arrival handling.
        }
    }
}
