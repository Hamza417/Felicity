package app.simple.felicity.adapters.ui.lists

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.simple.felicity.R
import app.simple.felicity.databinding.AdapterMixesBlacklistItemBinding
import app.simple.felicity.databinding.HeaderMixesBlacklistBinding
import app.simple.felicity.decorations.overscroll.VerticalListViewHolder
import app.simple.felicity.decorations.utils.RecyclerViewUtils
import app.simple.felicity.viewmodels.panels.MixesBlacklistViewModel
import app.simple.felicity.viewmodels.panels.MixesBlacklistViewModel.MixesFolderRow

/**
 * Renders one level of the Mixes blacklist picker: a header row followed by the
 * selectable folders of the current level.
 *
 * The checkbox owns its own animation. Rebinding only writes the checked state when
 * it actually differs, so the tick animation started by the user's tap is not cut
 * short by the state update that follows.
 *
 * @author Hamza417
 */
class AdapterMixesBlacklist(
        private val onToggle: (MixesFolderRow) -> Boolean,
        private val onEnter: (MixesFolderRow) -> Unit,
        private val onClearAll: () -> Unit,
        private val onBack: () -> Unit
) : RecyclerView.Adapter<VerticalListViewHolder>() {

    private var state = MixesBlacklistViewModel.State()
    private var rows: List<MixesFolderRow> = emptyList()

    fun submit(state: MixesBlacklistViewModel.State) {
        this.state = state
        this.rows = state.rows
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VerticalListViewHolder {
        val inflater = LayoutInflater.from(parent.context)

        return when (viewType) {
            RecyclerViewUtils.TYPE_HEADER -> Header(
                    HeaderMixesBlacklistBinding.inflate(inflater, parent, false)
            )
            else -> Holder(
                    AdapterMixesBlacklistItemBinding.inflate(inflater, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: VerticalListViewHolder, position: Int) {
        when (holder) {
            is Header -> bindHeader(holder)
            is Holder -> bindRow(holder, rows[position - 1])
        }
    }

    private fun bindHeader(holder: Header) {
        val binding = holder.binding

        binding.title.text = if (state.isRoot) {
            holder.getString(R.string.mixes_blacklist)
        } else {
            state.folderName
        }

        binding.summary.text = if (state.isRoot) {
            holder.getString(R.string.mixes_blacklist_screen_summary)
        } else {
            state.folderPath
        }

        binding.back.visibility = if (state.isRoot) View.GONE else View.VISIBLE
        binding.clearAll.visibility = if (state.selectedCount > 0) View.VISIBLE else View.GONE
        binding.empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE

        binding.back.setOnClickListener { onBack() }
        binding.clearAll.setOnClickListener { onClearAll() }
    }

    private fun bindRow(holder: Holder, row: MixesFolderRow) {
        val binding = holder.binding

        binding.name.text = row.name
        binding.path.text = buildString {
            append(holder.getString(R.string.x_songs, row.songCount))
            if (row.documentId.isNotBlank()) {
                append("  ·  ")
                append(row.documentId)
            }
        }

        if (binding.checkbox.isChecked != row.isSelected) {
            binding.checkbox.setChecked(row.isSelected, false)
        }

        binding.checkbox.setOnCheckedChangeListener { checked ->
            if (!onToggle(row)) {
                // The folder is already covered by a selected parent, so the tap
                // cannot change the filter. Flip the box back without leaving the
                // UI out of sync with the stored blacklist.
                binding.checkbox.setChecked(!checked, true)
            }
        }

        binding.enter.visibility = if (row.hasChildren && !row.isSelected) {
            View.VISIBLE
        } else {
            View.GONE
        }

        binding.enter.setOnClickListener { onEnter(row) }
        binding.container.setOnClickListener { binding.checkbox.toggle(true) }
    }

    override fun getItemCount(): Int = rows.size + 1

    override fun getItemViewType(position: Int): Int {
        return if (position == 0) RecyclerViewUtils.TYPE_HEADER else RecyclerViewUtils.TYPE_ITEM
    }

    inner class Header(val binding: HeaderMixesBlacklistBinding) : VerticalListViewHolder(binding.root)

    inner class Holder(val binding: AdapterMixesBlacklistItemBinding) : VerticalListViewHolder(binding.root)
}
