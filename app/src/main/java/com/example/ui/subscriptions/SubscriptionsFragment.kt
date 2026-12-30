package com.example.ui.subscriptions

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.R
import com.example.TubeLiteApp
import com.example.databinding.FragmentSubscriptionsBinding
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

class SubscriptionsFragment : Fragment(), ManageSubscriptionsBottomSheet.Host {

    interface Host {
        fun onOpenVideoFromSubscriptions(url: String)
        fun onOpenChannelFromSubscriptions(channelUrl: String)
        fun onOpenSearchFromSubscriptions()
        fun onOpenSettings()
        fun onShareVideoFromLibrary(url: String, title: String)
        fun onOpenInYoutubeFromLibrary(url: String)
    }

    private var _binding: FragmentSubscriptionsBinding? = null
    private val binding get() = _binding!!

    private var host: Host? = null

    private val viewModel: SubscriptionsViewModel by viewModels {
        val repository = (requireActivity().application as TubeLiteApp).repository
        SubscriptionsViewModel.Factory(repository)
    }

    private lateinit var avatarAdapter: ChannelAvatarAdapter
    private lateinit var videoAdapter: SubscriptionVideoAdapter
    private var suppressChipCallback = false

    override fun onAttach(context: Context) {
        super.onAttach(context)
        host = context as? Host
    }

    override fun onDetach() {
        super.onDetach()
        host = null
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSubscriptionsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupLists()
        setupControls()
        observeState()
    }

    private fun setupLists() {
        avatarAdapter = ChannelAvatarAdapter { channel ->
            viewModel.selectChannel(channel.channelKey)
        }
        binding.rvChannelAvatars.apply {
            layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
            setHasFixedSize(true)
            setItemViewCacheSize(16)
            itemAnimator = null
            adapter = avatarAdapter
        }

        videoAdapter = SubscriptionVideoAdapter(
            onVideoClick = { item -> host?.onOpenVideoFromSubscriptions(item.url) },
            onChannelClick = { item -> host?.onOpenChannelFromSubscriptions(item.channelUrl) },
            onMoreClick = { anchor, item -> showVideoMenu(anchor, item) }
        )
        binding.rvSubscriptionVideos.apply {
            layoutManager = LinearLayoutManager(requireContext())
            setHasFixedSize(true)
            setItemViewCacheSize(16)
            itemAnimator = null
            adapter = videoAdapter
        }
    }

    private fun setupControls() {
        binding.btnSubsSearch.setOnClickListener {
            host?.onOpenSearchFromSubscriptions()
        }
        binding.btnSubsSettings.setOnClickListener {
            host?.onOpenSettings()
        }
        binding.btnAllChannels.setOnClickListener {
            if (childFragmentManager.findFragmentByTag(ManageSubscriptionsBottomSheet.TAG) == null) {
                ManageSubscriptionsBottomSheet()
                    .show(childFragmentManager, ManageSubscriptionsBottomSheet.TAG)
            }
        }
        binding.btnVisitChannel.setOnClickListener {
            viewModel.uiState.value.selectedChannel?.let { ch ->
                host?.onOpenChannelFromSubscriptions(ch.channelUrl)
            }
        }
        binding.btnSubsEmptyAction.setOnClickListener {
            viewModel.uiState.value.selectedChannel?.let { ch ->
                host?.onOpenChannelFromSubscriptions(ch.channelUrl)
            }
        }

        binding.subsFilterChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressChipCallback) return@setOnCheckedStateChangeListener
            val filter = when (checkedIds.firstOrNull()) {
                R.id.chipVideos -> SubscriptionFilter.VIDEOS
                R.id.chipShorts -> SubscriptionFilter.SHORTS
                else -> SubscriptionFilter.ALL
            }
            viewModel.setFilter(filter)
        }

        binding.subsSwipeRefresh.setColorSchemeColors(
            ContextCompat.getColor(requireContext(), R.color.yt_red)
        )
        binding.subsSwipeRefresh.setProgressBackgroundColorSchemeColor(
            ContextCompat.getColor(requireContext(), R.color.yt_surface_elevated)
        )
        binding.subsSwipeRefresh.setOnRefreshListener {
            viewModel.refreshFeed()
        }
    }

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: SubscriptionsUiState) {
        val hasChannels = state.channels.isNotEmpty()
        binding.channelCarouselRow.isVisible = hasChannels
        binding.filterChipsScroll.isVisible = hasChannels
        binding.chipShorts.isVisible = !state.hideShortsEnabled
        binding.btnVisitChannel.isVisible = state.selectedChannel != null

        avatarAdapter.selectedChannelKey = state.selectedChannelKey
        avatarAdapter.submitList(state.channels)

        suppressChipCallback = true
        val targetChipId = when (state.filter) {
            SubscriptionFilter.ALL -> R.id.chipAll
            SubscriptionFilter.VIDEOS -> R.id.chipVideos
            SubscriptionFilter.SHORTS -> R.id.chipShorts
        }
        if (binding.subsFilterChipGroup.checkedChipId != targetChipId) {
            binding.subsFilterChipGroup.check(targetChipId)
        }
        suppressChipCallback = false

        videoAdapter.submitList(state.feedVideos)

        val showInitialSpinner = hasChannels && state.isLoading && state.feedVideos.isEmpty()
        binding.subsLoadingIndicator.isVisible = showInitialSpinner
        if (!state.isLoading) {
            binding.subsSwipeRefresh.isRefreshing = false
        }

        val showEmpty = !showInitialSpinner && state.feedVideos.isEmpty()
        binding.subsEmptyState.isVisible = showEmpty
        binding.rvSubscriptionVideos.isVisible = state.feedVideos.isNotEmpty()

        if (showEmpty) {
            when {
                !hasChannels -> {
                    binding.tvSubsEmptyTitle.setText(R.string.empty_subscriptions_title)
                    binding.tvSubsEmptySubtitle.setText(R.string.empty_subscriptions_subtitle)
                    binding.btnSubsEmptyAction.isVisible = false
                }
                state.allFeedCount > 0 || state.selectedChannel != null -> {
                    binding.tvSubsEmptyTitle.setText(R.string.subs_filter_empty_title)
                    binding.tvSubsEmptySubtitle.setText(R.string.subs_filter_empty_subtitle)
                    binding.btnSubsEmptyAction.isVisible = state.selectedChannel != null
                }
                else -> {
                    binding.tvSubsEmptyTitle.setText(R.string.subs_feed_empty_title)
                    binding.tvSubsEmptySubtitle.setText(R.string.subs_feed_empty_subtitle)
                    binding.btnSubsEmptyAction.isVisible = false
                }
            }
        }
    }

    private fun showVideoMenu(anchor: View, item: SubscriptionVideoItem) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menuInflater.inflate(R.menu.subscription_video_menu, popup.menu)
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.menu_watch_later -> {
                    viewModel.toggleWatchLater(item) { saved ->
                        if (_binding != null) {
                            Snackbar.make(
                                binding.root,
                                getString(
                                    if (saved) R.string.msg_added_watch_later
                                    else R.string.msg_removed_watch_later
                                ),
                                Snackbar.LENGTH_SHORT
                            ).show()
                        }
                    }
                    true
                }
                R.id.menu_bookmark -> {
                    viewModel.toggleBookmark(item) { saved ->
                        if (_binding != null) {
                            Snackbar.make(
                                binding.root,
                                getString(
                                    if (saved) R.string.msg_added_bookmark
                                    else R.string.msg_removed_bookmark
                                ),
                                Snackbar.LENGTH_SHORT
                            ).show()
                        }
                    }
                    true
                }
                R.id.menu_download_youtube -> {
                    host?.onOpenInYoutubeFromLibrary(item.url)
                    true
                }
                R.id.menu_share -> {
                    host?.onShareVideoFromLibrary(item.url, item.title)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    fun refreshIfNeeded() {
        if (isAdded && viewModel.uiState.value.channels.isNotEmpty() && !viewModel.uiState.value.hasFetchedOnce) {
            viewModel.refreshFeed()
        }
    }

    override fun onManageChannelOpened(channelUrl: String) {
        host?.onOpenChannelFromSubscriptions(channelUrl)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "subscriptions_fragment"
    }
}
