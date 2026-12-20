package com.inkvault.feature.reader

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.inkvault.core.data.settings.RenderingPrefsSource
import com.inkvault.core.data.settings.SettingsWriter
import com.inkvault.core.data.settings.toggleEnhance
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** One persisted global flag drives the control and the reader's effective rendering. */
@HiltViewModel
class EnhanceViewModel @Inject constructor(
    rendering: RenderingPrefsSource,
    private val writer: SettingsWriter,
) : ViewModel() {
    val enabled: StateFlow<Boolean> = rendering.renderingPrefs
        .map { it.enhanceEnabled }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun toggle() {
        viewModelScope.launch { writer.toggleEnhance() }
    }
}
