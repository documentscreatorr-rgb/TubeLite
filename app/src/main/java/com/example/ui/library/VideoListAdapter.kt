package com.example.ui.library

import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.example.R
import com.example.data.local.VideoEntity
import com.example.data.repository.LibraryTab
import com.example.databinding.ItemVideoEntryBinding

class VideoListAdapter(
    private val onItemClick: (VideoEntity) -> Unit,
    private val onMoreClick: (anchor: View, item: VideoEntity) -> Unit
) : ListAdapter<VideoEntity, VideoListAdapter.VideoViewHolder>(DiffCallback) {

    var activeTab: LibraryTab = LibraryTab.HISTORY
        set(value) {
            if (field != value) {
                field = value
                notifyItemRangeChanged(0, itemCount)
            }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoViewHolder {
        val binding = ItemVideoEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VideoViewHolder(binding)
    }

    override fun onBindViewHolder(holder: VideoViewHolder, position: Int) {
        holder.bind(getItem(position), activeTab)
    }

    inner class VideoViewHolder(
        private val binding: ItemVideoEntryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: VideoEntity, tab: LibraryTab) {
            val ctx = binding.root.context
            binding.tvVideoTitle.text = item.title.ifBlank {
                ctx.getString(R.string.default_video_title)
            }
            binding.tvChannelName.text = item.channelName.ifBlank {
                ctx.getString(R.string.default_channel_name)
            }

            val timestamp = when (tab) {
                LibraryTab.HISTORY -> item.lastWatchedAt
                LibraryTab.WATCH_LATER -> item.watchLaterAt
                LibraryTab.BOOKMARKS -> item.bookmarkedAt
                LibraryTab.DOWNLOADS -> item.downloadAt
            }
            val relTime = if (timestamp > 0L) {
                DateUtils.getRelativeTimeSpanString(
                    timestamp,
                    System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS
                ).toString()
            } else {
                ""
            }
            val isIncomplete = item.hasIncompleteProgress()
            binding.thumbnailProgressBar.visibility =
                if (isIncomplete && item.durationSec > 0) View.VISIBLE else View.GONE
            if (isIncomplete && item.durationSec > 0) {
                binding.thumbnailProgressBar.progress = item.progressPercent()
            }
            binding.tvSavedTime.text = when {
                tab == LibraryTab.DOWNLOADS && item.downloadQuality.isNotBlank() -> {
                    val qualityBadge = ctx.getString(R.string.download_quality_badge, item.downloadQuality)
                    if (relTime.isNotBlank()) "$relTime • $qualityBadge" else qualityBadge
                }
                isIncomplete -> {
                    val resumeLabel = ctx.getString(
                        R.string.history_resume_label,
                        formatDuration(item.lastPositionSec)
                    )
                    if (relTime.isNotBlank()) "$relTime • $resumeLabel" else resumeLabel
                }
                else -> relTime
            }

            binding.ivThumbnail.load(item.thumbnailUrl) {
                crossfade(true)
                placeholder(R.drawable.bg_thumbnail_placeholder)
                error(R.drawable.bg_thumbnail_placeholder)
            }

            binding.root.setOnClickListener { onItemClick(item) }
            binding.btnMore.setOnClickListener { view -> onMoreClick(view, item) }
        }

        private fun formatDuration(totalSeconds: Int): String {
            val s = totalSeconds.coerceAtLeast(0)
            val h = s / 3600
            val m = (s % 3600) / 60
            val sec = s % 60
            return if (h > 0) {
                String.format("%d:%02d:%02d", h, m, sec)
            } else {
                String.format("%d:%02d", m, sec)
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<VideoEntity>() {
        override fun areItemsTheSame(oldItem: VideoEntity, newItem: VideoEntity): Boolean {
            return oldItem.videoId == newItem.videoId
        }

        override fun areContentsTheSame(oldItem: VideoEntity, newItem: VideoEntity): Boolean {
            return oldItem == newItem
        }
    }
}
