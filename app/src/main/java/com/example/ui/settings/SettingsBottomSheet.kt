package com.example.ui.settings

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.BuildConfig
import com.example.R
import com.example.TubeLiteApp
import com.example.data.repository.AppSettings
import com.example.data.repository.LibraryRepository
import com.example.data.repository.ThemePreference
import com.example.databinding.DialogSettingsBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class SettingsBottomSheet : BottomSheetDialogFragment() {

    interface Host {
        fun onAdBlockSettingChanged(enabled: Boolean)
        fun onSettingsUpdated(settings: AppSettings)
        fun onRegionChanged(regionCode: String)
        fun onClearWebCacheRequested()
        fun onSearchHistoryErased()
        fun onSettingsReset()
    }

    private var _binding: DialogSettingsBinding? = null
    private val binding get() = _binding!!

    private lateinit var repository: LibraryRepository
    private var host: Host? = null
    private var suppressCallbacks = false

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
        _binding = DialogSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        repository = (requireActivity().application as TubeLiteApp).repository

        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }

        binding.tvAboutVersion.text = getString(R.string.settings_about, BuildConfig.VERSION_NAME)
        setupListeners()
        observeSettings()
    }

    private fun setupListeners() {
        binding.btnCloseSettings.setOnClickListener { dismiss() }

        binding.sheetThemeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressCallbacks) return@addOnButtonCheckedListener
            val pref = when (checkedId) {
                R.id.btnSheetThemeDark -> ThemePreference.DARK
                R.id.btnSheetThemeLight -> ThemePreference.LIGHT
                else -> ThemePreference.SYSTEM
            }
            if (pref != repository.appSettings.value.themePreference) {
                repository.setThemePreference(pref)
                dismiss()
                AppCompatDelegate.setDefaultNightMode(pref.nightMode)
            }
        }

        binding.switchSheetAutoPip.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            repository.setAutoPipEnabled(checked)
            host?.onSettingsUpdated(repository.appSettings.value)
        }

        binding.switchHideShorts.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            repository.setHideShortsEnabled(checked)
            host?.onSettingsUpdated(repository.appSettings.value)
        }

        binding.switchSwipeRefresh.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            repository.setSwipeRefreshEnabled(checked)
            host?.onSettingsUpdated(repository.appSettings.value)
        }

        binding.switchKeepScreenOn.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            repository.setKeepScreenOnEnabled(checked)
            host?.onSettingsUpdated(repository.appSettings.value)
        }

        binding.rowPlaybackSpeed.setOnClickListener { showSpeedPicker() }

        binding.switchPlaybackInFeeds.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            repository.setPlaybackInFeedsEnabled(checked)
            host?.onSettingsUpdated(repository.appSettings.value)
        }

        binding.switchAutoCaptions.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            repository.setAutoCaptionsEnabled(checked)
            host?.onSettingsUpdated(repository.appSettings.value)
        }

        binding.switchLoopVideo.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            repository.setLoopVideoEnabled(checked)
            host?.onSettingsUpdated(repository.appSettings.value)
        }

        binding.switchCleanPlayer.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            repository.setCleanPlayerEnabled(checked)
            host?.onSettingsUpdated(repository.appSettings.value)
        }

        binding.rowRegion.setOnClickListener { showRegionPicker() }

        binding.switchSheetAdBlock.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            repository.setAdBlockEnabled(checked)
            host?.onAdBlockSettingChanged(checked)
        }

        binding.switchPauseHistory.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            repository.setPauseHistoryEnabled(checked)
            host?.onSettingsUpdated(repository.appSettings.value)
        }

        binding.switchIncognito.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            repository.setIncognitoModeEnabled(checked)
            host?.onSettingsUpdated(repository.appSettings.value)
        }

        binding.rowEraseSearchHistory.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.pref_erase_search_confirm_title)
                .setMessage(R.string.pref_erase_search_confirm_body)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.pref_erase_search_confirm_action) { _, _ ->
                    repository.clearSearchHistory()
                    host?.onSearchHistoryErased()
                }
                .show()
        }

        binding.rowClearCache.setOnClickListener {
            host?.onClearWebCacheRequested()
        }

        binding.rowResetSettings.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.pref_reset_confirm_title)
                .setMessage(R.string.pref_reset_confirm_body)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.pref_reset_confirm_action) { _, _ ->
                    val previousNightMode = repository.appSettings.value.themePreference
                    repository.resetAppSettings()
                    host?.onSettingsReset()
                    if (previousNightMode != ThemePreference.SYSTEM) {
                        dismiss()
                        AppCompatDelegate.setDefaultNightMode(ThemePreference.SYSTEM.nightMode)
                    }
                }
                .show()
        }
    }

    private fun showSpeedPicker() {
        val speeds = AppSettings.PLAYBACK_SPEEDS
        val labels = speeds.map { AppSettings.formatSpeed(it) }.toTypedArray()
        val currentIdx = speeds.indexOfFirst { it == repository.appSettings.value.defaultPlaybackSpeed }
            .coerceAtLeast(0)

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.pref_speed_dialog_title)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                repository.setDefaultPlaybackSpeed(speeds[which])
                host?.onSettingsUpdated(repository.appSettings.value)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showRegionPicker() {
        val options = AppSettings.REGION_OPTIONS
        val labels = options.map { it.second }.toTypedArray()
        val currentIdx = options.indexOfFirst { it.first == repository.appSettings.value.preferredRegionCode }
            .coerceAtLeast(0)

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.pref_region_dialog_title)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val selectedCode = options[which].first
                if (selectedCode != repository.appSettings.value.preferredRegionCode) {
                    repository.setPreferredRegionCode(selectedCode)
                    host?.onRegionChanged(selectedCode)
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun observeSettings() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(repository.appSettings, repository.blockedCount) { settings, blocked ->
                    settings to blocked
                }.collect { (settings, blocked) ->
                    render(settings, blocked)
                }
            }
        }
    }

    private fun render(settings: AppSettings, blockedCount: Int) {
        suppressCallbacks = true

        val themeBtnId = when (settings.themePreference) {
            ThemePreference.DARK -> R.id.btnSheetThemeDark
            ThemePreference.LIGHT -> R.id.btnSheetThemeLight
            ThemePreference.SYSTEM -> R.id.btnSheetThemeSystem
        }
        if (binding.sheetThemeToggleGroup.checkedButtonId != themeBtnId) {
            binding.sheetThemeToggleGroup.check(themeBtnId)
        }

        binding.switchSheetAutoPip.isChecked = settings.autoPipEnabled
        binding.switchHideShorts.isChecked = settings.hideShortsEnabled
        binding.switchSwipeRefresh.isChecked = settings.swipeRefreshEnabled
        binding.switchKeepScreenOn.isChecked = settings.keepScreenOnEnabled

        binding.tvSpeedValue.text = AppSettings.formatSpeed(settings.defaultPlaybackSpeed)
        binding.switchPlaybackInFeeds.isChecked = settings.playbackInFeedsEnabled
        binding.switchAutoCaptions.isChecked = settings.autoCaptionsEnabled
        binding.switchLoopVideo.isChecked = settings.loopVideoEnabled
        binding.switchCleanPlayer.isChecked = settings.cleanPlayerEnabled
        binding.tvRegionValue.text = AppSettings.formatRegion(settings.preferredRegionCode)

        binding.switchSheetAdBlock.isChecked = settings.adBlockEnabled
        binding.tvSheetAdBlockStatus.text = getString(R.string.adblock_blocked_count, blockedCount)
        binding.switchPauseHistory.isChecked = settings.pauseHistoryEnabled
        binding.switchIncognito.isChecked = settings.incognitoModeEnabled

        suppressCallbacks = false
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "settings_bottom_sheet"
    }
}
