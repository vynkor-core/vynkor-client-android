package dev.vynkor.agent

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
            binding.profileHost.text = if (profile.hostUrl.startsWith("wss://relay.vynkor.win/r/")) {
                if (profile.certPem.isNotBlank()) binding.root.context.getString(R.string.private_relay)
                else "relay.vynkor.win"
            } else profile.hostUrl
            binding.profileActive.visibility = if (isActive) View.VISIBLE else View.GONE
            binding.profileEdit.setOnClickListener { onEdit(profile) }
            binding.profileDelete.setOnClickListener { onDelete(profile) }
            itemView.setOnClickListener { onSelect(profile) }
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
