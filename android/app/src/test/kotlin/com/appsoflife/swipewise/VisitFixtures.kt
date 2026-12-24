package com.appsoflife.swipewise

/** A visit whose last alert named [ids], all at the anchor, for tests that need one in place. */
internal fun visitAt(
    lat: Double, lng: Double, vararg ids: String, fence: String = "fence", atMillis: Long = System.currentTimeMillis(),
    accuracyM: Float? = 10f, sampleNanos: Long = 0L, footprintM: Double = 0.0,
) = VisitLock.Visit(lat, lng, accuracyM, atMillis, atMillis, fence,
    ids.map { VisitLock.NamedStore(it, null, lat, lng, footprintM) }, anchorNanos = sampleNanos)
