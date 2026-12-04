package io.reclone.app.ui

import android.content.pm.PackageManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.content.res.AppCompatResources
import androidx.recyclerview.widget.RecyclerView
import io.reclone.app.R
import io.reclone.app.databinding.ItemAppBinding
import io.reclone.engine.api.VirtualAppInfo

/** Displays virtual apps; all actions are delegated back to the fragment. */
class AppsAdapter(
    private val onClick: (VirtualAppInfo) -> Unit,
    private val onLongClick: (VirtualAppInfo, View) -> Unit
) : RecyclerView.Adapter<AppsAdapter.AppViewHolder>() {

    private val items = mutableListOf<VirtualAppInfo>()

    fun submit(list: List<VirtualAppInfo>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val binding = ItemAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return AppViewHolder(binding)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class AppViewHolder(private val binding: ItemAppBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(app: VirtualAppInfo) {
            binding.appLabel.text = app.label
            binding.appPackage.text = app.packageName
            val hostIcon = try {
                binding.appIcon.context.packageManager.getApplicationIcon(app.packageName)
            } catch (error: PackageManager.NameNotFoundException) {
                null
            }
            binding.appIcon.setImageDrawable(
                hostIcon ?: AppCompatResources.getDrawable(binding.appIcon.context, R.drawable.ic_apps)
            )
            binding.root.setOnClickListener { onClick(app) }
            binding.root.setOnLongClickListener { view ->
                onLongClick(app, view)
                true
            }
        }
    }
}
