package com.opentune.data

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName

/**
 * What a background job throws, caught: written to the log and kept for "Export diagnostics",
 * and the app goes on. Added to every long-lived scope, where one unexpected error (a reply
 * in a shape nobody planned for, a speaker going away mid-request) would otherwise close the
 * whole app, music and all.
 */
val Safe = CoroutineExceptionHandler { context, error ->
    val where = context[CoroutineName]?.name ?: "background job"
    lastError = "${java.util.Date()} in $where\n${error.stackTraceToString().take(8_000)}"
    runCatching { DebugLog.e("Safe", "Caught in $where", error) }
}

/** The last error [Safe] caught, for diagnostics; null when there's been none this run. */
@Volatile var lastError: String? = null
    private set
