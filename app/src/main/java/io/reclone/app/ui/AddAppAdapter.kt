package io.reclone.app.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import io.reclone.app.data.HostAppInfo
import io.reclone.app.databinding.ItemHostAppBinding

/** Host app picker list; selection is returned to MainActivity for installation. */
class AddAppAdapter(
    private val onSelect: (HostAppInfo) -> Unit
) : RecyclerView.Adapter<AddAppAdapter.HostViewHolder>() {

    private val items = mutableListOf<HostAppInfo>()

    fun submit(list: List<HostAppInfo>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HostViewHolder {
        val binding = ItemHostAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return HostViewHolder(binding)
    }

    override fun onBindViewHolder(holder: HostViewHolder, position: Int) = holder.bind(items[position])

    override fun getItemCount(): Int = items.size

    inner class HostViewHolder(private val binding: ItemHostAppBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(app: HostAppInfo) {
            binding.hostIcon.setImageDrawable(app.icon)
            binding.hostLabel.text = app.label
            binding.hostPackage.text = app.packageName
            binding.root.setOnClickListener { onSelect(app) }
        }
    }
}
