package com.example.ui.subscriptions

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.R
import com.example.TubeLiteApp
import com.example.databinding.DialogManageSubscriptionsBinding
import com.example.ui.library.ChannelListAdapter
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

class ManageSubscriptionsBottomSheet : BottomSheetDialogFragment() {

    interface Host {
        fun onManageChannelOpened(channelUrl: String)
    }

    private var _binding: DialogManageSubscriptionsBinding? = null
    private val binding get() = _binding!!

    private lateinit var channelAdapter: ChannelListAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogManageSubscriptionsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val repository = (requireActivity().application as TubeLiteApp).repository

        channelAdapter = ChannelListAdapter(
            onChannelClick = { channel ->
                dismissAllowingStateLoss()
                (parentFragment as? Host)?.onManageChannelOpened(channel.channelUrl)
            },
            onUnsubscribeClick = { channel ->
                viewLifecycleOwner.lifecycleScope.launch {
                    repository.unsubscribeChannel(channel.channelKey)
                    if (_binding != null) {
                        Snackbar.make(
                            binding.root,
                            getString(R.string.msg_unsubscribed_channel, channel.channelName),
                            Snackbar.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        )

        binding.rvManageChannels.layoutManager = LinearLayoutManager(requireContext())
        binding.rvManageChannels.adapter = channelAdapter
        binding.btnCloseManage.setOnClickListener { dismissAllowingStateLoss() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.subscriptionsFlow.collect { channels ->
                    binding.tvManageSubtitle.text = getString(R.string.subs_manage_subtitle, channels.size)
                    binding.rvManageChannels.isVisible = channels.isNotEmpty()
                    binding.tvManageEmpty.isVisible = channels.isEmpty()
                    channelAdapter.submitList(channels)
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "manage_subscriptions_sheet"
    }
}
