package id.rmdroid.app.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import id.rmdroid.app.R
import id.rmdroid.app.data.ActionLogEntry
import id.rmdroid.app.databinding.ItemActionLogBinding

class ActionLogAdapter : ListAdapter<ActionLogEntry, ActionLogAdapter.ViewHolder>(DIFF) {

    class ViewHolder(val binding: ItemActionLogBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemActionLogBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = getItem(position)
        val ctx = holder.binding.root.context
        holder.binding.txtLogAction.text = "${item.formattedTime()}  ${item.action}"
        holder.binding.txtLogOutcome.text = item.outcome

        val colorRes = when (item.outcome) {
            "APPROVED", "AUTO_OK", "ENABLED" -> R.color.success_green
            "DENIED", "BLOCKED", "ACTIVATED", "ERROR" -> R.color.danger_red
            else -> R.color.warning_amber
        }
        holder.binding.txtLogOutcome.setTextColor(ContextCompat.getColor(ctx, colorRes))
        holder.binding.txtLogMeta.text = item.detail.ifBlank { "id=${item.id.take(8)}" }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<ActionLogEntry>() {
            override fun areItemsTheSame(oldItem: ActionLogEntry, newItem: ActionLogEntry): Boolean =
                oldItem.id == newItem.id && oldItem.timestampMs == newItem.timestampMs

            override fun areContentsTheSame(oldItem: ActionLogEntry, newItem: ActionLogEntry): Boolean =
                oldItem == newItem
        }
    }
}
