package com.nuvio.tv.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch

@HiltViewModel
class LayoutSettingsViewModel @Inject constructor(
    private val preferences: LayoutPreferenceDataStore
) : ViewModel() {
    val wideFocusedPoster = preferences.focusedPosterBackdropExpandEnabled

    fun setWideFocusedPoster(wide: Boolean) {
        viewModelScope.launch { preferences.setFocusedPosterBackdropExpandEnabled(wide) }
    }
}
