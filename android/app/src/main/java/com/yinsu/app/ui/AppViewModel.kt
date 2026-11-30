package com.yinsu.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yinsu.app.data.local.TokenStore
import com.yinsu.app.domain.repository.ConnectionRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AppViewModel @Inject constructor(
    private val tokenStore: TokenStore,
    private val connection: ConnectionRepository,
) : ViewModel() {

    private val _needsOnboarding = MutableStateFlow(false)
    val needsOnboarding: StateFlow<Boolean> = _needsOnboarding.asStateFlow()

    init {
        val saved = tokenStore.load()
        _needsOnboarding.value = saved == null || saved.token.isEmpty()
        viewModelScope.launch {
            connection.restore()
        }
    }

    fun markPaired() {
        _needsOnboarding.value = false
    }
}
