package com.tdee.app.data

import kotlinx.coroutines.CancellationException

/** [runCatching] for suspend calls: rethrows cancellation, so a cancelled coroutine stops. */
internal inline fun <T> catching(block: () -> T): Result<T> =
    runCatching(block).onFailure { if (it is CancellationException) throw it }
