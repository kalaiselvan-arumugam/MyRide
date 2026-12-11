package com.kalaiselvan.ride.logs

/**
 * Build switch for the diagnostic logging. This value is a compile-time constant,
 * so [DETAIL_LOGS] `false` removes the detail code from the release build.
 */
object LogBuildConfig {
    /** DEBUG lines, the 1500-event buffer and crash files exist only in the internal build. */
    const val DETAIL_LOGS = false
}
