package com.example.ui.subscriptions

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.example.R
import com.example.data.local.ChannelEntity
import com.example.databinding.ItemSubscriptionAvatarBinding

class ChannelAvatarAdapter(
    private val onChannelClick: (ChannelEntity) -> Unit
) : ListAdapter<ChannelEntity, ChannelAvatarAdapter.AvatarViewHolder>(DiffCallback) {

    var selectedChannelKey: String? = null
        set(value) {
            if (field != value) {
                field = value
                notifyItemRangeChanged(0, itemCount)
            }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AvatarViewHolder {
        val binding = ItemSubscriptionAvatarBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return AvatarViewHolder(binding)
    }

    override fun onBindViewHolder(holder: AvatarViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class AvatarViewHolder(
        private val binding: ItemSubscriptionAvatarBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(channel: ChannelEntity) {
            val ctx = binding.root.context
            val isSelected = channel.channelKey == selectedChannelKey

            binding.viewSelectedRing.isVisible = isSelected
            binding.tvChannelName.text = channel.channelName
            binding.tvChannelName.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isSelected) R.color.yt_text_primary else R.color.yt_text_secondary
                )
            )
            binding.tvChannelName.setTypeface(
                null,
                if (isSelected) Typeface.BOLD else Typeface.NORMAL
            )

            binding.tvAvatarInitial.text = channel.channelName
                .trim()
                .firstOrNull()
                ?.uppercaseChar()
                ?.toString()
                .orEmpty()
                .ifBlank { "Y" }

            if (channel.avatarUrl.isNotBlank()) {
                binding.ivChannelAvatar.isVisible = true
                binding.ivChannelAvatar.load(channel.avatarUrl) {
                    crossfade(true)
                    listener(
                        onError = { _, _ -> binding.ivChannelAvatar.isVisible = false }
                    )
                }
            } else {
                binding.ivChannelAvatar.isVisible = false
            }

            binding.root.contentDescription = channel.channelName
            binding.root.setOnClickListener { onChannelClick(channel) }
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
