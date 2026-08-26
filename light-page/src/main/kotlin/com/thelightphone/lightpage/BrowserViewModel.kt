package com.thelightphone.lightpage

import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.ui.LightThemeController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class BrowserViewModel(
    private val preferences: ReaderPreferences,
    launchUrl: String? = null
) : LightViewModel<Unit>() {

    private val launchRequest: String? = launchUrl?.let { UrlNormalizer.validate(it) }
    private var pendingLaunch: String? = launchRequest

    private val _uiState = MutableStateFlow(
        BrowserUiState(
            requestedUrl = launchRequest.orEmpty(),
            readerRequested = true,
            loading = launchRequest != null,
            loadingPhase = LoadingPhase.REQUESTED
        )
    )
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    private inline fun updateState(transform: (BrowserUiState) -> BrowserUiState) {
        _uiState.update { current ->
            val next = transform(current)
            next.copy(statusScreenVisible = next.loading || next.readerBlocked)
        }
    }

    init {
        // Set the initial Light theme before the first composition so the top bar
        // and drawer backgrounds match the persisted/default state instead of
        // flashing the controller default.
        if (_uiState.value.pageTheme == PageTheme.LIGHT) LightThemeController.setLightTheme()
        else LightThemeController.setDarkTheme()

        // Async preference restoration: the initial state starts empty with reader ON,
        // then DataStore values overwrite it once available. This avoids
        // blocking the main thread during ViewModel construction.
        viewModelScope.launch {
            combine(
                preferences.lastUrl,
                preferences.readerEnabled,
                preferences.pageTheme,
                preferences.cssInjectionEnabled,
                preferences.recentUrls,
            ) { values ->
                val lastUrl = values[0] as String?
                val readerEnabled = values[1] as Boolean
                val pageTheme = values[2] as PageTheme
                val cssInjectionEnabled = values[3] as Boolean

                @Suppress("UNCHECKED_CAST")
                val recentUrls = values[4] as List<String>
                val launch = pendingLaunch
                if (launch != null) {
                    pendingLaunch = null
                    val updated = recordVisit(launch, recentUrls)
                    updateState { current ->
                        current.copy(
                            requestedUrl = launch,
                            loading = true,
                            error = null,
                            readerRequested = readerEnabled,
                            pageTheme = pageTheme,
                            cssInjectionEnabled = cssInjectionEnabled,
                            recentUrls = updated,
                        )
                    }
                    persistVisit(launch, updated)
                } else {
                    updateState { current ->
                        current.copy(
                            requestedUrl = if (launchRequest == null && lastUrl != null && current.requestedUrl != lastUrl) {
                                lastUrl
                            } else {
                                current.requestedUrl
                            },
                            readerRequested = readerEnabled,
                            pageTheme = pageTheme,
                            cssInjectionEnabled = cssInjectionEnabled,
                            recentUrls = recentUrls,
                        )
                    }
                }
            }.collect { }
        }
    }

    fun onWebState(update: WebStateUpdate) {
        updateState { current ->
            current.copy(
                committedUrl = update.url ?: current.committedUrl,
                loading = update.loading ?: current.loading,
                loadingPhase = when {
                    update.loadingPhase != null -> update.loadingPhase
                    update.readerApplied == true -> LoadingPhase.READER_APPLIED
                    update.error != null -> LoadingPhase.ERROR
                    else -> current.loadingPhase
                },
                canGoBack = update.canGoBack ?: current.canGoBack,
                canGoForward = update.canGoForward ?: current.canGoForward,
                readerApplied = update.readerApplied ?: current.readerApplied,
                readerBlocked = when {
                    update.readerBlocked != null -> update.readerBlocked
                    update.error != null -> !current.readerForced && (update.error as? BrowserError.Reader)?.code == ReaderErrorCode.NOT_ELIGIBLE
                    else -> current.readerBlocked
                },
                error = when {
                    update.error != null -> update.error
                    update.clearError -> null
                    else -> current.error
                }
            )
        }
    }

    fun toggleReader() {
        val next = !_uiState.value.readerRequested
        updateState { it.copy(readerRequested = next, readerForced = true) }
        viewModelScope.launch { preferences.setReaderEnabled(next) }
    }

    fun toggleCssInjection() {
        val next = !_uiState.value.cssInjectionEnabled
        updateState {
            it.copy(
                cssInjectionEnabled = next,
                cssReloadRequest = if (it.committedUrl != null) it.cssReloadRequest + 1 else it.cssReloadRequest
            )
        }
        viewModelScope.launch { preferences.setCssInjectionEnabled(next) }
    }

    fun setPageTheme(theme: PageTheme) {
        updateState { it.copy(pageTheme = theme) }
        viewModelScope.launch { preferences.setPageTheme(theme) }
    }

    fun showMenu(visible: Boolean) = updateState { it.copy(menuVisible = visible) }

    fun showUrlDrawer(visible: Boolean) = updateState { it.copy(urlDrawerVisible = visible) }

    fun showUrlEditor(mode: UrlEditorMode) = updateState {
        it.copy(
            menuVisible = false,
            urlDrawerVisible = false,
            urlEditorVisible = true,
            urlEditorMode = mode,
            urlEditorInitialValue = when (mode) {
                is UrlEditorMode.Add -> ""
                is UrlEditorMode.Edit -> it.recentUrls.getOrNull(mode.index) ?: ""
            }
        )
    }

    fun closeUrlEditor() = updateState {
        it.copy(
            urlEditorVisible = false,
            urlEditorMode = UrlEditorMode.Add,
            urlEditorInitialValue = ""
        )
    }

    fun editUrl(index: Int, raw: String) {
        val normalized = UrlNormalizer.validate(raw)
        if (normalized == null) {
            closeUrlEditor()
            return
        }
        var persisted: List<String> = emptyList()
        updateState { current ->
            if (index !in current.recentUrls.indices) {
                current.copy(urlEditorVisible = false)
            } else {
                val others = current.recentUrls.filterIndexed { i, _ -> i != index }
                val updated = listOf(normalized) + others.filter { it != normalized }
                persisted = updated
                current.copy(
                    urlEditorVisible = false,
                    recentUrls = updated
                )
            }
        }
        viewModelScope.launch { if (persisted.isNotEmpty()) preferences.setRecentUrls(persisted) }
    }

    fun removeUrl(index: Int) {
        val updated = _uiState.value.recentUrls.toMutableList().apply {
            if (index in indices) removeAt(index)
        }
        updateState { current ->
            current.copy(recentUrls = updated)
        }
        viewModelScope.launch { preferences.setRecentUrls(updated) }
    }

    fun openWebInput(value: String, label: String) {
        updateState { it.copy(webInputEditor = WebInputEditorState(value, label)) }
    }

    fun closeWebInput() {
        updateState { it.copy(webInputEditor = null) }
    }

    fun submitUrl(raw: String) {
        val normalized = UrlNormalizer.validate(raw) ?: return
        val updated = recordVisit(normalized, _uiState.value.recentUrls)
        updateState { current ->
            current.copy(
                requestedUrl = normalized,
                loading = true,
                loadingPhase = LoadingPhase.REQUESTED,
                readerBlocked = false,
                readerForced = false,
                readerApplied = false,
                urlEditorVisible = false,
                urlDrawerVisible = false,
                menuVisible = false,
                recentUrls = updated,
                error = null
            )
        }
        persistVisit(normalized, updated)
    }

    fun proceedAnyway() {
        updateState { current ->
            if (!current.readerBlocked) current else current.copy(
                readerBlocked = false,
                readerForced = false,
                readerRequested = false,
                loadingPhase = LoadingPhase.READER_EXTRACTING,
                error = null
            )
        }
    }

    private fun recordVisit(normalized: String, base: List<String>): List<String> =
        (listOf(normalized) + base.filter { it != normalized }).take(MAX_RECENT_URLS)

    private fun persistVisit(normalized: String, updated: List<String>) {
        viewModelScope.launch {
            preferences.setLastUrl(normalized)
            preferences.setRecentUrls(updated)
        }
    }

    internal companion object {
        private const val MAX_RECENT_URLS = 20

    }
}
