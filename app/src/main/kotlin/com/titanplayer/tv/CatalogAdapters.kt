package com.titanplayer.tv

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import com.titanplayer.R
import com.titanplayer.core.Channel
import com.titanplayer.core.EpisodeItem
import com.titanplayer.core.SeriesItem
import com.titanplayer.core.VodItem
import com.titanplayer.data.TitanDatabase

enum class Browse { Live, Movies, Series, Episodes }

class GroupAdapter(
    context: Context,
    private val groupsProvider: () -> List<TitanDatabase.GroupCount>
) : BaseAdapter() {
    private val inflater: LayoutInflater = LayoutInflater.from(context)

    override fun getCount(): Int = groupsProvider().size
    override fun getItem(position: Int): TitanDatabase.GroupCount = groupsProvider()[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view: View
        val holder: GroupHolder
        if (convertView == null) {
            view = inflater.inflate(R.layout.row_group, parent, false)
            holder = GroupHolder(view.findViewById(R.id.groupName), view.findViewById(R.id.groupCount))
            view.tag = holder
        } else {
            view = convertView
            holder = view.tag as GroupHolder
        }
        val entry = groupsProvider()[position]
        holder.name.text = entry.name
        holder.name.setTextColor(
            if (entry.name == TitanDatabase.GROUP_FAVORITES) 0xFFE6A65C.toInt() else 0xFFF8F4EC.toInt()
        )
        holder.count.text = entry.count.toString()
        return view
    }

    private class GroupHolder(val name: TextView, val count: TextView)
}

class ItemAdapter(
    context: Context,
    private val browseProvider: () -> Browse,
    private val channelsProvider: () -> List<Channel>,
    private val moviesProvider: () -> List<VodItem>,
    private val seriesProvider: () -> List<SeriesItem>,
    private val episodesProvider: () -> List<Pair<Int, EpisodeItem>>,
    private val isFavorite: (String?) -> Boolean
) : BaseAdapter() {
    private val inflater: LayoutInflater = LayoutInflater.from(context)

    override fun getCount(): Int = when (browseProvider()) {
        Browse.Live -> channelsProvider().size
        Browse.Movies -> moviesProvider().size
        Browse.Series -> seriesProvider().size
        Browse.Episodes -> episodesProvider().size
    }

    override fun getItem(position: Int): Any = position
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view: View
        val holder: ItemHolder
        if (convertView == null) {
            view = inflater.inflate(R.layout.row_channel, parent, false)
            holder = ItemHolder(
                view.findViewById(R.id.rowNumber),
                view.findViewById(R.id.rowTitle),
                view.findViewById(R.id.rowSubtitle),
                view.findViewById(R.id.rowBadge)
            )
            view.tag = holder
        } else {
            view = convertView
            holder = view.tag as ItemHolder
        }
        when (browseProvider()) {
            Browse.Live -> {
                val ch = channelsProvider()[position]
                holder.number.visibility = View.VISIBLE
                holder.number.text = if (ch.number > 0) ch.number.toString() else "—"
                holder.title.text = ch.name.orEmpty().trim().ifEmpty { "Channel" }
                holder.subtitle.visibility = View.GONE
                holder.badge.text = if (isFavorite(ch.key)) "★" else ""
            }
            Browse.Movies -> {
                val movie = moviesProvider()[position]
                holder.number.visibility = View.GONE
                holder.title.text = movie.label()
                val meta = movie.rating?.takeIf { it.isNotBlank() }?.let { "★ $it" }.orEmpty()
                holder.subtitle.visibility = if (meta.isNotEmpty()) View.VISIBLE else View.GONE
                holder.subtitle.text = meta
                holder.badge.text = ""
            }
            Browse.Series -> {
                val item = seriesProvider()[position]
                holder.number.visibility = View.GONE
                holder.title.text = item.label()
                holder.subtitle.visibility = View.GONE
                holder.badge.text = "›"
            }
            Browse.Episodes -> {
                val (season, ep) = episodesProvider()[position]
                holder.number.visibility = View.VISIBLE
                holder.number.text = "S${season}E${ep.number}"
                holder.title.text = ep.title.orEmpty().trim().ifEmpty { "Episode ${ep.number}" }
                holder.subtitle.visibility = View.GONE
                holder.badge.text = ""
            }
        }
        return view
    }

    private class ItemHolder(
        val number: TextView,
        val title: TextView,
        val subtitle: TextView,
        val badge: TextView
    )
}
