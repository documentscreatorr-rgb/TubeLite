package com.example.ui.library

import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.example.R
import com.example.data.local.VideoEntity
import com.example.data.repository.LibraryTab
import com.example.databinding.ItemVideoEntryBinding
import com.example.download.VideoDownloadManager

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

            if (tab == LibraryTab.DOWNLOADS) {
                bindDownloadState(item, relTime)
            } else {
                binding.downloadProgressBar.visibility = View.GONE
                binding.tvSavedTime.setTextColor(ContextCompat.getColor(ctx, R.color.yt_text_secondary))
                binding.tvSavedTime.text = when {
                    isIncomplete -> {
                        val resumeLabel = ctx.getString(
                            R.string.history_resume_label,
                            formatDuration(item.lastPositionSec)
                        )
                        if (relTime.isNotBlank()) "$relTime • $resumeLabel" else resumeLabel
                    }
                    else -> relTime
                }
            }

            binding.ivThumbnail.load(item.thumbnailUrl) {
                crossfade(true)
                placeholder(R.drawable.bg_thumbnail_placeholder)
                error(R.drawable.bg_thumbnail_placeholder)
            }

            binding.root.setOnClickListener { onItemClick(item) }
            binding.btnMore.setOnClickListener { view -> onMoreClick(view, item) }
        }

        private fun bindDownloadState(item: VideoEntity, relTime: String) {
            val ctx = binding.root.context
            val quality = item.downloadQuality.ifBlank { "HD" }
            when (item.downloadStatus) {
                VideoEntity.DOWNLOAD_STATUS_QUEUED -> {
                    binding.downloadProgressBar.visibility = View.VISIBLE
                    binding.downloadProgressBar.isIndeterminate = true
                    binding.tvSavedTime.setTextColor(ContextCompat.getColor(ctx, R.color.opt_blue_fg))
                    binding.tvSavedTime.text = ctx.getString(R.string.download_status_queued, quality)
                }
                VideoEntity.DOWNLOAD_STATUS_DOWNLOADING -> {
                    binding.downloadProgressBar.visibility = View.VISIBLE
                    val indeterminate = item.downloadProgress <= 0 && item.totalBytes <= 0L
                    binding.downloadProgressBar.isIndeterminate = indeterminate
                    if (!indeterminate) {
                        binding.downloadProgressBar.progress = item.downloadProgress.coerceIn(0, 100)
                    }
                    binding.tvSavedTime.setTextColor(ContextCompat.getColor(ctx, R.color.opt_blue_fg))
                    binding.tvSavedTime.text = if (item.totalBytes > 0L) {
                        ctx.getString(
                            R.string.download_status_downloading_size,
                            item.downloadProgress,
                            VideoDownloadManager.formatBytes(item.downloadedBytes),
                            VideoDownloadManager.formatBytes(item.totalBytes)
                        )
                    } else {
                        ctx.getString(R.string.download_status_downloading_pct, item.downloadProgress)
                    }
                }
                VideoEntity.DOWNLOAD_STATUS_MUXING -> {
                    binding.downloadProgressBar.visibility = View.VISIBLE
                    binding.downloadProgressBar.isIndeterminate = false
                    binding.downloadProgressBar.progress = 99
                    binding.tvSavedTime.setTextColor(ContextCompat.getColor(ctx, R.color.opt_blue_fg))
                    binding.tvSavedTime.text = ctx.getString(R.string.download_status_downloading_pct, 99)
                }
                VideoEntity.DOWNLOAD_STATUS_PAUSED -> {
                    binding.downloadProgressBar.visibility = View.VISIBLE
                    binding.downloadProgressBar.isIndeterminate = false
                    binding.downloadProgressBar.progress = item.downloadProgress.coerceIn(0, 100)
                    binding.tvSavedTime.setTextColor(ContextCompat.getColor(ctx, R.color.yt_text_secondary))
                    binding.tvSavedTime.text = ctx.getString(R.string.download_status_paused, item.downloadProgress)
                }
                VideoEntity.DOWNLOAD_STATUS_FAILED -> {
                    binding.downloadProgressBar.visibility = View.GONE
                    binding.tvSavedTime.setTextColor(ContextCompat.getColor(ctx, R.color.yt_red))
                    val err = item.downloadError.trim()
                    binding.tvSavedTime.text = if (err.isNotBlank()) {
                        ctx.getString(R.string.download_status_failed_reason, err.take(36))
                    } else {
                        ctx.getString(R.string.download_status_failed)
                    }
                }
                VideoEntity.DOWNLOAD_STATUS_COMPLETED -> {
                    binding.downloadProgressBar.visibility = View.GONE
                    binding.tvSavedTime.setTextColor(ContextCompat.getColor(ctx, R.color.opt_blue_fg))
                    val sizeText = if (item.totalBytes > 0L) {
                        VideoDownloadManager.formatBytes(item.totalBytes)
                    } else ""
                    val readyLabel = if (sizeText.isNotBlank()) {
                        ctx.getString(R.string.download_status_ready, sizeText, quality)
                    } else {
                        ctx.getString(R.string.download_status_ready_nosize, quality)
                    }
                    binding.tvSavedTime.text = if (item.hasIncompleteProgress()) {
                        "$readyLabel • ${ctx.getString(R.string.history_resume_label, formatDuration(item.lastPositionSec))}"
                    } else {
                        readyLabel
                    }
                }
                else -> {
                    binding.downloadProgressBar.visibility = View.GONE
                    binding.tvSavedTime.setTextColor(ContextCompat.getColor(ctx, R.color.yt_text_secondary))
                    val badge = ctx.getString(R.string.download_quality_badge, quality)
                    binding.tvSavedTime.text = if (relTime.isNotBlank()) "$relTime • $badge" else badge
                }
            }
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
