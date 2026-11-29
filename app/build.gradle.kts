import java.net.URI
import java.net.URISyntaxException
import java.util.Properties
import java.util.zip.ZipFile
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing: read from the untracked keystore.properties next to settings.gradle.kts
// (see keystore.properties.example). Without that file the release build still configures and
// builds, unsigned; debug builds never use it.
val keystoreFile: File = rootProject.file("keystore.properties")
val keystore = Properties().apply {
    if (keystoreFile.isFile) keystoreFile.inputStream().use { load(it) }
}
val releaseSigningReady = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
    .all { !keystore.getProperty(it).isNullOrBlank() }

// The web addresses of the published terms of use and privacy policy (store/links.properties,
// the owner's file). They reach the app as BuildConfig fields; the app opens them in the browser
// (https only, see app.tapir.agent.legal.LegalLinks). An empty or missing value is fine for
// debug builds; release packaging stops (checkReleaseLegalLinks) until the required ones are set.
val linksFile: File = rootProject.file("store/links.properties")
val links = Properties().apply {
    if (linksFile.isFile) linksFile.inputStream().use { load(it) }
}
val linkKeys = listOf("privacy_policy_url_ko", "privacy_policy_url_en", "terms_url_ko", "terms_url_en")
val requiredLinkKeys = listOf("privacy_policy_url_ko", "terms_url_ko")
fun linkValue(key: String): String = links.getProperty(key).orEmpty().trim()
fun javaString(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "app.tapir.agent"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.tapir.agent"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        for (key in linkKeys) buildConfigField("String", key.uppercase(), javaString(linkValue(key)))
    }

    signingConfigs {
        if (releaseSigningReady) {
            create("release") {
                // A relative storeFile is taken from the project root (where keystore.properties is).
                storeFile = rootProject.file(keystore.getProperty("storeFile"))
                storePassword = keystore.getProperty("storePassword")
                keyAlias = keystore.getProperty("keyAlias")
                keyPassword = keystore.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // Not validated against the native LiteRT-LM library and the hand's app_process entry
            // point yet; keep R8 off for the first test track.
            isMinifyEnabled = false
            if (releaseSigningReady) signingConfig = signingConfigs.getByName("release")
            // Play build: phones are arm64. liblitertlm_jni.so (~25 MB per ABI) also ships for
            // x86_64, which only emulators and the debug build need.
            ndk { abiFilters += "arm64-v8a" }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        // The legal addresses (above), versionName and versionCode for Settings > About.
        buildConfig = true
    }

    testOptions {
        // android.util.Log and friends return defaults in JVM tests instead of throwing.
        unitTests.isReturnDefaultValues = true
    }
}

// ---- Legal: release guard for the addresses ---------------------------------------------------

/** Stops release packaging while a required address is empty, or any address is not https. */
abstract class CheckLegalLinks : DefaultTask() {
    @get:Input abstract val values: MapProperty<String, String>
    @get:Input abstract val required: ListProperty<String>
    @get:Input abstract val source: Property<String>

    @TaskAction
    fun check() {
        val problems = values.get().toSortedMap().mapNotNull { (key, value) ->
            when {
                value.isEmpty() && key in required.get() -> "$key is empty"
                value.isNotEmpty() && !isHttps(value) -> "$key is not an https:// address"
                else -> null
            }
        }
        if (problems.isNotEmpty()) {
            throw GradleException(
                "Release build stopped: ${source.get()}: ${problems.joinToString("; ")}. " +
                    "Settings > About and the first-run notice open these addresses; " +
                    "${required.get().joinToString(" and ")} must be https:// addresses.",
            )
        }
    }

    private fun isHttps(value: String): Boolean = try {
        val uri = URI(value)
        uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty()
    } catch (e: URISyntaxException) {
        false
    }
}

val checkReleaseLegalLinks = tasks.register<CheckLegalLinks>("checkReleaseLegalLinks") {
    description = "Fails while store/links.properties lacks the addresses a release needs."
    values.set(linkKeys.associateWith(::linkValue))
    required.set(requiredLinkKeys)
    source.set(if (linksFile.isFile) "store/links.properties" else "store/links.properties (missing)")
}

// Release packaging only (APK and bundle): debug builds and unit tests never run it.
tasks.configureEach {
    if (name == "packageRelease" || name == "packageReleaseBundle") dependsOn(checkReleaseLegalLinks)
}

// ---- Legal: open-source licences ----------------------------------------------------------------

/**
 * Writes the open-source list for one variant into a generated assets directory (oss/):
 *  - components.tsv: one line per Maven component that ships (the variant's runtime classpath,
 *    every component with a jar or aar): "group:name:version<TAB>licence id or ?<TAB>notices",
 *    the licence from [rules], the notices being the asset paths of the files below;
 *  - notices/<group>/<name>/<file>: LICENSE / NOTICE / THIRD_PARTY_NOTICE... files an AAR carries
 *    at its root, copied verbatim (AGP does not package them otherwise);
 *  - licences/<id>.txt: the full text of each licence used.
 * [strict] (release): a component without a rule stops the build.
 */
abstract class OssLicences : DefaultTask() {
    /** "group:name:version<TAB>absolute path of its jar or aar". */
    @get:Input abstract val artifacts: ListProperty<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) abstract val artifactFiles: ConfigurableFileCollection
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val rules: RegularFileProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val licenceTexts: DirectoryProperty
    @get:Input abstract val strict: Property<Boolean>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun write() {
        val rules = rules.get().asFile.readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
            .map { line -> line.split(Regex("\\s+")).let { it[0] to it[1] } }
        val out = outputDir.get().asFile.resolve("oss")
        out.deleteRecursively()
        out.mkdirs()
        val byComponent = artifacts.get().map { it.substringBefore('\t') to File(it.substringAfter('\t')) }
            .groupBy({ it.first }, { it.second })
            .toSortedMap()
        val unknown = mutableListOf<String>()
        val used = sortedSetOf<String>()
        val lines = byComponent.map { (coordinate, files) ->
            val (group, name) = coordinate.split(':')
            val licence = rules.firstOrNull { (pattern, _) -> matches(pattern, group, name) }?.second
            if (licence == null) unknown += coordinate else used += licence
            val notices = files.filter { it.name.endsWith(".aar") }.flatMap { copyNotices(it, group, name, out) }
            listOf(coordinate, licence ?: "?", notices.joinToString(",")).joinToString("\t")
        }
        out.resolve("components.tsv").writeText(lines.joinToString("\n", postfix = "\n"))
        val texts = out.resolve("licences").apply { mkdirs() }
        for (id in used) {
            val text = licenceTexts.get().asFile.resolve("$id.txt")
            if (!text.isFile) throw GradleException("oss/licences/$id.txt is missing: every licence in oss/licence-rules.txt needs its full text.")
            text.copyTo(texts.resolve("$id.txt"))
        }
        if (unknown.isNotEmpty()) {
            val message = "No licence rule for ${unknown.joinToString()}: check each POM / AAR and add it to app/oss/licence-rules.txt."
            if (strict.get()) throw GradleException("Release build stopped: $message") else logger.warn("w: $message")
        }
    }

    private fun matches(pattern: String, group: String, name: String): Boolean = when {
        pattern.endsWith(".*") -> group.startsWith(pattern.dropLast(1))
        ':' in pattern -> pattern == "$group:$name"
        else -> pattern == group
    }

    /** The notice files at the root of [aar], copied; their asset paths. */
    private fun copyNotices(aar: File, group: String, name: String, out: File): List<String> = ZipFile(aar).use { zip ->
        zip.entries().toList()
            .filter { !it.isDirectory && '/' !in it.name && NOTICE.matches(it.name) }
            .sortedBy { it.name }
            .map { entry ->
                val path = "notices/$group/$name/${entry.name}"
                val target = out.resolve(path)
                target.parentFile.mkdirs()
                zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
                "oss/$path"
            }
    }

    private companion object {
        val NOTICE = Regex("(?i)(licen[cs]e|notice|third_party_notices?|copying)([._-].*)?")
    }
}

androidComponents {
    onVariants { variant ->
        val shipped = variant.runtimeConfiguration.incoming.artifactView {
            lenient(true)
            componentFilter { it is ModuleComponentIdentifier }
        }.artifacts
        val task = tasks.register<OssLicences>("generate${variant.name.replaceFirstChar { it.uppercase() }}OssLicences") {
            artifacts.set(
                shipped.resolvedArtifacts.map { set ->
                    set.mapNotNull { a ->
                        val id = a.id.componentIdentifier as? ModuleComponentIdentifier ?: return@mapNotNull null
                        "${id.group}:${id.module}:${id.version}\t${a.file.absolutePath}"
                    }
                },
            )
            artifactFiles.from(shipped.artifactFiles)
            rules.set(layout.projectDirectory.file("oss/licence-rules.txt"))
            licenceTexts.set(layout.projectDirectory.dir("oss/licences"))
            strict.set(variant.buildType == "release")
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, OssLicences::outputDir)
    }
}

dependencies {
    implementation(project(":adb"))
    implementation(project(":hand"))
    implementation(project(":direct"))
    // The brain: the step loop (:pilot), the external API clients (:cloud), the on-device model (:llm).
    // kotlinx-coroutines resolves to one version for all of them (the highest any of them asks
    // for, aligned across artifacts by the coroutines BOM); nothing is added here for that.
    implementation(project(":pilot"))
    implementation(project(":cloud"))
    implementation(project(":llm"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
