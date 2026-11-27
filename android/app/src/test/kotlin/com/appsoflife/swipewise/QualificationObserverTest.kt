package com.appsoflife.swipewise

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QualificationObserverTest {
    @After fun clear() { QualificationObserver.listener = null }

    @Test fun defaultNoopAndTypedDelivery() {
        val event = QualificationObserver.Event(QualificationObserver.Stage.DECISION, "fence", 42L,
            ArrivalVerdict.VERIFIED, DwellOutcome.POSTED)
        QualificationObserver.emit(event)
        var observed: QualificationObserver.Event? = null
        QualificationObserver.listener = { observed = it }
        QualificationObserver.emit(event)
        assertEquals(event, observed)
    }

    @Test fun listenerFailureDoesNotEscape() {
        QualificationObserver.listener = { throw AssertionError("test") }
        QualificationObserver.emit(QualificationObserver.Event(QualificationObserver.Stage.ENTER, "fence", null))
    }
}
