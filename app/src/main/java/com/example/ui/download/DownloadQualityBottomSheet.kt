package com.example.ui.download

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import coil.load
import com.example.R
import com.example.TubeLiteApp
import com.example.databinding.BottomSheetDownloadQualityBinding
import com.example.download.VideoDownloadManager
import com.example.web.YoutubeUrlHelper
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch

/**
 * YouTube-style resolution picker bottom sheet for offline in-app Download requests.
 */
class DownloadQualityBottomSheet : BottomSheetDialogFragment() {

    interface Host {
        fun getPreferredDownloadQuality(): String
        fun onDownloadQualityConfirmed(
            url: String,
            title: String,
            channelName: String,
            quality: String,
            openInYoutube: Boolean
        )
    }

    private var _binding: BottomSheetDownloadQualityBinding? = null
    private val binding get() = _binding!!
    private var host: Host? = null

    private var selectedQuality: String = "720p"

    override fun onAttach(context: Context) {
        super.onAttach(context)
        host = context as? Host
    }

    override fun onDetach() {
        host = null
        super.onDetach()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetDownloadQualityBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val args = requireArguments()
        val url = args.getString(ARG_URL).orEmpty()
        val title = args.getString(ARG_TITLE).orEmpty()
        val channel = args.getString(ARG_CHANNEL).orEmpty()
        val videoId = YoutubeUrlHelper.extractVideoId(url)

        binding.tvDownloadVideoTitle.text = title.ifBlank { getString(R.string.default_video_title) }
        if (videoId != null) {
            binding.ivDownloadThumb.load(YoutubeUrlHelper.buildThumbnailUrl(videoId)) {
                crossfade(true)
                placeholder(R.drawable.bg_thumbnail_placeholder)
                error(R.drawable.bg_thumbnail_placeholder)
            }
            probeEstimatedSizes(videoId)
        }

        selectedQuality = host?.getPreferredDownloadQuality() ?: "720p"
        val initialCheckedId = when (selectedQuality) {
            "1080p" -> R.id.rbQuality1080
            "360p" -> R.id.rbQuality360
            "144p" -> R.id.rbQuality144
            else -> {
                selectedQuality = "720p"
                R.id.rbQuality720
            }
        }
        binding.rgDownloadQuality.check(initialCheckedId)
        updatePrimaryButtonLabel()

        binding.rgDownloadQuality.setOnCheckedChangeListener { _, checkedId ->
            selectedQuality = when (checkedId) {
                R.id.rbQuality1080 -> "1080p"
                R.id.rbQuality360 -> "360p"
                R.id.rbQuality144 -> "144p"
                else -> "720p"
            }
            updatePrimaryButtonLabel()
        }

        binding.btnSaveDownloadOnly.setOnClickListener {
            host?.onDownloadQualityConfirmed(
                url = url,
                title = title,
                channelName = channel,
                quality = selectedQuality,
                openInYoutube = true
            )
            dismissAllowingStateLoss()
        }

        binding.btnConfirmDownload.setOnClickListener {
            host?.onDownloadQualityConfirmed(
                url = url,
                title = title,
                channelName = channel,
                quality = selectedQuality,
                openInYoutube = false
            )
            dismissAllowingStateLoss()
        }
    }

    private fun probeEstimatedSizes(videoId: String) {
        val downloadManager = (requireActivity().application as? TubeLiteApp)?.downloadManager ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val estimates = runCatching { downloadManager.probeQualityEstimates(videoId) }.getOrNull() ?: return@launch
            if (!isAdded || _binding == null) return@launch
            applyEstimate(binding.tvQuality1080Desc, R.string.download_quality_1080p_desc, estimates["1080p"]?.estimatedBytes ?: 0L)
            applyEstimate(binding.tvQuality720Desc, R.string.download_quality_720p_desc, estimates["720p"]?.estimatedBytes ?: 0L)
            applyEstimate(binding.tvQuality360Desc, R.string.download_quality_360p_desc, estimates["360p"]?.estimatedBytes ?: 0L)
            applyEstimate(binding.tvQuality144Desc, R.string.download_quality_144p_desc, estimates["144p"]?.estimatedBytes ?: 0L)
        }
    }

    private fun applyEstimate(label: TextView, baseResId: Int, bytes: Long) {
        val base = getString(baseResId)
        label.text = if (bytes > 0L) {
            getString(R.string.download_quality_size_desc, "~${VideoDownloadManager.formatBytes(bytes)}", base)
        } else {
            base
        }
    }

    private fun updatePrimaryButtonLabel() {
        binding.btnConfirmDownload.text = getString(R.string.download_quality_action_primary, selectedQuality)
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "DownloadQualityBottomSheet"
        private const val ARG_URL = "arg_url"
        private const val ARG_TITLE = "arg_title"
        private const val ARG_CHANNEL = "arg_channel"

        fun newInstance(url: String, title: String, channelName: String): DownloadQualityBottomSheet {
            return DownloadQualityBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_URL, url)
                    putString(ARG_TITLE, title)
                    putString(ARG_CHANNEL, channelName)
                }
            }
        }
    }
}
