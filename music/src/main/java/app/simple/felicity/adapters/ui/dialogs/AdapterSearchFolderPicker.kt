package app.simple.felicity.adapters.ui.dialogs

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import app.simple.felicity.R
import app.simple.felicity.databinding.AdapterSearchFolderPickerBinding
import app.simple.felicity.decorations.overscroll.VerticalListViewHolder
import app.simple.felicity.viewmodels.panels.SearchFolderPickerViewModel.FolderRow

/**
 * Renders one directory level in [app.simple.felicity.dialogs.search.SearchFolderPickerDialog].
 *
 * Uses [DiffUtil] and avoids overwriting [CheckBox] state when it already matches
 * [FolderRow.isSelected] so the checkbox tick animation runs smoothly on tap.
 *
 * @author Hamza417
 */
class AdapterSearchFolderPicker(
        private val onToggle: (FolderRow) -> Unit,
        private val onEnter: (FolderRow) -> Unit
) : RecyclerView.Adapter<AdapterSearchFolderPicker.Holder>() {

    private var rows: List<FolderRow> = emptyList()

    fun submit(newRows: List<FolderRow>) {
        val oldRows = rows
        val diffResult = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldRows.size
            override fun getNewListSize(): Int = newRows.size

            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                return oldRows[oldItemPosition].path == newRows[newItemPosition].path
            }

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                return oldRows[oldItemPosition] == newRows[newItemPosition]
            }
        })

        rows = newRows
        diffResult.dispatchUpdatesTo(this)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val inflater = LayoutInflater.from(parent.context)
        return Holder(AdapterSearchFolderPickerBinding.inflate(inflater, parent, false))
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = rows[position]
        val binding = holder.binding
        val resources = holder.itemView.resources

        val displayedCount = if (row.isRecursive) row.songCount else row.directSongCount
        binding.name.text = row.name
        binding.path.text = buildString {
            append(resources.getQuantityString(R.plurals.number_of_songs, displayedCount, displayedCount))
            if (!row.isRecursive && row.songCount > row.directSongCount) {
                append(" (")
                append(holder.itemView.context.getString(R.string.x_total_songs, row.songCount))
                append(")")
            }

            if (row.readablePath.isNotBlank()) {
                append("  ·  ")
                append(row.readablePath)
            }
        }

        binding.checkbox.setOnCheckedChangeListener(null)
        if (binding.checkbox.isChecked != row.isSelected) {
            binding.checkbox.setChecked(row.isSelected, false)
        }
        binding.checkbox.setOnCheckedChangeListener { _ ->
            onToggle(row)
        }

        binding.enter.visibility = if (row.hasChildren) View.VISIBLE else View.GONE
        binding.enter.setOnClickListener { onEnter(row) }
        binding.container.setOnClickListener { binding.checkbox.toggle(true) }
    }

    override fun getItemCount(): Int = rows.size

    inner class Holder(val binding: AdapterSearchFolderPickerBinding) :
            VerticalListViewHolder(binding.root)
}
