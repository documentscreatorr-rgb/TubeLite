package com.example.ui.library

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.R
import com.example.TubeLiteApp
import com.example.data.local.VideoEntity
import com.example.data.repository.LibraryTab
import com.example.data.repository.ThemePreference
import com.example.databinding.FragmentLibraryBinding
import com.example.ui.player.OfflinePlayerActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.launch

class LibraryFragment : Fragment() {

    interface Host {
        fun onOpenVideoFromLibrary(url: String)
        fun onOpenInYoutubeFromLibrary(url: String)
        fun onShareVideoFromLibrary(url: String, title: String)
        fun onAdBlockSettingChanged(enabled: Boolean)
        fun onResetAdBlockCounter()
        fun onOpenSettings()
    }

    private var _binding: FragmentLibraryBinding? = null
    private val binding get() = _binding!!

    private var host: Host? = null

    private val viewModel: LibraryViewModel by viewModels {
        val repository = (requireActivity().application as TubeLiteApp).repository
        LibraryViewModel.Factory(repository)
    }

    private lateinit var adapter: VideoListAdapter
    private var suppressSwitchCallbacks = false
    private var suppressThemeCallback = false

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
        _binding = FragmentLibraryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupRecyclerView()
        setupControls()
        observeUiState()
    }

    private fun setupRecyclerView() {
        adapter = VideoListAdapter(
            onItemClick = { item -> handleVideoItemClick(item) },
            onMoreClick = { anchor, item -> showItemMenu(anchor, item) }
        )
        binding.rvLibraryVideos.layoutManager = LinearLayoutManager(requireContext())
        binding.rvLibraryVideos.setHasFixedSize(true)
        binding.rvLibraryVideos.itemAnimator = null
        binding.rvLibraryVideos.adapter = adapter
    }

    private fun handleVideoItemClick(item: VideoEntity) {
        if (viewModel.activeTab.value == LibraryTab.DOWNLOADS) {
            when {
                item.hasPlayableOfflineFile() -> {
                    startActivity(OfflinePlayerActivity.createIntent(requireContext(), item.videoId))
                }
                item.isActivelyDownloading() -> {
                    // Tap-to-pause remains disabled; tapping an active download opens the video.
                    host?.onOpenVideoFromLibrary(item.url)
                }
                else -> {
                    val app = requireActivity().application as TubeLiteApp
                    app.downloadManager.resumeOrRetryDownload(item)
                    Snackbar.make(binding.root, R.string.msg_download_resumed, Snackbar.LENGTH_SHORT).show()
                }
            }
        } else {
            host?.onOpenVideoFromLibrary(item.url)
        }
    }

    private fun setupControls() {
        binding.btnOpenSettings.setOnClickListener {
            host?.onOpenSettings()
        }
        binding.switchAdBlock.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            viewModel.setAdBlockEnabled(isChecked)
            host?.onAdBlockSettingChanged(isChecked)
            val msg = if (isChecked) R.string.msg_adblock_enabled else R.string.msg_adblock_disabled
            Snackbar.make(binding.root, getString(msg), Snackbar.LENGTH_SHORT).show()
        }

        binding.switchAutoPip.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            viewModel.setAutoPipEnabled(isChecked)
        }

        binding.btnResetBlocked.setOnClickListener {
            host?.onResetAdBlockCounter()
            viewModel.resetBlockedCounter()
        }

        binding.themeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressThemeCallback) return@addOnButtonCheckedListener
            val pref = when (checkedId) {
                R.id.btnThemeDark -> ThemePreference.DARK
                R.id.btnThemeLight -> ThemePreference.LIGHT
                else -> ThemePreference.SYSTEM
            }
            if (pref != viewModel.uiState.value.themePreference) {
                viewModel.setThemePreference(pref)
                AppCompatDelegate.setDefaultNightMode(pref.nightMode)
            }
        }

        binding.libraryTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                val selected = when (tab.position) {
                    1 -> LibraryTab.WATCH_LATER
                    2 -> LibraryTab.BOOKMARKS
                    3 -> LibraryTab.DOWNLOADS
                    else -> LibraryTab.HISTORY
                }
                viewModel.selectTab(selected)
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) = Unit
            override fun onTabReselected(tab: TabLayout.Tab?) = Unit
        })

        binding.etFilterLibrary.doAfterTextChanged { editable ->
            viewModel.updateQuery(editable?.toString().orEmpty())
        }

        binding.btnClearList.setOnClickListener {
            val tabName = currentTabLabel(viewModel.activeTab.value)
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(R.string.action_clear_confirm_title, tabName))
                .setMessage(R.string.action_clear_confirm_body)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_confirm_clear) { _, _ ->
                    if (viewModel.activeTab.value == LibraryTab.DOWNLOADS) {
                        (requireActivity().application as TubeLiteApp).downloadManager.clearAllLocalFiles()
                    }
                    viewModel.clearCurrentTab()
                    Snackbar.make(
                        binding.root,
                        getString(R.string.msg_list_cleared, tabName),
                        Snackbar.LENGTH_SHORT
                    ).show()
                }
                .show()
        }
    }

    private fun observeUiState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: LibraryUiState) {
        suppressSwitchCallbacks = true
        binding.switchAdBlock.isChecked = state.adBlockEnabled
        binding.switchAutoPip.isChecked = state.autoPipEnabled
        suppressSwitchCallbacks = false

        binding.tvAdBlockDesc.setText(
            if (state.adBlockEnabled) R.string.adblock_card_desc_on else R.string.adblock_card_desc_off
        )
        val shieldColor = if (state.adBlockEnabled) {
            ContextCompat.getColor(requireContext(), R.color.yt_shield_green)
        } else {
            ContextCompat.getColor(requireContext(), R.color.yt_text_secondary)
        }
        binding.ivShieldIcon.setColorFilter(shieldColor)
        binding.tvBlockedCounter.text = getString(R.string.adblock_blocked_count, state.blockedCount)
        binding.tvBlockedCounter.setTextColor(shieldColor)

        suppressThemeCallback = true
        val targetBtnId = when (state.themePreference) {
            ThemePreference.DARK -> R.id.btnThemeDark
            ThemePreference.LIGHT -> R.id.btnThemeLight
            ThemePreference.SYSTEM -> R.id.btnThemeSystem
        }
        if (binding.themeToggleGroup.checkedButtonId != targetBtnId) {
            binding.themeToggleGroup.check(targetBtnId)
        }
        suppressThemeCallback = false

        val tabIndex = when (state.activeTab) {
            LibraryTab.HISTORY -> 0
            LibraryTab.WATCH_LATER -> 1
            LibraryTab.BOOKMARKS -> 2
            LibraryTab.DOWNLOADS -> 3
        }
        if (binding.libraryTabs.selectedTabPosition != tabIndex) {
            binding.libraryTabs.getTabAt(tabIndex)?.select()
        }

        adapter.activeTab = state.activeTab
        adapter.submitList(state.items)

        val isEmpty = state.items.isEmpty()
        binding.emptyStateContainer.isVisible = isEmpty
        binding.rvLibraryVideos.isVisible = !isEmpty
        binding.btnClearList.isEnabled = !isEmpty || state.query.isNotBlank()

        if (isEmpty) {
            when (state.activeTab) {
                LibraryTab.HISTORY -> {
                    binding.ivEmptyIcon.setImageResource(R.drawable.ic_history)
                    binding.tvEmptyTitle.setText(R.string.empty_history_title)
                    binding.tvEmptySubtitle.setText(R.string.empty_history_subtitle)
                }
                LibraryTab.WATCH_LATER -> {
                    binding.ivEmptyIcon.setImageResource(R.drawable.ic_watch_later)
                    binding.tvEmptyTitle.setText(R.string.empty_watch_later_title)
                    binding.tvEmptySubtitle.setText(R.string.empty_watch_later_subtitle)
                }
                LibraryTab.BOOKMARKS -> {
                    binding.ivEmptyIcon.setImageResource(R.drawable.ic_bookmark_outlined)
                    binding.tvEmptyTitle.setText(R.string.empty_bookmarks_title)
                    binding.tvEmptySubtitle.setText(R.string.empty_bookmarks_subtitle)
                }
                LibraryTab.DOWNLOADS -> {
                    binding.ivEmptyIcon.setImageResource(R.drawable.ic_download)
                    binding.tvEmptyTitle.setText(R.string.empty_downloads_title)
                    binding.tvEmptySubtitle.setText(R.string.empty_downloads_subtitle)
                }
            }
        }
    }

    fun selectTab(tab: LibraryTab) {
        if (isAdded) {
            viewModel.selectTab(tab)
        }
    }

    private fun showItemMenu(anchor: View, item: VideoEntity) {
        val app = requireActivity().application as TubeLiteApp
        val isDownloadsTab = viewModel.activeTab.value == LibraryTab.DOWNLOADS
        val hasOfflineFile = item.hasPlayableOfflineFile()
        val isActivelyDownloading = item.isActivelyDownloading()
        val isPausedOrFailed = item.downloadStatus == VideoEntity.DOWNLOAD_STATUS_PAUSED ||
            item.downloadStatus == VideoEntity.DOWNLOAD_STATUS_FAILED

        val popup = PopupMenu(requireContext(), anchor)
        popup.menuInflater.inflate(R.menu.video_item_menu, popup.menu)

        popup.menu.findItem(R.id.menu_play_offline)?.isVisible = isDownloadsTab && hasOfflineFile
        popup.menu.findItem(R.id.menu_pause_download)?.isVisible = isDownloadsTab && isActivelyDownloading
        popup.menu.findItem(R.id.menu_resume_download)?.apply {
            isVisible = isDownloadsTab && !hasOfflineFile && !isActivelyDownloading
            title = getString(
                if (item.downloadStatus == VideoEntity.DOWNLOAD_STATUS_FAILED) {
                    R.string.action_retry_download
                } else {
                    R.string.action_resume_download
                }
            )
        }
        popup.menu.findItem(R.id.menu_save_device_downloads)?.isVisible =
            isDownloadsTab && hasOfflineFile && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        popup.menu.findItem(R.id.menu_share_offline)?.isVisible = isDownloadsTab && hasOfflineFile
        popup.menu.findItem(R.id.menu_watch_online)?.isVisible = isDownloadsTab
        popup.menu.findItem(R.id.menu_cancel_download)?.isVisible =
            isDownloadsTab && (isActivelyDownloading || isPausedOrFailed)
        popup.menu.findItem(R.id.menu_remove)?.isVisible =
            !(isDownloadsTab && (isActivelyDownloading || isPausedOrFailed))

        popup.menu.findItem(R.id.menu_watch_later)?.apply {
            isVisible = !isDownloadsTab
            title = getString(if (item.isWatchLater) R.string.msg_removed_watch_later else R.string.action_watch_later)
        }
        popup.menu.findItem(R.id.menu_bookmark)?.apply {
            isVisible = !isDownloadsTab
            title = getString(if (item.isBookmark) R.string.msg_removed_bookmark else R.string.action_bookmark)
        }
        popup.menu.findItem(R.id.menu_download_youtube)?.isVisible = !isDownloadsTab || !hasOfflineFile

        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.menu_play_offline -> {
                    startActivity(OfflinePlayerActivity.createIntent(requireContext(), item.videoId))
                    true
                }
                R.id.menu_pause_download -> {
                    app.downloadManager.pauseDownload(item.videoId)
                    Snackbar.make(binding.root, R.string.msg_download_paused, Snackbar.LENGTH_SHORT).show()
                    true
                }
                R.id.menu_resume_download -> {
                    app.downloadManager.resumeOrRetryDownload(item)
                    Snackbar.make(binding.root, R.string.msg_download_resumed, Snackbar.LENGTH_SHORT).show()
                    true
                }
                R.id.menu_cancel_download -> {
                    app.downloadManager.cancelDownload(item.videoId)
                    Snackbar.make(binding.root, R.string.msg_download_cancelled, Snackbar.LENGTH_SHORT).show()
                    true
                }
                R.id.menu_save_device_downloads -> {
                    viewLifecycleOwner.lifecycleScope.launch {
                        val res = app.downloadManager.exportToDeviceDownloads(item)
                        res.onSuccess { name ->
                            Snackbar.make(
                                binding.root,
                                getString(R.string.msg_saved_to_device_downloads, name),
                                Snackbar.LENGTH_SHORT
                            ).show()
                        }.onFailure {
                            Snackbar.make(binding.root, R.string.msg_save_to_device_failed, Snackbar.LENGTH_SHORT).show()
                        }
                    }
                    true
                }
                R.id.menu_share_offline -> {
                    val shareIntent = app.downloadManager.buildShareOfflineIntent(item)
                    if (shareIntent != null) {
                        runCatching {
                            startActivity(Intent.createChooser(shareIntent, getString(R.string.action_share_offline_file)))
                        }
                    } else {
                        Snackbar.make(binding.root, R.string.msg_offline_file_missing, Snackbar.LENGTH_SHORT).show()
                    }
                    true
                }
                R.id.menu_watch_online -> {
                    host?.onOpenVideoFromLibrary(item.url)
                    true
                }
                R.id.menu_watch_later -> {
                    viewModel.toggleWatchLater(item)
                    true
                }
                R.id.menu_bookmark -> {
                    viewModel.toggleBookmark(item)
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
                R.id.menu_remove -> {
                    if (isDownloadsTab) {
                        app.downloadManager.cancelDownload(item.videoId)
                    } else {
                        viewModel.removeFromCurrentTab(item.videoId)
                    }
                    Snackbar.make(binding.root, R.string.msg_item_removed, Snackbar.LENGTH_SHORT).show()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun currentTabLabel(tab: LibraryTab): String = when (tab) {
        LibraryTab.HISTORY -> getString(R.string.tab_history)
        LibraryTab.WATCH_LATER -> getString(R.string.tab_watch_later)
        LibraryTab.BOOKMARKS -> getString(R.string.tab_bookmarks)
        LibraryTab.DOWNLOADS -> getString(R.string.tab_downloads)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "library_fragment"
    }
}
