package com.example.ui.subscriptions

import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.example.R
import com.example.databinding.ItemSubscriptionVideoBinding

class SubscriptionVideoAdapter(
    private val onVideoClick: (SubscriptionVideoItem) -> Unit,
    private val onChannelClick: (SubscriptionVideoItem) -> Unit,
    private val onMoreClick: (anchor: View, item: SubscriptionVideoItem) -> Unit
) : ListAdapter<SubscriptionVideoItem, SubscriptionVideoAdapter.VideoViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoViewHolder {
        val binding = ItemSubscriptionVideoBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VideoViewHolder(binding)
    }

    override fun onBindViewHolder(holder: VideoViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class VideoViewHolder(
        private val binding: ItemSubscriptionVideoBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SubscriptionVideoItem) {
            val ctx = binding.root.context
            binding.tvFeedVideoTitle.text = item.title
            binding.tvShortsBadge.isVisible = item.isShort

            val relTime = if (item.publishedAtMillis > 0L) {
                DateUtils.getRelativeTimeSpanString(
                    item.publishedAtMillis,
                    System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS
                ).toString()
            } else {
                ""
            }
            binding.tvFeedVideoMeta.text = when {
                item.channelName.isNotBlank() && relTime.isNotBlank() ->
                    ctx.getString(R.string.subs_meta_pair, item.channelName, relTime)
                item.channelName.isNotBlank() -> item.channelName
                else -> relTime
            }

            binding.ivVideoThumbnail.load(item.thumbnailUrl) {
                crossfade(true)
                placeholder(R.drawable.bg_thumbnail_placeholder)
                error(R.drawable.bg_thumbnail_placeholder)
            }

            binding.tvSmallAvatarInitial.text = item.channelName
                .trim()
                .firstOrNull()
                ?.uppercaseChar()
                ?.toString()
                .orEmpty()
                .ifBlank { "Y" }

            if (item.channelAvatarUrl.isNotBlank()) {
                binding.ivSmallChannelAvatar.isVisible = true
                binding.ivSmallChannelAvatar.load(item.channelAvatarUrl) {
                    crossfade(true)
                    listener(
                        onError = { _, _ -> binding.ivSmallChannelAvatar.isVisible = false }
                    )
                }
            } else {
                binding.ivSmallChannelAvatar.isVisible = false
            }

            binding.root.setOnClickListener { onVideoClick(item) }
            binding.avatarContainer.setOnClickListener { onChannelClick(item) }
            binding.btnFeedMore.setOnClickListener { anchor -> onMoreClick(anchor, item) }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<SubscriptionVideoItem>() {
        override fun areItemsTheSame(
            oldItem: SubscriptionVideoItem,
            newItem: SubscriptionVideoItem
        ): Boolean = oldItem.videoId == newItem.videoId

        override fun areContentsTheSame(
            oldItem: SubscriptionVideoItem,
            newItem: SubscriptionVideoItem
        ): Boolean = oldItem == newItem
    }
}
