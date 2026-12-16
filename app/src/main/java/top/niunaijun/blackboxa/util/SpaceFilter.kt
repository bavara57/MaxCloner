package top.niunaijun.blackboxa.util

import top.niunaijun.blackboxa.bean.SpaceInfo
import java.util.Locale

/** Pure helpers (no Android dependencies) for listing, searching and grouping spaces. */
object SpaceFilter {

    /** Case-insensitive match on space name, group name, app label or package name. */
    fun filter(spaces: List<SpaceInfo>, query: String): List<SpaceInfo> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return spaces
        return spaces.filter { s ->
            s.name.lowercase(Locale.ROOT).contains(q) ||
                s.group.lowercase(Locale.ROOT).contains(q) ||
                s.appNames.any { it.lowercase(Locale.ROOT).contains(q) } ||
                s.packages.any { it.lowercase(Locale.ROOT).contains(q) }
        }
    }

    /**
     * Groups spaces by their group name. Named groups come first in alphabetical order,
     * ungrouped spaces (blank group name) last. Inside a group spaces are ordered by id.
     */
    fun grouped(spaces: List<SpaceInfo>): List<Pair<String, List<SpaceInfo>>> {
        val byGroup = spaces.groupBy { it.group.trim() }
        val named = byGroup.keys.filter { it.isNotEmpty() }
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
        val result = ArrayList<Pair<String, List<SpaceInfo>>>()
        for (g in named) result.add(g to byGroup.getValue(g).sortedBy { it.id })
        byGroup[""]?.let { result.add("" to it.sortedBy { s -> s.id }) }
        return result
    }

    /** The id for a newly created space: one above the highest existing id (never reuses a gap). */
    fun nextSpaceId(existingIds: Collection<Int>): Int =
        if (existingIds.isEmpty()) 0 else existingIds.max() + 1

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var i = -1
        while (value >= 1024 && i < units.size - 1) {
            value /= 1024
            i++
        }
        return String.format(Locale.US, "%.1f %s", value, units[i])
    }
}
