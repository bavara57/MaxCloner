package top.niunaijun.blackboxa.view.space

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import top.niunaijun.blackboxa.R
import top.niunaijun.blackboxa.bean.SpaceInfo
import top.niunaijun.blackboxa.util.SpaceFilter

sealed class SpaceRow {
    data class Header(val title: String) : SpaceRow()
    data class Item(val space: SpaceInfo) : SpaceRow()
}

class SpaceAdapter(
    private val onOpen: (SpaceInfo) -> Unit,
    private val onMore: (View, SpaceInfo) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var rows: List<SpaceRow> = emptyList()

    fun submit(newRows: List<SpaceRow>) {
        rows = newRows
        notifyDataSetChanged()
    }

    override fun getItemCount() = rows.size

    override fun getItemViewType(position: Int) = if (rows[position] is SpaceRow.Header) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 0) {
            HeaderHolder(inflater.inflate(R.layout.item_space_header, parent, false))
        } else {
            ItemHolder(inflater.inflate(R.layout.item_space, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is SpaceRow.Header -> (holder as HeaderHolder).title.text = row.title
            is SpaceRow.Item -> (holder as ItemHolder).bind(row.space)
        }
    }

    private class HeaderHolder(v: View) : RecyclerView.ViewHolder(v) {
        val title: TextView = v.findViewById(R.id.tvGroup)
    }

    private inner class ItemHolder(v: View) : RecyclerView.ViewHolder(v) {
        private val name: TextView = v.findViewById(R.id.tvName)
        private val detail: TextView = v.findViewById(R.id.tvDetail)
        private val apps: TextView = v.findViewById(R.id.tvApps)
        private val more: View = v.findViewById(R.id.btnMore)

        fun bind(s: SpaceInfo) {
            val ctx = itemView.context
            name.text = s.name
            detail.text = ctx.getString(
                R.string.space_detail,
                s.appCount,
                SpaceFilter.formatBytes(s.storageBytes),
                s.runningProcesses,
                SpaceFilter.formatBytes(s.ramKb * 1024)
            )
            apps.text = s.appNames.joinToString(", ")
            apps.visibility = if (s.appNames.isEmpty()) View.GONE else View.VISIBLE
            itemView.setOnClickListener { onOpen(s) }
            more.setOnClickListener { onMore(it, s) }
        }
    }
}
