package com.example.ui.card

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import coil.load
import com.example.R
import com.example.TubeLiteApp
import com.example.databinding.BottomSheetCardActionsBinding
import com.example.web.YoutubeUrlHelper
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch

/**
 * External Material 3 bottom drawer opened when tapping a video card's 3-dot overflow button
 * on Home, Search, Subscriptions, Channel, or Watch Up Next feeds.
 */
class CardActionBottomSheet : BottomSheetDialogFragment() {

    interface Host {
        fun onCardDownloadRequested(url: String, title: String, channelName: String)
        fun onCardPlayRequested(url: String)
        fun onCardWatchLaterRequested(url: String, title: String, channelName: String)
        fun onCardShareRequested(url: String, title: String)
        fun onCardNotInterestedRequested(
            url: String,
            title: String,
            channelName: String,
            channelUrl: String
        )
    }

    private var _binding: BottomSheetCardActionsBinding? = null
    private val binding get() = _binding!!
    private var host: Host? = null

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
        _binding = BottomSheetCardActionsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val args = requireArguments()
        val url = args.getString(ARG_URL).orEmpty()
        val title = args.getString(ARG_TITLE).orEmpty()
        val channelName = args.getString(ARG_CHANNEL_NAME).orEmpty()
        val channelUrl = args.getString(ARG_CHANNEL_URL).orEmpty()
        val videoId = YoutubeUrlHelper.extractVideoId(url)

        binding.tvCardTitle.text = title.ifBlank { getString(R.string.default_video_title) }
        binding.tvCardChannel.isVisible = channelName.isNotBlank()
        binding.tvCardChannel.text = channelName

        if (videoId != null) {
            binding.ivCardThumb.load(YoutubeUrlHelper.buildThumbnailUrl(videoId)) {
                crossfade(true)
                placeholder(R.drawable.bg_thumbnail_placeholder)
                error(R.drawable.bg_thumbnail_placeholder)
            }
        } else {
            binding.ivCardThumb.setImageResource(R.drawable.bg_thumbnail_placeholder)
        }

        val repo = (requireActivity().application as? TubeLiteApp)?.repository
        if (repo != null && url.isNotBlank()) {
            viewLifecycleOwner.lifecycleScope.launch {
                val saved = runCatching { repo.isWatchLater(url) }.getOrDefault(false)
                if (isAdded && _binding != null) {
                    binding.tvCardWatchLaterTitle.setText(
                        if (saved) R.string.card_menu_watch_later_remove
                        else R.string.card_menu_watch_later_add
                    )
                }
            }
        }

        binding.rowCardDownload.setOnClickListener {
            host?.onCardDownloadRequested(url, title, channelName)
            dismissAllowingStateLoss()
        }

        binding.rowCardPlay.setOnClickListener {
            host?.onCardPlayRequested(url)
            dismissAllowingStateLoss()
        }

        binding.rowCardWatchLater.setOnClickListener {
            host?.onCardWatchLaterRequested(url, title, channelName)
            dismissAllowingStateLoss()
        }

        binding.rowCardShare.setOnClickListener {
            host?.onCardShareRequested(url, title)
            dismissAllowingStateLoss()
        }

        binding.rowCardNotInterested.setOnClickListener {
            host?.onCardNotInterestedRequested(url, title, channelName, channelUrl)
            dismissAllowingStateLoss()
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "CardActionBottomSheet"
        private const val ARG_URL = "arg_url"
        private const val ARG_TITLE = "arg_title"
        private const val ARG_CHANNEL_NAME = "arg_channel_name"
        private const val ARG_CHANNEL_URL = "arg_channel_url"

        fun newInstance(
            url: String,
            title: String,
            channelName: String,
            channelUrl: String
        ): CardActionBottomSheet {
            return CardActionBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_URL, url)
                    putString(ARG_TITLE, title)
                    putString(ARG_CHANNEL_NAME, channelName)
                    putString(ARG_CHANNEL_URL, channelUrl)
                }
            }
        }
    }
}
