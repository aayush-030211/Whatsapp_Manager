package com.synapse.wa.core.time

import java.time.Clock
import java.time.ZoneId
import javax.inject.Inject

/** Injectable time abstraction supporting fake clocks in TTL and attribution tests. */
interface TimeProvider {
    val clock: Clock

    /** Current epoch milliseconds from [clock]. */
    fun nowMs(): Long = clock.millis()
}

/** System UTC/default-zone implementation of [TimeProvider]. */
class SystemTimeProvider
    @Inject
    constructor(
        override val clock: Clock,
    ) : TimeProvider {
        constructor() : this(Clock.system(ZoneId.systemDefault()))
    }
