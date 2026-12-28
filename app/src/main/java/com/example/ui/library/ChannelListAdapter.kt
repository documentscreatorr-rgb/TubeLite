package com.example.ui.library

import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.example.R
import com.example.data.local.ChannelEntity
import com.example.databinding.ItemChannelEntryBinding

class ChannelListAdapter(
    private val onChannelClick: (ChannelEntity) -> Unit,
    private val onUnsubscribeClick: (ChannelEntity) -> Unit
) : ListAdapter<ChannelEntity, ChannelListAdapter.ChannelViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelViewHolder {
        val binding = ItemChannelEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ChannelViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ChannelViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ChannelViewHolder(
        private val binding: ItemChannelEntryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ChannelEntity) {
            val ctx = binding.root.context
            binding.tvChannelTitle.text = item.channelName
            binding.tvChannelInitial.text = item.channelName
                .trim()
                .firstOrNull()
                ?.uppercaseChar()
                ?.toString()
                .orEmpty()
                .ifBlank { "Y" }

            val relTime = if (item.subscribedAt > 0L) {
                DateUtils.getRelativeTimeSpanString(
                    item.subscribedAt,
                    System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS
                ).toString()
            } else {
                ""
            }
            binding.tvChannelMeta.text = if (relTime.isNotBlank()) {
                ctx.getString(R.string.subscription_meta_time, relTime)
            } else {
                ctx.getString(R.string.subscription_meta_local)
            }

            if (item.avatarUrl.isNotBlank()) {
                binding.ivChannelAvatar.isVisible = true
                binding.ivChannelAvatar.load(item.avatarUrl) {
                    crossfade(true)
                    listener(
                        onError = { _, _ -> binding.ivChannelAvatar.isVisible = false }
                    )
                }
            } else {
                binding.ivChannelAvatar.isVisible = false
            }

            binding.root.setOnClickListener { onChannelClick(item) }
            binding.btnUnsubscribe.setOnClickListener { onUnsubscribeClick(item) }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<ChannelEntity>() {
        override fun areItemsTheSame(oldItem: ChannelEntity, newItem: ChannelEntity): Boolean {
            return oldItem.channelKey == newItem.channelKey
        }

        override fun areContentsTheSame(oldItem: ChannelEntity, newItem: ChannelEntity): Boolean {
            return oldItem == newItem
        }
    }
}
