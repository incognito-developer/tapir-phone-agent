package app.tapir.agent.llm.core

/**
 * Derives a model's reasoning controls from its Jinja chat template: the template decides what the
 * app offers. A boolean switch variable (enable_thinking-style) gives on/off; an effort / level /
 * budget variable gives exactly the values the template itself names; a template with neither
 * gives nothing. Nothing is invented and nothing is emulated.
 *
 * Detection is deliberately conservative. A variable counts only when
 *  - its name is a known reasoning name (lists below),
 *  - the template treats it as caller-supplied (checks `is defined`, and never assigns it except
 *    as a default inside its own `if not … is defined` guard),
 *  - and the template has reasoning markers at all (a known thought tag pair, a reasoning
 *    channel declared by the model file, or a known thinking control token).
 * Anything else (unknown names, mixed types, free-form values) yields no option. When unsure,
 * the result is "no reasoning options".
 *
 * This is a static reading of the template text (a small Jinja lexer, no evaluation): templates
 * are untrusted input and are never executed here.
 */
object TemplateInspector {
    const val MAX_TEMPLATE_CHARS = LiteRtLmContainer.MAX_TEMPLATE_CHARS

    val SWITCH_NAMES = listOf("enable_thinking", "thinking", "enable_reasoning", "reasoning", "think")
    val EFFORT_NAMES = listOf("reasoning_effort", "reasoning_level", "thinking_effort", "thinking_level", "effort")
    val BUDGET_NAMES = listOf("thinking_budget", "reasoning_budget", "thinking_token_budget", "max_thinking_tokens")

    /** Known inline thought delimiters: (text that reveals them in a template, open, close). */
    private data class KnownPair(val detectOpen: String, val detectClose: String, val open: String, val close: String)

    private val KNOWN_PAIRS = listOf(
        KnownPair("<seed:think>", "</seed:think>", "<seed:think>", "</seed:think>"),
        KnownPair("<|channel>", "<channel|>", "<|channel>thought", "<channel|>"), // Gemma 4, as text
        KnownPair("<think>", "</think>", "<think>", "</think>"),
        KnownPair("<thinking>", "</thinking>", "<thinking>", "</thinking>"),
        KnownPair("[THINK]", "[/THINK]", "[THINK]", "[/THINK]"),
    )

    /** Control tokens a template inserts to switch thinking on (Gemma 4: "<|think|>"). */
    private val CONTROL_TOKENS = listOf("<|think|>")

    /** A reasoning channel as declared by the model file (LlmMetadata.channels). */
    data class DeclaredChannel(val name: String, val reasoning: Boolean?)

    enum class VariableKind { BOOLEAN, STRING, INTEGER, UNCLEAR }

    /** What the template does with one known reasoning variable (for reports and tests). */
    data class VariableFinding(
        val name: String,
        /** Caller-supplied (defined-checked, not assigned outside its default guard). */
        val external: Boolean,
        val kind: VariableKind,
        /** Literals the template compares it with, plus its default. */
        val values: List<String>,
        val default: String?,
    )

    data class Inspection(val capability: ReasoningCapability, val variables: List<VariableFinding>)

    fun inspect(
        template: String?,
        source: CapabilitySource,
        channels: List<DeclaredChannel> = emptyList(),
    ): Inspection {
        val channel = channels.firstOrNull { it.reasoning == true } ?: channels.firstOrNull { it.name == "thought" && it.reasoning != false }
        if (template == null || template.length > MAX_TEMPLATE_CHARS) {
            // No template to read: the channel alone says how thoughts arrive, but no controls.
            val thoughts = channel?.let { ThoughtFormat.EngineChannel(it.name) } ?: ThoughtFormat.None
            return Inspection(ReasoningCapability(ReasoningSupport.NONE, thoughts = thoughts, source = if (template == null) CapabilitySource.NONE else source), emptyList())
        }
        val segs = try {
            Lexer(template).segments()
        } catch (e: LexError) {
            return Inspection(ReasoningCapability.NONE.copy(source = source), emptyList())
        }
        val plain = segs.joinToString("") { it.textForMarkers() }

        val pair = KNOWN_PAIRS.firstOrNull { it.detectOpen in plain && it.detectClose in plain }
        val control = CONTROL_TOKENS.any { it in plain }
        val thoughts: ThoughtFormat = when {
            channel != null -> ThoughtFormat.EngineChannel(channel.name)
            pair != null -> ThoughtFormat.Inline(pair.open, pair.close, StartsInside.NEVER)
            else -> ThoughtFormat.None
        }
        val findings = Analysis(segs).run()
        if (channel == null && pair == null && !control) {
            // No sign of reasoning in this template: no options, whatever variables it mentions.
            return Inspection(ReasoningCapability(ReasoningSupport.NONE, source = source), findings)
        }

        val switch = SWITCH_NAMES.asSequence()
            .mapNotNull { n -> findings.firstOrNull { it.name == n } }
            .firstOrNull { it.external && it.kind == VariableKind.BOOLEAN }
        val level = (EFFORT_NAMES + BUDGET_NAMES).asSequence()
            .mapNotNull { n -> findings.firstOrNull { it.name == n } }
            .firstOrNull { it.external }
            ?.let { levelOption(it) }

        val opens = (pair?.open ?: (thoughts as? ThoughtFormat.Inline)?.open)
        val starts = if (opens != null && thoughts is ThoughtFormat.Inline) startsInside(segs, opens, switch?.name) else StartsInside.NEVER
        val finalThoughts = if (thoughts is ThoughtFormat.Inline) thoughts.copy(startsInside = starts) else thoughts

        val support = when {
            switch != null -> ReasoningSupport.SWITCHABLE
            starts == StartsInside.ALWAYS -> ReasoningSupport.ALWAYS_ON
            else -> ReasoningSupport.NONE
        }
        val cap = ReasoningCapability(
            support = support,
            switchVariable = switch?.name,
            switchDefault = switch?.default?.toBooleanStrictOrNull(),
            level = level,
            thoughts = finalThoughts,
            source = source,
        )
        return Inspection(cap, findings)
    }

    private fun levelOption(f: VariableFinding): ReasoningLevelOption? = when (f.kind) {
        VariableKind.STRING -> ReasoningLevelOption(f.name, LevelKind.CHOICE, f.values, f.default)
            .let { if (it.values.size >= 2) it else it.copy(kind = LevelKind.FREE_TEXT) }
        VariableKind.INTEGER -> ReasoningLevelOption(f.name, LevelKind.INTEGER, f.values, f.default)
        VariableKind.UNCLEAR -> ReasoningLevelOption(f.name, LevelKind.FREE_TEXT, f.values, f.default)
        VariableKind.BOOLEAN -> null
    }

    /**
     * Whether the generation prompt (the `if add_generation_prompt` block) already outputs the
     * open tag, so the model's output starts inside the thought.
     */
    private fun startsInside(segs: List<Segment>, open: String, switchName: String?): StartsInside {
        var start = -1
        for (i in segs.indices.reversed()) {
            val s = segs[i]
            if (s is Segment.Tag && s.statement && s.tokens.firstOrNull()?.text == "if" &&
                s.tokens.any { it.kind == TokKind.IDENT && it.text == "add_generation_prompt" }
            ) { start = i; break }
        }
        if (start < 0) return StartsInside.NEVER
        var depth = 0
        var opensThought = false
        var mentionsSwitch = false
        for (i in start + 1 until segs.size) {
            val s = segs[i]
            if (s is Segment.Tag && s.statement) {
                when (s.tokens.firstOrNull()?.text) {
                    "if" -> depth++
                    "endif" -> { if (depth == 0) break; depth-- }
                }
                if (switchName != null && s.tokens.any { it.kind == TokKind.IDENT && it.text == switchName }) mentionsSwitch = true
            }
            val outputs: List<String> = when (s) {
                is Segment.Text -> listOf(s.text)
                is Segment.Tag -> if (s.statement) emptyList() else s.tokens.filter { it.kind == TokKind.STRING }.map { it.text }
            }
            if (outputs.any { endsWithOpen(it, open) }) opensThought = true
        }
        return when {
            !opensThought -> StartsInside.NEVER
            mentionsSwitch -> StartsInside.WHEN_ENABLED
            else -> StartsInside.ALWAYS
        }
    }

    private fun endsWithOpen(text: String, open: String): Boolean = text.trimEnd().endsWith(open)

    // ------------------------------------------------------------------------------- analysis

    private class Analysis(val segs: List<Segment>) {
        private val names = (SWITCH_NAMES + EFFORT_NAMES + BUDGET_NAMES).toSet()

        private class Acc {
            var definedCheck = false
            var assignedOutsideGuard = false
            var bool = false
            val strings = LinkedHashSet<String>()
            val ints = LinkedHashSet<Long>()
            var default: String? = null
            var defaultKind: VariableKind? = null
            var guardedTruthy = false
            var guardedFalsy = false
            var mentioned = false
            /** Compared with something that is not a literal: its values cannot be listed. */
            var opaqueCompare = false
        }

        fun run(): List<VariableFinding> {
            val acc = LinkedHashMap<String, Acc>()
            fun a(n: String) = acc.getOrPut(n) { Acc() }
            val ifStack = ArrayList<List<Tok>>()
            val intDicts = HashMap<String, List<Long>>()
            val loopKeys = HashMap<String, List<Long>>()

            for (s in segs) {
                if (s !is Segment.Tag) continue
                val t = s.tokens
                if (s.statement) {
                    when (t.firstOrNull()?.text) {
                        "if" -> ifStack += t
                        "endif" -> if (ifStack.isNotEmpty()) ifStack.removeAt(ifStack.lastIndex)
                        "set" -> {
                            // set NAME = …   (not `set ns.x = …`)
                            val name = t.getOrNull(1)
                            if (name != null && name.kind == TokKind.IDENT && t.getOrNull(2)?.text == "=") {
                                val dict = intDictLiteral(t, 3)
                                if (dict != null) intDicts[name.text] = dict
                                if (name.text in names) {
                                    val v = a(name.text)
                                    v.mentioned = true
                                    val guard = ifStack.lastOrNull()
                                    if (guard != null && isNotDefinedGuard(guard, name.text)) {
                                        // A default. Only a plain literal is understood; anything
                                        // else leaves the default unknown.
                                        val d = when (t.size) {
                                            4 -> literal(t[3])
                                            5 -> negativeInt(t, 3)?.let { VariableKind.INTEGER to it.toString() }
                                            else -> null
                                        }
                                        if (d != null) { v.default = d.second; v.defaultKind = d.first }
                                    } else {
                                        v.assignedOutsideGuard = true
                                    }
                                }
                            }
                        }
                        "for" -> {
                            // for k[, v] in D | dictsort / for k in D
                            val inIdx = t.indexOfFirst { it.text == "in" }
                            if (inIdx > 1) {
                                val dict = t.getOrNull(inIdx + 1)?.takeIf { it.kind == TokKind.IDENT }?.let { intDicts[it.text] }
                                if (dict != null) loopKeys[t[1].text] = dict
                            }
                        }
                    }
                }
                scanUses(t, acc, names, loopKeys)
            }
            return acc.filterValues { it.mentioned }.map { (n, v) -> finding(n, v) }
        }

        private fun finding(name: String, v: Acc): VariableFinding {
            val kinds = HashSet<VariableKind>()
            if (v.bool) kinds += VariableKind.BOOLEAN
            if (v.strings.isNotEmpty()) kinds += VariableKind.STRING
            if (v.ints.isNotEmpty()) kinds += VariableKind.INTEGER
            v.defaultKind?.let { kinds += it }
            // Truthiness alone (`if V`) says boolean only for switch names.
            if (kinds.isEmpty() && (v.guardedTruthy || v.guardedFalsy) && name in SWITCH_NAMES) kinds += VariableKind.BOOLEAN
            val kind = when {
                v.opaqueCompare -> VariableKind.UNCLEAR
                kinds.size == 1 -> kinds.first()
                else -> VariableKind.UNCLEAR
            }
            val default = v.default ?: when {
                kind != VariableKind.BOOLEAN -> null
                v.guardedTruthy && !v.guardedFalsy -> "false" // `V is defined and V`: unset = off
                v.guardedFalsy && !v.guardedTruthy -> "true"  // `V is defined and V is false`: unset = on
                else -> null
            }
            val values: List<String> = when (kind) {
                VariableKind.STRING -> (v.strings + listOfNotNull(v.default)).distinct()
                VariableKind.INTEGER -> (v.ints + listOfNotNull(v.default?.toLongOrNull())).distinct().sorted().map { it.toString() }
                VariableKind.BOOLEAN -> listOf("false", "true")
                VariableKind.UNCLEAR -> listOfNotNull(v.default)
            }
            return VariableFinding(name, v.definedCheck && !v.assignedOutsideGuard, kind, values, default)
        }

        private fun scanUses(t: List<Tok>, acc: MutableMap<String, Acc>, names: Set<String>, loopKeys: Map<String, List<Long>>) {
            for (i in t.indices) {
                val tok = t[i]
                if (tok.kind != TokKind.IDENT || tok.text !in names) continue
                val prev = t.getOrNull(i - 1)
                if (prev != null && (prev.text == "." || prev.text == "set" || prev.text == "for")) continue
                val next = t.getOrNull(i + 1)
                // keyword argument `name=value` inside a call (namespace(thinking=false))
                if (next?.text == "=" && prev != null && (prev.text == "(" || prev.text == ",")) continue
                if (prev?.text == "[") continue
                val v = acc.getOrPut(tok.text) { Acc() }
                v.mentioned = true
                val n1 = t.getOrNull(i + 1)?.text
                val n2 = t.getOrNull(i + 2)?.text
                val n3 = t.getOrNull(i + 3)?.text
                if (n1 == "is" && (n2 == "defined" || (n2 == "not" && n3 == "defined"))) {
                    v.definedCheck = true
                    // `V is defined and V …`
                    if (n2 == "defined" && t.getOrNull(i + 3)?.text == "and") {
                        val j = i + 4
                        val a0 = t.getOrNull(j)
                        val a1 = t.getOrNull(j + 1)
                        if (a0?.text == tok.text) {
                            val after1 = t.getOrNull(j + 1)?.text
                            val after2 = t.getOrNull(j + 2)?.text
                            when {
                                after1 == "is" && (after2 == "false" || after2 == "False") -> v.guardedFalsy = true
                                after1 == "is" && (after2 == "true" || after2 == "True") -> v.guardedTruthy = true
                                after1 == null || after1 in BOOL_FOLLOW -> v.guardedTruthy = true
                            }
                        } else if (a0?.text == "not" && a1?.text == tok.text) {
                            v.guardedFalsy = true
                        }
                    }
                    continue
                }
                // `V is true/false`
                if (n1 == "is" && (n2 == "false" || n2 == "true" || n2 == "False" || n2 == "True")) { v.bool = true; continue }
                if (n1 == "is" && n2 == "not" && (n3 == "false" || n3 == "true" || n3 == "False" || n3 == "True")) { v.bool = true; continue }
                // comparisons, either side
                if (n1 in CMP) {
                    if (!compareWith(t, i + 2, v, loopKeys)) v.opaqueCompare = true
                    continue
                }
                if (prev?.text in CMP) {
                    val litIdx = i - 2
                    compareLeft(t, litIdx, v)
                    continue
                }
                if (n1 == "in" && t.getOrNull(i + 2)?.text == "[") {
                    var j = i + 3
                    while (j < t.size && t[j].text != "]") {
                        literal(t[j])?.let { (k, value) -> if (k == VariableKind.STRING) v.strings += value else if (k == VariableKind.INTEGER) v.ints += value.toLong() }
                        j++
                    }
                    continue
                }
                // plain truthiness in a condition: `if V`, `not V`, `and V`, `or V`
                val inCondition = prev != null && prev.text in setOf("if", "elif", "not", "and", "or", "(")
                if (inCondition && (next == null || next.text in BOOL_FOLLOW) && tok.text in SWITCH_NAMES) v.bool = true
            }
        }

        /** `V op <literal | loopvar>` at [j]. */
        private fun compareWith(t: List<Tok>, j: Int, v: Acc, loopKeys: Map<String, List<Long>>): Boolean {
            val x = t.getOrNull(j) ?: return false
            literal(x)?.let { (k, value) -> add(v, k, value); return true }
            negativeInt(t, j)?.let { v.ints += it; return true }
            if (x.kind == TokKind.IDENT) loopKeys[x.text]?.let { keys -> v.ints += keys; return true }
            return false
        }

        /** `<literal> op V` with the literal ending at [j]. */
        private fun compareLeft(t: List<Tok>, j: Int, v: Acc) {
            val x = t.getOrNull(j) ?: return
            literal(x)?.let { (k, value) ->
                val neg = t.getOrNull(j - 1)?.text == "-" && k == VariableKind.INTEGER
                add(v, k, if (neg) "-$value" else value)
            }
        }

        private fun add(v: Acc, k: VariableKind, value: String) {
            when (k) {
                VariableKind.STRING -> v.strings += value
                VariableKind.INTEGER -> v.ints += value.toLong()
                VariableKind.BOOLEAN -> v.bool = true
                VariableKind.UNCLEAR -> Unit
            }
        }

        private fun isNotDefinedGuard(ifTokens: List<Tok>, name: String): Boolean {
            val x = ifTokens.map { it.text }
            return x == listOf("if", "not", name, "is", "defined") || x == listOf("if", name, "is", "not", "defined")
        }

        /** `{ 0: 0, 512: 128, … }` starting at [j]; null if not a dict with integer keys only. */
        private fun intDictLiteral(t: List<Tok>, j: Int): List<Long>? {
            if (t.getOrNull(j)?.text != "{") return null
            val keys = ArrayList<Long>()
            var i = j + 1
            while (i < t.size && t[i].text != "}") {
                val neg = t[i].text == "-"
                val k = t.getOrNull(if (neg) i + 1 else i) ?: return null
                if (k.kind != TokKind.NUMBER || k.text.contains('.')) return null
                keys += if (neg) -k.text.toLong() else k.text.toLong()
                i += if (neg) 2 else 1
                if (t.getOrNull(i)?.text != ":") return null
                i++
                // skip the value up to ',' or '}'
                while (i < t.size && t[i].text != "," && t[i].text != "}") i++
                if (t.getOrNull(i)?.text == ",") i++
            }
            return keys.takeIf { it.isNotEmpty() && t.getOrNull(i)?.text == "}" }
        }

        private fun negativeInt(t: List<Tok>, j: Int): Long? {
            if (t.getOrNull(j)?.text != "-") return null
            val n = t.getOrNull(j + 1) ?: return null
            if (n.kind != TokKind.NUMBER || n.text.contains('.')) return null
            return -n.text.toLong()
        }

        companion object {
            val CMP = setOf("==", "!=", "<=", ">=", "<", ">")
            val BOOL_FOLLOW = setOf("and", "or", ")", "%}", "else", "if")
        }
    }

    private fun literal(t: Tok): Pair<VariableKind, String>? = when {
        t.kind == TokKind.STRING -> VariableKind.STRING to t.text
        t.kind == TokKind.NUMBER && !t.text.contains('.') && t.text.length <= 12 -> VariableKind.INTEGER to t.text
        t.kind == TokKind.IDENT && (t.text == "true" || t.text == "True") -> VariableKind.BOOLEAN to "true"
        t.kind == TokKind.IDENT && (t.text == "false" || t.text == "False") -> VariableKind.BOOLEAN to "false"
        else -> null
    }

    // ---------------------------------------------------------------------------------- lexer

    private enum class TokKind { IDENT, STRING, NUMBER, OP }

    private class Tok(val kind: TokKind, val text: String) {
        override fun toString() = "$kind:$text"
    }

    private sealed interface Segment {
        fun textForMarkers(): String

        class Text(val text: String) : Segment {
            override fun textForMarkers() = text
        }

        /** [statement]: `{% … %}`; otherwise an output `{{ … }}`. */
        class Tag(val statement: Boolean, val tokens: List<Tok>) : Segment {
            override fun textForMarkers() = tokens.filter { it.kind == TokKind.STRING }.joinToString(" ") { it.text }
        }
    }

    private class LexError : Exception()

    private class Lexer(val s: String) {
        private var p = 0
        private val out = ArrayList<Segment>()

        fun segments(): List<Segment> {
            val text = StringBuilder()
            while (p < s.length) {
                if (s.startsWith("{#", p)) {
                    val e = s.indexOf("#}", p + 2)
                    if (e < 0) throw LexError()
                    p = e + 2
                    continue
                }
                if (s.startsWith("{%", p) || s.startsWith("{{", p)) {
                    if (text.isNotEmpty()) { out += Segment.Text(text.toString()); text.setLength(0) }
                    val statement = s[p + 1] == '%'
                    p += 2
                    if (p < s.length && (s[p] == '-' || s[p] == '+')) p++
                    val toks = tokens(if (statement) "%}" else "}}")
                    if (statement && toks.firstOrNull()?.text == "raw") {
                        val e = s.indexOf("endraw", p)
                        if (e < 0) throw LexError()
                        val close = s.indexOf("%}", e)
                        if (close < 0) throw LexError()
                        p = close + 2
                        continue
                    }
                    out += Segment.Tag(statement, toks)
                    if (out.size > MAX_SEGMENTS) throw LexError()
                    continue
                }
                text.append(s[p++])
            }
            if (text.isNotEmpty()) out += Segment.Text(text.toString())
            return out
        }

        private fun tokens(end: String): List<Tok> {
            val toks = ArrayList<Tok>()
            while (true) {
                if (p >= s.length) throw LexError()
                val c = s[p]
                if (c.isWhitespace()) { p++; continue }
                if ((c == '-' || c == '+') && s.startsWith(end, p + 1)) { p += 1 + end.length; return toks }
                if (s.startsWith(end, p)) { p += end.length; return toks }
                when {
                    c == '\'' || c == '"' -> toks += Tok(TokKind.STRING, string(c))
                    c.isLetter() || c == '_' -> {
                        val st = p
                        while (p < s.length && (s[p].isLetterOrDigit() || s[p] == '_')) p++
                        toks += Tok(TokKind.IDENT, s.substring(st, p))
                    }
                    c.isDigit() -> {
                        val st = p
                        while (p < s.length && (s[p].isDigit() || s[p] == '.' || s[p] == '_')) p++
                        toks += Tok(TokKind.NUMBER, s.substring(st, p).replace("_", ""))
                    }
                    else -> {
                        val two = if (p + 1 < s.length) s.substring(p, p + 2) else ""
                        if (two in TWO_CHAR_OPS) { toks += Tok(TokKind.OP, two); p += 2 }
                        else { toks += Tok(TokKind.OP, c.toString()); p++ }
                    }
                }
                if (toks.size > MAX_TOKENS_PER_TAG) throw LexError()
            }
        }

        private fun string(q: Char): String {
            val b = StringBuilder()
            p++
            while (true) {
                if (p >= s.length) throw LexError()
                val c = s[p++]
                if (c == q) return b.toString()
                if (c == '\\' && p < s.length) {
                    when (val e = s[p++]) {
                        'n' -> b.append('\n')
                        't' -> b.append('\t')
                        'r' -> b.append('\r')
                        else -> b.append(e)
                    }
                } else b.append(c)
            }
        }

        companion object {
            val TWO_CHAR_OPS = setOf("==", "!=", "<=", ">=", "//", "**")
            const val MAX_SEGMENTS = 100_000
            const val MAX_TOKENS_PER_TAG = 20_000
        }
    }
}
