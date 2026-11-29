package app.tapir.agent.legal

/**
 * The open-source list the build writes into the app's assets (oss/components.tsv, see the
 * OssLicences task in app/build.gradle.kts): every Maven component that ships, its licence and
 * the notice files its AAR carries. Pure.
 */
object OssLicences {
    const val LIST_ASSET = "oss/components.tsv"

    data class Component(
        val group: String,
        val name: String,
        val version: String,
        /** A licence id with its text at [licenceAsset]; null: no reviewed rule (debug builds only). */
        val licence: String?,
        /** Asset paths of notice files bundled with this component (LICENSE, THIRD_PARTY_NOTICE.txt ...). */
        val notices: List<String>,
    ) {
        val coordinate: String get() = "$group:$name"
    }

    /** One notice file to show: the component it came with and the file's own name. */
    data class Notice(val component: Component, val asset: String) {
        val fileName: String get() = asset.substringAfterLast('/')
    }

    /** One licence and the components under it. */
    data class LicenceGroup(val licence: String, val components: List<Component>)

    /** Lines that are not "group:name:version<TAB>licence<TAB>notices" are skipped. */
    fun parse(tsv: String): List<Component> = tsv.lineSequence().mapNotNull { line ->
        val cols = line.split('\t')
        if (cols.size < 2) return@mapNotNull null
        val parts = cols[0].split(':')
        if (parts.size != 3 || parts.any { it.isBlank() }) return@mapNotNull null
        Component(
            group = parts[0],
            name = parts[1],
            version = parts[2],
            licence = cols[1].trim().takeIf { it.isNotEmpty() && it != "?" },
            notices = cols.getOrNull(2).orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
        )
    }.sortedWith(compareBy({ it.group }, { it.name })).toList()

    /** Licences by how many components use them (most first); unreviewed components are not in any. */
    fun licences(components: List<Component>): List<LicenceGroup> = components
        .filter { it.licence != null }
        .groupBy { it.licence!! }
        .map { (id, list) -> LicenceGroup(id, list) }
        .sortedWith(compareByDescending<LicenceGroup> { it.components.size }.thenBy { it.licence })

    fun notices(components: List<Component>): List<Notice> = components.flatMap { c -> c.notices.map { Notice(c, it) } }

    fun licenceAsset(id: String): String = "oss/licences/$id.txt"

    /** A licence id as people read it. */
    fun licenceName(id: String): String = NAMES[id] ?: id

    private val NAMES = mapOf("Apache-2.0" to "Apache License 2.0")
}
