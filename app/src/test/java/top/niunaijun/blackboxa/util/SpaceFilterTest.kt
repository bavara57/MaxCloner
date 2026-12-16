package top.niunaijun.blackboxa.util

import org.junit.Assert.assertEquals
import org.junit.Test
import top.niunaijun.blackboxa.bean.SpaceInfo

class SpaceFilterTest {
    private fun space(id: Int, name: String, group: String = "", apps: List<String> = emptyList(), pkgs: List<String> = apps) =
        SpaceInfo(id, name, group, apps, pkgs, 0, 0, 0)

    private val list = listOf(
        space(0, "Main", "", listOf("Facebook"), listOf("com.facebook.katana")),
        space(1, "Work", "Team B", listOf("TikTok"), listOf("com.zhiliaoapp.musically")),
        space(2, "Alt", "Team A", listOf("Facebook", "TikTok")),
        space(5, "Spare", "")
    )

    @Test fun emptyQueryKeepsEverything() = assertEquals(4, SpaceFilter.filter(list, "  ").size)

    @Test fun matchesNameGroupAppAndPackage() {
        assertEquals(listOf(1), SpaceFilter.filter(list, "work").map { it.id })
        assertEquals(listOf(2), SpaceFilter.filter(list, "team a").map { it.id })
        assertEquals(listOf(0, 2), SpaceFilter.filter(list, "FACEBOOK").map { it.id })
        assertEquals(listOf(1), SpaceFilter.filter(list, "zhiliaoapp").map { it.id })
    }

    @Test fun groupedOrdersNamedGroupsFirstThenUngrouped() {
        val g = SpaceFilter.grouped(list)
        assertEquals(listOf("Team A", "Team B", ""), g.map { it.first })
        assertEquals(listOf(0, 5), g.last().second.map { it.id })
    }

    @Test fun nextIdNeverReusesGapsAndStartsAtZero() {
        assertEquals(0, SpaceFilter.nextSpaceId(emptyList()))
        assertEquals(1, SpaceFilter.nextSpaceId(listOf(0)))
        assertEquals(6, SpaceFilter.nextSpaceId(listOf(0, 1, 5)))
    }

    @Test fun formatBytes() {
        assertEquals("512 B", SpaceFilter.formatBytes(512))
        assertEquals("1.0 KB", SpaceFilter.formatBytes(1024))
        assertEquals("1.5 MB", SpaceFilter.formatBytes(1_572_864))
        assertEquals("2.0 GB", SpaceFilter.formatBytes(2L * 1024 * 1024 * 1024))
    }
}
