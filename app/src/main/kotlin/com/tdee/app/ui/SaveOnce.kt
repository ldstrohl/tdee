package com.tdee.app.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The save action of a form screen. A second tap does nothing while a save runs or after one
 * succeeded, so it cannot write the same data twice.
 */
class SaveOnce(private val scope: CoroutineScope) {
    private val _saved = MutableStateFlow(false)
    private var job: Job? = null

    /** Flips to true after a successful save. Observe it to navigate away. */
    val saved: StateFlow<Boolean> = _saved.asStateFlow()

    /** Runs [save], which returns false when it wrote nothing and the form must stay open. */
    fun run(save: suspend () -> Boolean) {
        if (_saved.value || job?.isActive == true) return
        job = scope.launch { _saved.value = save() }
    }
}
