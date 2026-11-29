package app.tapir.agent.lab.llm

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import app.tapir.agent.llm.core.EngineState
import app.tapir.agent.llm.core.InstallState
import app.tapir.agent.llm.core.ModelCapabilities
import app.tapir.agent.llm.core.ModelEntry
import app.tapir.agent.llm.core.ReasoningCapability
import app.tapir.agent.llm.core.ReasoningSupport
import app.tapir.agent.llm.core.SourceKind
import app.tapir.agent.llm.core.StoreSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lab UI (plain Views, no design): model list with size/state/verification/advice, adding models
 * (built-in, repository, URL, file), download/cancel/delete, load, a prompt with separate thought
 * and answer panes, timing and a memory readout. Every button is a LabController command; nothing
 * on this screen touches the network unless its button says so.
 */
class LabActivity : Activity() {
    private val scope = MainScope()

    private lateinit var modelList: LinearLayout
    private lateinit var listingBox: LinearLayout
    private lateinit var reasoningBox: LinearLayout
    private lateinit var imageLabel: TextView
    private lateinit var budgetBox: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LabController.init(this)
        val llm = LabController.llmOf(this)

        val banner = TextView(this).apply {
            text = "TAPIR LLM LAB - local model test host. The network is used only by the buttons marked (network)."
            setTypeface(typeface, Typeface.BOLD)
            setBackgroundColor(Color.rgb(255, 214, 0))
            setTextColor(Color.BLACK)
            setPadding(16, 12, 16, 12)
        }
        val status = small()
        val memory = small()
        modelList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listingBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        reasoningBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        imageLabel = small()
        budgetBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val repoInput = input("owner/name or https://huggingface.co/…")
        val urlInput = input("https://… direct link to a .litertlm file")
        val prompt = input("Prompt").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
        }
        val metered = CheckBox(this).apply {
            text = "Allow downloads on metered networks (mobile data)"
            isChecked = LabController.allowMetered
            setOnCheckedChangeListener { _, c -> LabController.allowMetered = c }
        }
        val vision = CheckBox(this).apply { text = "Enable vision when loading" }
        val loadInfo = small()
        val turn = small()
        val thoughtPane = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.DKGRAY)
            setBackgroundColor(Color.rgb(236, 236, 240))
            setPadding(12, 8, 12, 8)
            setTextIsSelectable(true)
        }
        val answerPane = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.BLACK)
            setPadding(12, 8, 12, 8)
            setTextIsSelectable(true)
        }
        val result = small().apply { maxLines = 8 }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 8, 16, 32)
            addView(status)
            addView(memory)
            addView(header("Models"))
            addView(modelList)
            addView(header("Add a model"))
            addView(row(LabController.builtIns.map { b -> button("Add ${b.name}") { cmd("builtin ${b.id}") } }))
            addView(repoInput)
            addView(row(listOf(button("List repository (network)") { cmd("repo ${repoInput.text}") })))
            addView(listingBox)
            addView(urlInput)
            addView(row(listOf(
                button("Add URL (network for Hugging Face links)") { cmd("url ${urlInput.text}") },
                button("Pick a file…") { pick(REQ_MODEL, "*/*") },
            )))
            addView(metered)
            addView(header("Engine"))
            addView(vision)
            addView(row(listOf(
                button("Load (auto)") { cmd("load auto" + if (vision.isChecked) " vision images=2" else "") },
                button("Load GPU") { cmd("load gpu" + if (vision.isChecked) " vision images=2" else "") },
                button("Load CPU") { cmd("load cpu" + if (vision.isChecked) " vision images=2" else "") },
                button("Release") { cmd("release") },
            )))
            addView(loadInfo)
            addView(header("Prompt"))
            addView(reasoningBox)
            addView(prompt)
            addView(row(listOf(
                button("Send") { cmd("ask " + prompt.text) },
                button("Stop") { cmd("stop") },
                button("Image…") { pick(REQ_IMAGE, "image/*") },
                button("No image") { cmd("clearimage") },
            )))
            addView(imageLabel)
            addView(budgetBox)
            addView(turn)
            addView(header("Thought"))
            addView(thoughtPane, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(header("Answer"))
            addView(answerPane, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(header("Last command"))
            addView(result)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(banner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(ScrollView(this@LabActivity).apply { addView(content) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })

        scope.launch {
            combine(llm.engineState, llm.transfers, llm.models) { e, t, m ->
                "engine: ${LabController.engineLine(e)}\ntransfer: ${LabController.transferLine(t)}\nactive: ${m.activeId ?: "none"}"
            }.collect { status.text = it }
        }
        // Entries change state through the catalog; byte progress is on the status line (it ticks every MiB).
        scope.launch { llm.models.collect { renderModels(it) } }
        scope.launch { LabController.listing.collect { renderListing() } }
        scope.launch {
            combine(llm.engineState.map { (it as? EngineState.Ready)?.model?.capabilities?.reasoning }.distinctUntilChanged(), LabController.reasoning, LabController.useSession) { cap, _, _ -> cap }
                .collect { renderReasoning(it) }
        }
        scope.launch { LabController.loadInfo.collect { loadInfo.text = it } }
        scope.launch { LabController.turn.collect { turn.text = it } }
        scope.launch { LabController.thought.collect { thoughtPane.text = it.ifEmpty { "(no thought)" } } }
        scope.launch { LabController.answer.collect { answerPane.text = it } }
        scope.launch { LabController.lastResult.collect { result.text = it } }
        scope.launch {
            combine(LabController.images, LabController.resize) { list, r ->
                (if (list.isEmpty()) "no image attached" else "${list.size} image(s), sent in this order: " +
                    list.withIndex().joinToString("  ") { (i, a) -> "${i + 1}=${a.label} (${LabController.size(a.bytes.size.toLong())})" }) +
                    (r?.let { "\nresize: longer edge <= $it px" } ?: "")
            }.collect { imageLabel.text = it }
        }
        scope.launch {
            combine(llm.engineState.map { (it as? EngineState.Ready)?.model?.capabilities }.distinctUntilChanged(), LabController.imageBudget) { caps, b -> caps to b }
                .collect { (caps, b) -> renderBudget(caps, b) }
        }
        scope.launch {
            while (isActive) {
                memory.text = runCatching { LabController.memLine() + "\nstorage: " + LabController.storageLine() }.getOrDefault("")
                delay(2_000)
            }
        }
        askNotificationPermission()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------------------ sections

    private fun renderModels(snap: StoreSnapshot) {
        modelList.removeAllViews()
        if (snap.entries.isEmpty()) { modelList.addView(small().apply { text = "No models yet. Add one below." }); return }
        val llm = LabController.llmOf(this)
        for (e in snap.entries) {
            val active = e.id == snap.activeId
            modelList.addView(TextView(this).apply {
                text = "${if (active) "● " else ""}${e.name}  [${e.id}]\n${LabController.entryLine(e, llm.advice(e))}" +
                    if (e.userSupplied) "\nWARNING: user-supplied source (${e.source.kind}); it cannot be verified as genuine." else ""
                textSize = 12f
                setPadding(0, 12, 0, 0)
            })
            val buttons = ArrayList<Button>()
            when (e.state) {
                InstallState.NOT_DOWNLOADED, InstallState.PARTIAL, InstallState.FAILED ->
                    if (e.source.kind != SourceKind.LOCAL_FILE) buttons += button(if (e.state == InstallState.PARTIAL) "Resume (network)" else "Download (network)") { cmd("download ${e.id}") }
                InstallState.DOWNLOADING, InstallState.VERIFYING, InstallState.IMPORTING -> buttons += button("Cancel") { cmd("cancel") }
                InstallState.INSTALLED -> {
                    if (!active) buttons += button("Set active") { cmd("active ${e.id}") }
                }
            }
            buttons += button("Delete") { confirmDelete(e) }
            modelList.addView(row(buttons))
        }
    }

    private fun renderListing() {
        listingBox.removeAllViews()
        val l = LabController.listing.value ?: return
        listingBox.addView(small().apply {
            text = "${l.repo} @ ${l.commit.take(12)}: ${l.files.size} supported file(s), ${l.ignoredFiles} other(s) not offered" +
                if (l.gated) "\nGATED repository: needs accepting terms / a token, which this build does not support." else ""
        })
        l.files.forEachIndexed { i, f ->
            listingBox.addView(button("Add ${f.path} (${LabController.size(f.sizeBytes)}, ${f.hint}${if (f.sha256 == null) ", no Hub checksum" else ""})") { cmd("addrepo $i") })
        }
    }

    /** Offers exactly the controls the loaded template defines; nothing otherwise. */
    private fun renderReasoning(cap: ReasoningCapability?) {
        reasoningBox.removeAllViews()
        reasoningBox.addView(CheckBox(this).apply {
            text = "Cached prefix session (fixed system prompt; each turn starts from the cached prefix)"
            isChecked = LabController.useSession.value
            setOnCheckedChangeListener { _, c -> LabController.setUseSession(c) }
        })
        if (cap == null) { reasoningBox.addView(small().apply { text = "Reasoning controls appear after loading a model." }); return }
        val choice = LabController.reasoning.value
        when (cap.support) {
            ReasoningSupport.NONE -> reasoningBox.addView(small().apply { text = "This model's template has no reasoning controls." })
            ReasoningSupport.ALWAYS_ON -> reasoningBox.addView(small().apply { text = "This model always reasons first (its template has no switch)." })
            ReasoningSupport.SWITCHABLE -> if (cap.switchable) {
                reasoningBox.addView(CheckBox(this).apply {
                    text = "Thinking (template variable ${cap.switchVariable})"
                    isChecked = choice.enabled ?: (cap.switchDefault == true)
                    setOnCheckedChangeListener { _, c -> LabController.setReasoning(LabController.reasoning.value.copy(enabled = c)) }
                })
            }
        }
        val level = cap.level
        if (level != null && cap.levelOffered) {
            reasoningBox.addView(small().apply { text = "Reasoning level (template variable ${level.variable}):" })
            val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
            val options = listOf<String?>(null) + level.values
            options.forEach { v ->
                group.addView(RadioButton(this).apply {
                    id = View.generateViewId()
                    text = v ?: "default${level.default?.let { " ($it)" } ?: ""}"
                    isChecked = choice.level == v
                    setOnClickListener { LabController.setReasoning(LabController.reasoning.value.copy(level = v)) }
                })
            }
            reasoningBox.addView(group)
        }
    }

    /** Image-token budget per image: only the values the loaded model offers. */
    private fun renderBudget(caps: ModelCapabilities?, chosen: Int?) {
        budgetBox.removeAllViews()
        if (caps == null || !caps.vision || caps.imageTokenBudgets.size < 2) return
        budgetBox.addView(small().apply { text = "Image tokens per image (larger images are scaled down to fit):" })
        val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        (listOf<Int?>(null) + caps.imageTokenBudgets).forEach { v ->
            group.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = v?.toString() ?: "load's (${caps.imageTokenBudget})"
                isChecked = chosen == v
                setOnClickListener { LabController.setImageBudget(v) }
            })
        }
        budgetBox.addView(group)
    }

    private fun confirmDelete(e: ModelEntry) {
        AlertDialog.Builder(this)
            .setTitle("Delete ${e.name}?")
            .setMessage("Removes the model file, any partial download and its engine cache (${LabController.size(e.sizeBytes)}). This cannot be undone.")
            .setPositiveButton("Delete") { _, _ -> cmd("delete ${e.id}") }
            .setNegativeButton("Keep", null)
            .show()
    }

    // --------------------------------------------------------------------------- pickers

    private fun pick(request: Int, type: String) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type)
        @Suppress("DEPRECATION")
        startActivityForResult(i, request)
    }

    @Deprecated("Activity result API of the platform Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            REQ_MODEL -> LabController.import(this, uri)
            REQ_IMAGE -> scope.launch { LabController.setImage(readImage(uri)) }
        }
    }

    private suspend fun readImage(uri: Uri): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_IMAGE_BYTES) return@use null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }.getOrNull()
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }
    }

    // ---------------------------------------------------------------------------- helpers

    private fun cmd(c: String) { scope.launch { LabController.run(this@LabActivity, c) } }

    private fun small() = TextView(this).apply { textSize = 12f }

    private fun header(t: String) = TextView(this).apply {
        text = t
        textSize = 15f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, 24, 0, 4)
    }

    private fun input(hint: String) = EditText(this).apply {
        this.hint = hint
        textSize = 14f
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        isSingleLine = false
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 12f
        setOnClickListener { onClick() }
    }

    private fun row(buttons: List<Button>) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        buttons.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
    }

    companion object {
        private const val REQ_MODEL = 1
        private const val REQ_IMAGE = 2
        private const val REQ_NOTIFY = 3
        private const val MAX_IMAGE_BYTES = 20 * 1024 * 1024
    }
}
