package com.example.ui.search

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ItemSearchSuggestionBinding

data class SearchSuggestionItem(
    val query: String,
    val isHistory: Boolean
)

class SearchSuggestionAdapter(
    private val onSelect: (String) -> Unit,
    private val onRemoveHistory: (String) -> Unit,
    private val onInsertSuggestion: (String) -> Unit
) : ListAdapter<SearchSuggestionItem, SearchSuggestionAdapter.SuggestionViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SuggestionViewHolder {
        val binding = ItemSearchSuggestionBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return SuggestionViewHolder(binding)
    }

    override fun onBindViewHolder(holder: SuggestionViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class SuggestionViewHolder(
        private val binding: ItemSearchSuggestionBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SearchSuggestionItem) {
            val ctx = binding.root.context
            binding.tvSuggestionText.text = item.query

            if (item.isHistory) {
                binding.ivSuggestionIcon.setImageResource(R.drawable.ic_history)
                binding.btnSuggestionAction.setImageResource(R.drawable.ic_close)
                binding.btnSuggestionAction.contentDescription =
                    ctx.getString(R.string.cd_remove_search_history)
                binding.btnSuggestionAction.setOnClickListener { onRemoveHistory(item.query) }
            } else {
                binding.ivSuggestionIcon.setImageResource(R.drawable.ic_search)
                binding.btnSuggestionAction.setImageResource(R.drawable.ic_arrow_insert)
                binding.btnSuggestionAction.contentDescription =
                    ctx.getString(R.string.cd_insert_suggestion)
                binding.btnSuggestionAction.setOnClickListener { onInsertSuggestion(item.query) }
            }

            binding.root.setOnClickListener { onSelect(item.query) }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<SearchSuggestionItem>() {
        override fun areItemsTheSame(
            oldItem: SearchSuggestionItem,
            newItem: SearchSuggestionItem
        ): Boolean = oldItem.query.equals(newItem.query, ignoreCase = true) &&
            oldItem.isHistory == newItem.isHistory

        override fun areContentsTheSame(
            oldItem: SearchSuggestionItem,
            newItem: SearchSuggestionItem
        ): Boolean = oldItem == newItem
    }
}
