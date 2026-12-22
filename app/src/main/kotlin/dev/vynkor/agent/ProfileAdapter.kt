package dev.vynkor.agent

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.databinding.ItemProfileBinding

/**
 * R-16/R-31: DiffUtil-driven host profiles list with ViewBinding. The active
 * badge is part of the payload so switching profiles rebinds only two rows.
 */
class ProfileAdapter(
    private val onSelect: (HostProfile) -> Unit,
    private val onEdit: (HostProfile) -> Unit,
    private val onDelete: (HostProfile) -> Unit,
) : ListAdapter<ProfileAdapter.Row, ProfileAdapter.Holder>(DIFF) {

    data class Row(val profile: HostProfile, val active: Boolean)

    fun submit(list: List<HostProfile>, activeId: String?) {
        submitList(list.map { Row(it, it.id == activeId) })
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemProfileBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        holder.bind(row.profile, row.active)
    }

    inner class Holder(private val binding: ItemProfileBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(profile: HostProfile, isActive: Boolean) {
            binding.profileName.text =
                profile.name.ifBlank { binding.root.context.getString(R.string.unnamed_profile) }
            binding.profileHost.text = address(profile)
            binding.profileIcon.setImageResource(if (profile.cloud) R.drawable.ic_spark else R.drawable.ic_hosts)
            binding.profileActive.visibility = if (isActive) View.VISIBLE else View.GONE
            binding.profileMore.setOnClickListener { anchor ->
                PopupMenu(anchor.context, anchor).apply {
                    menu.add(0, 1, 0, R.string.edit_profile)
                    menu.add(0, 2, 1, R.string.delete_profile)
                    setOnMenuItemClickListener {
                        if (it.itemId == 1) onEdit(profile) else onDelete(profile)
                        true
                    }
                }.show()
            }
            // it comes with the account and leaves with it
            binding.profileMore.visibility = if (profile.cloud) View.GONE else View.VISIBLE
            itemView.setOnClickListener { onSelect(profile) }
        }

        /** How the phone reaches it; the full URL is on the edit screen. */
        private fun address(profile: HostProfile): String {
            if (profile.cloud) return binding.root.context.getString(R.string.cloud_ai_status)
            if (profile.hostUrl.startsWith("wss://relay.vynkor.win/r/")) {
                return if (profile.certPem.isNotBlank()) binding.root.context.getString(R.string.private_relay)
                else "relay.vynkor.win"
            }
            return profile.hostUrl.substringAfter("://").substringBefore('/')
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row) =
                oldItem.profile.id == newItem.profile.id

            override fun areContentsTheSame(oldItem: Row, newItem: Row) =
                oldItem == newItem
        }
    }
}
