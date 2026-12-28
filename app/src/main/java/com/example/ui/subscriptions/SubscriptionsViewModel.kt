package com.example.ui.subscriptions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.ChannelEntity
import com.example.data.repository.LibraryRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class SubscriptionFilter {
    ALL,
    VIDEOS,
    SHORTS
}

data class SubscriptionsUiState(
    val channels: List<ChannelEntity> = emptyList(),
    val selectedChannelKey: String? = null,
    val filter: SubscriptionFilter = SubscriptionFilter.ALL,
    val feedVideos: List<SubscriptionVideoItem> = emptyList(),
    val allFeedCount: Int = 0,
    val hideShortsEnabled: Boolean = false,
    val isLoading: Boolean = false,
    val hasFetchedOnce: Boolean = false
) {
    val selectedChannel: ChannelEntity?
        get() = selectedChannelKey?.let { key -> channels.firstOrNull { it.channelKey == key } }
}

class SubscriptionsViewModel(
    private val repository: LibraryRepository
) : ViewModel() {

    private val _selectedChannelKey = MutableStateFlow<String?>(null)
    private val _filter = MutableStateFlow(SubscriptionFilter.ALL)
    private val _rawFeed = MutableStateFlow<List<SubscriptionVideoItem>>(emptyList())
    private val _isLoading = MutableStateFlow(false)
    private val _hasFetchedOnce = MutableStateFlow(false)

    private var fetchJob: Job? = null
    private var lastFetchedKeys: List<String> = emptyList()

    private data class FeedControl(
        val selectedKey: String?,
        val filter: SubscriptionFilter,
        val isLoading: Boolean,
        val hasFetched: Boolean
    )

    private val controlFlow = combine(
        _selectedChannelKey,
        _filter,
        _isLoading,
        _hasFetchedOnce
    ) { key, filter, loading, fetched ->
        FeedControl(key, filter, loading, fetched)
    }

    val uiState: StateFlow<SubscriptionsUiState> = combine(
        repository.subscriptionsFlow,
        _rawFeed,
        controlFlow,
        repository.appSettings
    ) { channels, rawFeed, ctrl, settings ->
        val validKey = ctrl.selectedKey?.takeIf { k -> channels.any { it.channelKey == k } }
        val hideShorts = settings.hideShortsEnabled
        val effectiveFilter = if (hideShorts && ctrl.filter == SubscriptionFilter.SHORTS) {
            SubscriptionFilter.ALL
        } else {
            ctrl.filter
        }
        val filtered = rawFeed.filter { item ->
            if (hideShorts && item.isShort) return@filter false
            val matchesChannel = validKey == null || item.channelKey == validKey
            val matchesType = when (effectiveFilter) {
                SubscriptionFilter.ALL -> true
                SubscriptionFilter.VIDEOS -> !item.isShort
                SubscriptionFilter.SHORTS -> item.isShort
            }
            matchesChannel && matchesType
        }
        SubscriptionsUiState(
            channels = channels,
            selectedChannelKey = validKey,
            filter = effectiveFilter,
            feedVideos = filtered,
            allFeedCount = if (hideShorts) rawFeed.count { !it.isShort } else rawFeed.size,
            hideShortsEnabled = hideShorts,
            isLoading = ctrl.isLoading,
            hasFetchedOnce = ctrl.hasFetched
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = SubscriptionsUiState()
    )

    init {
        viewModelScope.launch {
            repository.subscriptionsFlow.collect { channels ->
                val keys = channels.map { it.channelKey }
                if (keys != lastFetchedKeys) {
                    lastFetchedKeys = keys
                    if (keys.isEmpty()) {
                        fetchJob?.cancel()
                        _rawFeed.value = emptyList()
                        _selectedChannelKey.value = null
                        _isLoading.value = false
                        _hasFetchedOnce.value = true
                    } else {
                        refreshFeed(channels)
                    }
                }
            }
        }
    }

    fun selectChannel(channelKey: String?) {
        _selectedChannelKey.value = if (_selectedChannelKey.value == channelKey) null else channelKey
    }

    fun setFilter(filter: SubscriptionFilter) {
        _filter.value = filter
    }

    fun refreshFeed(explicitChannels: List<ChannelEntity>? = null) {
        val channels = explicitChannels ?: uiState.value.channels
        if (channels.isEmpty()) {
            _rawFeed.value = emptyList()
            _isLoading.value = false
            _hasFetchedOnce.value = true
            return
        }
        fetchJob?.cancel()
        _isLoading.value = true
        fetchJob = viewModelScope.launch {
            val items = SubscriptionFeedFetcher.fetchFeed(channels, repository)
            _rawFeed.value = items
            _isLoading.value = false
            _hasFetchedOnce.value = true
        }
    }

    fun toggleWatchLater(item: SubscriptionVideoItem, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val saved = repository.toggleWatchLater(item.url, item.title, item.channelName)
            onResult(saved)
        }
    }

    fun toggleBookmark(item: SubscriptionVideoItem, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val saved = repository.toggleBookmark(item.url, item.title, item.channelName)
            onResult(saved)
        }
    }

    class Factory(private val repository: LibraryRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return SubscriptionsViewModel(repository) as T
        }
    }
}
