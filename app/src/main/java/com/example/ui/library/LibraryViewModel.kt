package com.example.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.VideoEntity
import com.example.data.repository.LibraryRepository
import com.example.data.repository.LibraryTab
import com.example.data.repository.ThemePreference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class LibraryUiState(
    val activeTab: LibraryTab = LibraryTab.HISTORY,
    val query: String = "",
    val items: List<VideoEntity> = emptyList(),
    val adBlockEnabled: Boolean = true,
    val autoPipEnabled: Boolean = true,
    val blockedCount: Int = 0,
    val themePreference: ThemePreference = ThemePreference.SYSTEM
)

class LibraryViewModel(
    private val repository: LibraryRepository
) : ViewModel() {

    private val _activeTab = MutableStateFlow(LibraryTab.HISTORY)
    val activeTab: StateFlow<LibraryTab> = _activeTab.asStateFlow()

    private val _query = MutableStateFlow("")

    private val tabListsFlow = combine(
        repository.historyFlow,
        repository.watchLaterFlow,
        repository.bookmarksFlow,
        repository.downloadsFlow
    ) { history, watchLater, bookmarks, downloads ->
        mapOf(
            LibraryTab.HISTORY to history,
            LibraryTab.WATCH_LATER to watchLater,
            LibraryTab.BOOKMARKS to bookmarks,
            LibraryTab.DOWNLOADS to downloads
        )
    }

    private data class ListSnapshot(
        val tab: LibraryTab,
        val query: String,
        val videos: List<VideoEntity>
    )

    private val listDataFlow = combine(
        tabListsFlow,
        _activeTab,
        _query
    ) { allLists, tab, rawQuery ->
        val query = rawQuery.trim().lowercase()
        val baseVideos = allLists[tab].orEmpty()
        val filteredVideos = if (query.isEmpty()) {
            baseVideos
        } else {
            baseVideos.filter { item ->
                item.title.lowercase().contains(query) ||
                    item.channelName.lowercase().contains(query)
            }
        }
        ListSnapshot(tab, rawQuery, filteredVideos)
    }

    val uiState: StateFlow<LibraryUiState> = combine(
        listDataFlow,
        repository.appSettings,
        repository.blockedCount
    ) { snapshot, settings, blockedCount ->
        LibraryUiState(
            activeTab = snapshot.tab,
            query = snapshot.query,
            items = snapshot.videos,
            adBlockEnabled = settings.adBlockEnabled,
            autoPipEnabled = settings.autoPipEnabled,
            blockedCount = blockedCount,
            themePreference = settings.themePreference
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = LibraryUiState(
            adBlockEnabled = repository.appSettings.value.adBlockEnabled,
            autoPipEnabled = repository.appSettings.value.autoPipEnabled,
            blockedCount = repository.blockedCount.value,
            themePreference = repository.appSettings.value.themePreference
        )
    )

    fun selectTab(tab: LibraryTab) {
        _activeTab.value = tab
    }

    fun updateQuery(query: String) {
        _query.value = query
    }

    fun setAdBlockEnabled(enabled: Boolean) {
        repository.setAdBlockEnabled(enabled)
    }

    fun setAutoPipEnabled(enabled: Boolean) {
        repository.setAutoPipEnabled(enabled)
    }

    fun setThemePreference(preference: ThemePreference) {
        repository.setThemePreference(preference)
    }

    fun resetBlockedCounter() {
        repository.setBlockedCount(0)
    }

    fun toggleWatchLater(item: VideoEntity) {
        viewModelScope.launch {
            repository.toggleWatchLater(item.url, item.title, item.channelName)
        }
    }

    fun toggleBookmark(item: VideoEntity) {
        viewModelScope.launch {
            repository.toggleBookmark(item.url, item.title, item.channelName)
        }
    }

    fun removeFromCurrentTab(videoId: String) {
        val tab = _activeTab.value
        viewModelScope.launch {
            repository.removeFromTab(videoId, tab)
        }
    }

    fun clearCurrentTab() {
        val tab = _activeTab.value
        viewModelScope.launch {
            repository.clearTab(tab)
        }
    }

    class Factory(private val repository: LibraryRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return LibraryViewModel(repository) as T
        }
    }
}
