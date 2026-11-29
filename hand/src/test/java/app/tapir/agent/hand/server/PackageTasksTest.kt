package app.tapir.agent.hand.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PackageTasksTest {
    private fun root(id: Int, vararg children: Pair<Int, String>, type: Int? = PackageTasks.ACTIVITY_TYPE_STANDARD) =
        PackageTasks.Root(id, children.map { it.first }.toIntArray(), children.map { it.second }, type)

    private val chrome = "com.android.chrome"

    @Test
    fun onlyTheLeafTasksOfExactlyThatPackage() {
        val roots = listOf(
            root(11, 11 to "$chrome/com.google.android.apps.chrome.Main"),
            root(12, 12 to "com.android.chromex/.Main"),
            root(13, 13 to "com.android.chrome.beta/.Main"),
            // Split screen: a root holding two apps; only Chrome's leaf goes, never the root.
            root(20, 21 to "com.example.maps/.Main", 22 to "$chrome/.Incognito"),
            root(30, 31 to "$chrome/.Second"),
        )
        assertEquals(listOf(11, 22, 31), PackageTasks.idsOf(roots, chrome))
    }

    @Test
    fun homeRecentsAndOtherSpecialTasksAreNeverTouched() {
        val home = root(1, 1 to "$chrome/.Launcher", type = 2)
        val recents = root(2, 2 to "$chrome/.Recents", type = 3)
        val unknownType = root(3, 3 to "$chrome/.Main", type = null)
        assertEquals(listOf(3), PackageTasks.idsOf(listOf(home, recents, unknownType), chrome))
    }

    @Test
    fun noTaskOfThePackageIsAnEmptyAnswer() {
        assertTrue(PackageTasks.idsOf(listOf(root(5, 5 to "com.example.maps/.Main")), chrome).isEmpty())
        assertTrue(PackageTasks.idsOf(emptyList(), chrome).isEmpty())
    }

    @Test
    fun tasksThatCannotBeToldApartRemoveNothing() {
        assertFailsWith<PackageTasks.Unreadable> {
            PackageTasks.idsOf(listOf(PackageTasks.Root(7, intArrayOf(7, 8), listOf("$chrome/.Main"), 1)), chrome)
        }
        assertFailsWith<PackageTasks.Unreadable> {
            PackageTasks.idsOf(listOf(PackageTasks.Root(7, null, listOf("$chrome/.Main"), 1)), chrome)
        }
        assertFailsWith<PackageTasks.Unreadable> {
            PackageTasks.idsOf(listOf(root(4, 4 to "com.example.maps/.Main"), PackageTasks.Root(7, intArrayOf(7), null, 1)), chrome)
        }
        assertFailsWith<IllegalArgumentException> { PackageTasks.idsOf(emptyList(), " ") }
    }
}
