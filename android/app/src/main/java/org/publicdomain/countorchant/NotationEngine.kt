package org.publicdomain.countorchant

/**
 * Порт пакета notation_engine/ (ast, parser, semantics, engine, render)
 * на Kotlin. Публичный API:
 *   NotationEngine(formula)
 *   engine.evaluate(ticks): EvalResult
 *   engine.getAllBeadNames(): Set<String>
 *
 * Для совместимости с MainActivity.kt EvalResult дополнительно предоставляет
 * legacy-свойства primaryBead и allCounterLines (вычисляются лениво).
 */

// ===================== AST =====================

sealed class Node

data class Symbol(val name: String) : Node()

data class Range(
    val name: String?,
    val count: Int?,                       // null = бесконечный
    val body: Node,
    val replacements: List<String> = emptyList()
) : Node()

/** Аналог Python Sequence (переименован, чтобы не конфликтовать с kotlin.sequences). */
data class SeqNode(
    val members: List<Node>,
    val replacements: List<String> = emptyList()
) : Node()

data class Track(
    val prefixes: List<Node>,
    val body: Range
) : Node()

class SyntaxException(message: String) : Exception(message)

// ===================== Токенизатор =====================

private data class Token(val kind: String, val value: String)

private val TOKEN_REGEX = Regex(
    """(\d+)|([^\W\d][^\W]*)|("(?:[^"]|"")*")|([*:/+()])|(\s+)"""
)

private fun splitTopLevel(text: String, sep: Char): List<String> {
    val parts = mutableListOf<String>()
    val buf = StringBuilder()
    var inQuotes = false
    var i = 0
    val n = text.length
    while (i < n) {
        val ch = text[i]
        if (inQuotes) {
            if (ch == '"') {
                if (i + 1 < n && text[i + 1] == '"') {
                    buf.append("\"\"")
                    i += 2
                    continue
                }
                buf.append(ch)
                inQuotes = false
                i++
                continue
            }
            buf.append(ch)
            i++
        } else {
            when {
                ch == '"' -> {
                    inQuotes = true
                    buf.append(ch)
                    i++
                }
                ch == sep -> {
                    parts.add(buf.toString())
                    buf.setLength(0)
                    i++
                }
                else -> {
                    buf.append(ch)
                    i++
                }
            }
        }
    }
    if (inQuotes) throw SyntaxException("Unterminated string literal")
    parts.add(buf.toString())
    return parts
}

private fun tokenize(text: String): List<Token> {
    val tokens = mutableListOf<Token>()
    var pos = 0
    while (pos < text.length) {
        val m = TOKEN_REGEX.find(text, pos)
        if (m == null || m.range.first != pos) {
            throw SyntaxException("Unexpected character at pos $pos: '${text[pos]}'")
        }
        pos = m.range.last + 1
        val kind = when {
            m.groups[1] != null -> "NUMBER"
            m.groups[2] != null -> "ID"
            m.groups[3] != null -> "STRING"
            m.groups[4] != null -> "OP"
            m.groups[5] != null -> "WS"
            else -> throw SyntaxException("Unexpected token: ${m.value}")
        }
        if (kind != "WS") tokens.add(Token(kind, m.value))
    }
    return tokens
}

private fun unquote(raw: String): String =
    if (raw.startsWith("\""))
        raw.substring(1, raw.length - 1).replace("\"\"", "\"")
    else raw

// ===================== Normalization =====================

private fun normalizeForSequence(node: Node): Node = when (node) {
    is Symbol -> Range(null, 1, node)
    is Range -> {
        val count = node.count ?: 1
        Range(node.name, count, normalizeBody(node.body), node.replacements)
    }
    is SeqNode -> SeqNode(
        node.members.map { normalizeForSequence(it) },
        node.replacements
    )
    is Track -> throw IllegalArgumentException("Track cannot be nested inside sequence")
}

private fun normalizeBody(body: Node): Node = when (body) {
    is Range -> {
        if (body.count == null) {
            Range(body.name, 1, normalizeBody(body.body), body.replacements)
        } else {
            body
        }
    }
    is SeqNode -> SeqNode(
        body.members.map { normalizeForSequence(it) },
        body.replacements
    )
    else -> body
}

// ===================== Парсер =====================

class NotationParser(text: String) {
    private val tokens = tokenize(text)
    private var pos = 0

    private fun peek(offset: Int = 0): Token? {
        val idx = pos + offset
        return if (idx < tokens.size) tokens[idx] else null
    }

    private fun advance(): Token {
        if (pos >= tokens.size) throw SyntaxException("Unexpected end of input")
        return tokens[pos++]
    }

    private fun expect(kind: String, value: String? = null): Token {
        val t = advance()
        if (t.kind != kind || (value != null && t.value != value)) {
            throw SyntaxException("Expected $kind ${value ?: ""}, got '${t.value}'")
        }
        return t
    }

    private fun isOp(t: Token?, op: String): Boolean =
        t != null && t.kind == "OP" && t.value == op

    fun parse(): Node {
        val node = parseSequence()
        if (pos < tokens.size) {
            throw SyntaxException("Unexpected element '${tokens[pos].value}'")
        }
        return node
    }

    private fun parseSequence(): Node {
        val items = mutableListOf(parseRange())
        while (isOp(peek(), "+")) {
            advance()
            items.add(parseRange())
        }
        if (items.size == 1) return items[0]
        return SeqNode(items.map { normalizeForSequence(it) })
    }

    private fun parseRange(): Node {
        if (peek() == null) throw SyntaxException("Unexpected end of input")

        var count: Int? = null
        if (peek()?.kind == "NUMBER") {
            val num = advance().value.toInt()
            if (isOp(peek(), "*")) advance()
            count = num
        }

        var name: String? = null
        val p = peek()
        if (p != null && (p.kind == "ID" || p.kind == "STRING") && isOp(peek(1), ":")) {
            val raw = advance().value
            advance()                    // ':'
            name = unquote(raw)
        } else if (isOp(p, ":")) {
            advance()
            name = ""
        }

        val body = parsePrimary()

        var node: Node = if (count == null && name == null) body
        else Range(name, count, body)

        if (node is Range) {
            node = Range(node.name, node.count, normalizeBody(node.body), node.replacements)
        }

        while (isOp(peek(), "/")) {
            advance()
            val sym = parseSymbolRef()
            node = attachReplacement(node, sym)
        }

        return node
    }

    private fun parsePrimary(): Node {
        val p = peek() ?: throw SyntaxException("Unexpected end of input")

        if (isOp(p, "(")) {
            advance()
            val node = parseSequence()
            expect("OP", ")")
            return node
        }

        if ((p.kind == "ID" || p.kind == "STRING") && isOp(peek(1), ":")) {
            return parseRange()
        }

        if (p.kind == "ID" || p.kind == "STRING") {
            advance()
            return Symbol(if (p.kind == "STRING") unquote(p.value) else p.value)
        }

        if (p.kind == "NUMBER") return parseRange()

        throw SyntaxException("Expected expression got '${p.value}'")
    }

    private fun parseSymbolRef(): String {
        val t = advance()
        return when (t.kind) {
            "ID" -> t.value
            "STRING" -> unquote(t.value)
            else -> throw SyntaxException("Expected symbol reference, got '${t.value}'")
        }
    }

    private fun attachReplacement(node: Node, sym: String): Node = when (node) {
        is Range -> Range(node.name, node.count, node.body, node.replacements + sym)
        is SeqNode -> SeqNode(node.members, node.replacements + sym)
        is Symbol -> Range(null, null, node, listOf(sym))
        is Track -> throw SyntaxException("Cannot attach replacement to Track")
    }
}

// ===================== Период =====================

fun nodePeriod(node: Node): Int? = when (node) {
    is Symbol -> 1
    is SeqNode -> {
        var total = 0
        for (m in node.members) {
            val p = nodePeriod(m) ?: return null
            total += p
        }
        total
    }
    is Range -> {
        val cnt = node.count ?: return null
        val inner = nodePeriod(node.body) ?: return null
        cnt * inner
    }
    is Track -> null
}

// ===================== Состояние =====================

data class CounterState(
    val node: Node,
    val counter: Long?,
    val maxVal: Long?,
    val completing: Boolean,
    val status: String,               // "active" | "completed" | "not_started" | "infinite"
    val children: List<CounterState> = emptyList()
)

fun evaluateState(node: Node, T: Long): CounterState {
    return when (node) {
        is Track -> {
            var cum = 0L
            var activePrefIdx = -1
            val prefixPeriods = node.prefixes.map {
                (nodePeriod(it)
                    ?: throw IllegalStateException("Infinite prefix inside track")).toLong()
            }

            for (i in prefixPeriods.indices) {
                if (T < cum + prefixPeriods[i]) {
                    activePrefIdx = i
                    break
                }
                cum += prefixPeriods[i]
            }

            val children = mutableListOf<CounterState>()
            if (activePrefIdx != -1) {
                for (i in node.prefixes.indices) {
                    val pref = node.prefixes[i]
                    val st = when {
                        i < activePrefIdx -> evalAtMax(pref)
                        i == activePrefIdx -> evaluateState(pref, T - cum)
                        else -> notStartedState(pref)
                    }
                    children.add(st)
                }
                children.add(notStartedState(node.body))
            } else {
                for (pref in node.prefixes) {
                    children.add(evalAtMax(pref))
                }
                children.add(evaluateState(node.body, T - cum))
            }

            CounterState(node, null, null, false, "active", children)
        }

        is Symbol -> CounterState(node, null, null, false, "active")

        is Range -> {
            val innerP = nodePeriod(node.body)
                ?: throw IllegalStateException("Infinite body inside range")
            val innerPL = innerP.toLong()
            val cnt = node.count

            if (cnt == null) {
                val counter = T / innerPL
                val inner = evaluateState(node.body, T % innerPL)
                CounterState(node, counter, null, false, "infinite", listOf(inner))
            } else {
                val period = cnt.toLong() * innerPL
                val counter = (T / innerPL) % cnt.toLong()
                val completing = T > 0L && T % period == 0L
                val inner = evaluateState(node.body, T % innerPL)
                CounterState(node, counter, cnt.toLong(), completing, "active", listOf(inner))
            }
        }

        is SeqNode -> {
            val total = nodePeriod(node)
                ?: throw IllegalStateException("Infinite sequence")
            val totalL = total.toLong()
            val local = T % totalL

            val membersPeriods = node.members.map {
                (nodePeriod(it)
                    ?: throw IllegalStateException("Infinite member inside sequence")).toLong()
            }

            var cum = 0L
            var activeIdx = -1
            for (i in membersPeriods.indices) {
                if (local < cum + membersPeriods[i]) {
                    activeIdx = i
                    break
                }
                cum += membersPeriods[i]
            }
            if (activeIdx == -1) {
                activeIdx = node.members.size - 1
                cum = totalL - membersPeriods[activeIdx]
            }

            val children = mutableListOf<CounterState>()
            for (i in node.members.indices) {
                val m = node.members[i]
                val child = when {
                    i < activeIdx -> evalAtMax(m)
                    i == activeIdx -> evaluateState(m, local - cum)
                    else -> notStartedState(m)
                }
                children.add(child)
            }
            CounterState(node, null, null, false, "active", children)
        }
    }
}

fun evalAtMax(node: Node): CounterState {
    return when (node) {
        is Symbol -> CounterState(node, null, null, false, "completed")
        is Range -> {
            val cnt = node.count
                ?: throw IllegalStateException("Cannot eval infinite range at max")
            val inner = evalAtMax(node.body)
            CounterState(node, cnt.toLong(), cnt.toLong(), false, "completed", listOf(inner))
        }
        is SeqNode -> {
            val children = node.members.map { evalAtMax(it) }
            CounterState(node, null, null, false, "completed", children)
        }
        is Track -> throw IllegalStateException("Cannot eval Track at max")
    }
}

/** Каскадно помечает узел и всё поддерево как "not_started". */
fun notStartedState(node: Node): CounterState {
    return when (node) {
        is Symbol -> CounterState(node, null, null, false, "not_started")
        is Range -> {
            val inner = notStartedState(node.body)
            CounterState(node, 0L, node.count?.toLong(), false, "not_started", listOf(inner))
        }
        is SeqNode -> {
            val children = node.members.map { notStartedState(it) }
            CounterState(node, null, null, false, "not_started", children)
        }
        is Track -> throw IllegalStateException("Cannot make not_started state for Track")
    }
}

/**
 * Идёт по дереву вслед за status="active", возвращает лист Symbol.
 * Для T=0 это первый лист активной ветки. None, если ветка неоднозначна.
 */
fun findActiveLeaf(state: CounterState): Symbol? {
    var current = state
    while (true) {
        val node = current.node
        if (node is Symbol) return node
        // было: filter { it.status == "active" }
        val active = current.children.filter {
            it.status == "active" || it.status == "infinite"
        }
        if (active.size != 1) return null
        current = active[0]
    }
}

// ===================== Путь активных узлов =====================

/**
 * Возвращает путь (узел, глубина, локальный тик).
 * Для Sequence глубина НЕ увеличивается (как в Python),
 * для Range — увеличивается на 1.
 */
private fun getActivePath(node: Node, T: Long): List<Triple<Node, Int, Long>> {
    val path = mutableListOf<Triple<Node, Int, Long>>()

    fun walk(n: Node, tick: Long, depth: Int) {
        path.add(Triple(n, depth, tick))
        when (n) {
            is Symbol -> return

            is Range -> {
                val ip = nodePeriod(n.body)?.toLong()
                val innerTick = if (ip != null && ip != 0L) tick % ip else 0L
                walk(n.body, innerTick, depth + 1)
            }

            is SeqNode -> {
                val total = nodePeriod(n)?.toLong() ?: return
                val local = tick % total
                var cum = 0L
                for (m in n.members) {
                    val mp = nodePeriod(m)?.toLong() ?: return
                    if (local < cum + mp) {
                        walk(m, local - cum, depth)
                        return
                    }
                    cum += mp
                }
                val last = n.members.last()
                val lp = nodePeriod(last)?.toLong() ?: return
                walk(last, local - (total - lp), depth)
            }

            is Track -> return
        }
    }

    walk(node, T, 0)
    return path
}

// ===================== Поиск символа =====================

/**
 * Поиск активной бусины на тике stageT (1-based) в пределах одной стадии.
 * Логика: base = последний Symbol в пути; поверх него — самая "мелкая"
 * замена среди Range/SeqNode с replacements, у которых localTick+1 == period.
 */
private fun findSymbolInStage(stage: Node, stageT: Long): String? {
    if (stageT <= 0L) return null
    val path = getActivePath(stage, stageT - 1)

    var base: String? = null
    for ((n, _, _) in path) {
        if (n is Symbol) base = n.name
    }

    var bestDepth: Int? = null
    var bestRepl: String? = null

    for ((n, depth, localTick) in path) {
        val repls: List<String> = when (n) {
            is Range -> n.replacements
            is SeqNode -> n.replacements
            else -> emptyList()
        }
        if (repls.isEmpty()) continue

        val p = nodePeriod(n)?.toLong() ?: continue
        if (localTick + 1 == p) {
            val bd = bestDepth
            if (bd == null || depth < bd) {
                bestDepth = depth
                bestRepl = repls.last()
            }
        }
    }

    return bestRepl ?: base
}

fun findSymbol(node: Node, T: Long): String? {
    if (T <= 0L) return null

    if (node is Track) {
        var cum = 0L
        for (pref in node.prefixes) {
            val p = nodePeriod(pref)?.toLong() ?: return null
            if (T <= cum + p) {
                return findSymbolInStage(pref, T - cum)
            }
            cum += p
        }
        return findSymbolInStage(node.body, T - cum)
    }

    return findSymbolInStage(node, T)
}

// ===================== Отображение =====================

private fun isFlatRange(n: Node): Boolean =
    n is Range && n.body is Symbol && n.name.isNullOrEmpty()

fun formatCounter(state: CounterState): String {
    val node = state.node

    if (node is Track) {
        return state.children.joinToString(" > ") { formatCounter(it) }
    }

    if (node is Symbol) return ""

    if (node is SeqNode) {
        if (node.members.all { isFlatRange(it) }) {
            val total = node.members.sumOf { ((it as Range).count ?: 1).toLong() }
            var cur = 0L
            for (child in state.children) {
                if (child.status == "completed") {
                    cur += child.maxVal ?: 0L
                } else if (child.status == "active") {
                    if (child.counter != null) cur += child.counter
                    break
                }
            }
            return "($cur/$total)"
        }
        val parts = state.children.map { formatCounter(it) }
        val joined = parts.joinToString(" + ")
        val hasNested = state.children.any { it.node is SeqNode }
        return if (hasNested) "(" + joined + ")" else joined
    }

    if (node is Range) {
        var c: Long? = state.counter
        val m = state.maxVal
        if (state.status == "not_started" && m != null) {
            c = 0L
        }

        val s = if (!node.name.isNullOrEmpty() && m == 1L) {
            if (state.status == "active") "${node.name}(0)" else node.name!!
        } else if (m == null) {
            if (!node.name.isNullOrEmpty()) "${node.name}($c)" else "($c)"
        } else {
            if (!node.name.isNullOrEmpty()) "${node.name}($c/$m)" else "($c/$m)"
        }

        if (state.children.isNotEmpty()) {
            val inner = formatCounter(state.children[0])
            if (inner.isNotEmpty()) return "$s:$inner"
        }
        return s
    }

    return ""
}

// ===================== Сбор бусин =====================

fun collectBeads(node: Node): Set<String> {
    return when (node) {
        is Track -> {
            val s = mutableSetOf<String>()
            for (pref in node.prefixes) {
                s.addAll(collectBeads(pref))
            }
            s.addAll(collectBeads(node.body))
            s
        }
        is Symbol -> setOf(node.name)
        is Range -> collectBeads(node.body) + node.replacements
        is SeqNode -> {
            val s = mutableSetOf<String>()
            for (m in node.members) {
                s.addAll(collectBeads(m))
            }
            s.addAll(node.replacements)
            s
        }
    }
}

// ===================== Движок =====================

data class TrackEval(
    val state: CounterState,
    val activeBead: String?          // findSymbol(track, T)
)

data class EvalResult(
    val ticks: Long,
    val tracks: List<TrackEval>
) {
    val activeBeads: List<String?> by lazy { tracks.map { it.activeBead } }

    // --- Совместимость со старой версией API (для MainActivity.kt) ---
    val primaryBead: String? by lazy { activeBeads.firstOrNull { it != null } }
    val allCounterLines: List<String> by lazy { tracks.map { formatCounter(it.state) } }
}

class NotationEngine(fullFormula: String) {
    private val tracks: List<Track>

    init {
        val list = mutableListOf<Track>()
        val rawTracks = splitTopLevel(fullFormula, ';')
        for (rawTrack in rawTracks) {
            val trimmed = rawTrack.trim()
            if (trimmed.isEmpty()) continue

            val stages = splitTopLevel(trimmed, '>')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (stages.isEmpty()) throw SyntaxException("Empty track")

            val parsedStages = stages.map { NotationParser(it).parse() }

            val prefixes = parsedStages.dropLast(1).map { normalizeForSequence(it) }
            val last = parsedStages.last()
            val body = if (last is Range && last.count == null) {
                last
            } else {
                Range(null, null, last)
            }

            list.add(Track(prefixes = prefixes, body = body))
        }
        if (list.isEmpty()) throw SyntaxException("No valid formula")
        tracks = list
    }

    fun evaluate(ticks: Long): EvalResult {
        val t = if (ticks < 0L) 0L else ticks
        val trackEvals = tracks.map { track ->
            val state = evaluateState(track, t)
            val bead = if (t >= 1L) findSymbol(track, t) else null
            TrackEval(state, bead)
        }
        return EvalResult(t, trackEvals)
    }

    fun getAllBeadNames(): Set<String> {
        val result = mutableSetOf<String>()
        for (track in tracks) {
            result.addAll(collectBeads(track))
        }
        return result
    }
}

// ===================== Спаны для подсветки =====================

data class CounterSpan(val text: String, val highlight: Boolean)

private fun isFlatSeqNode(node: Node): Boolean =
    node is SeqNode && node.members.all { isFlatRange(it) }

/**
 * Глубочайший "видимый" активный узел в дереве состояния.
 * Спускается только по ветке status == "active".
 * Возвращает null, если активной ветки нет.
 */
fun deepestActiveVisible(state: CounterState): CounterState? {
    fun walk(s: CounterState): CounterState? = when (val node = s.node) {
        is Track -> {
            // было: filter { it.status == "active" }
            val active = s.children.filter {
                it.status == "active" || it.status == "infinite"
            }
            if (active.size == 1) walk(active[0]) else null
        }
        is Symbol -> null
        is SeqNode -> {
            if (isFlatSeqNode(node)) {
                if (s.status == "active" || s.status == "infinite") s else null
            } else {
                // было: filter { it.status == "active" }
                val active = s.children.filter {
                    it.status == "active" || it.status == "infinite"
                }
                if (active.size == 1) walk(active[0]) else null
            }
        }
        is Range -> {
            // этот блок уже был корректен —'infinite' здесь учитывался
            if (s.children.isEmpty()) {
                if (s.status == "active" || s.status == "infinite") s else null
            } else {
                val child = s.children[0]
                if (child.status != "active" && child.status != "infinite") {
                    if (s.status == "active" || s.status == "infinite") s else null
                } else {
                    walk(child) ?: if (s.status == "active" || s.status == "infinite") s else null
                }
            }
        }
    }
    return walk(state)
}

/**
 * Разбивает форматированный вывод на спаны.
 * Текст ровно тот же, что у formatCounter(state), но каждая часть знает,
 * является ли она "текущей" (глубочайший активный видимый узел).
 */
fun formatCounterSpans(state: CounterState): List<CounterSpan> {
    val deepest = deepestActiveVisible(state)
    val spans = mutableListOf<CounterSpan>()

    fun emit(text: String, hl: Boolean) {
        if (text.isNotEmpty()) spans.add(CounterSpan(text, hl))
    }

    fun walk(s: CounterState) {
        val node = s.node
        val hl = s === deepest

        when (node) {
            is Track -> {
                s.children.forEachIndexed { idx, child ->
                    if (idx > 0) emit(" > ", false)
                    walk(child)
                }
            }
            is Symbol -> {}
            is SeqNode -> {
                if (isFlatSeqNode(node)) {
                    val total = node.members.sumOf { ((it as Range).count ?: 1).toLong() }
                    var cur = 0L
                    for (child in s.children) {
                        if (child.status == "completed") cur += child.maxVal ?: 0L
                        else if (child.status == "active" || child.status == "infinite") {
                            if (child.counter != null) cur += child.counter
                            break
                        }
                    }
                    emit("($cur/$total)", hl)
                } else {
                    val hasNested = s.children.any { it.node is SeqNode }
                    if (hasNested) emit("(", false)
                    s.children.forEachIndexed { idx, child ->
                        if (idx > 0) emit(" + ", false)
                        walk(child)
                    }
                    if (hasNested) emit(")", false)
                }
            }
            is Range -> {
                var c = s.counter
                val m = s.maxVal
                if (s.status == "not_started" && m != null) c = 0L
                val label = when {
                    !node.name.isNullOrEmpty() && m == 1L ->
                        if (s.status == "active") "${node.name}(0)" else node.name!!
                    m == null ->
                        if (!node.name.isNullOrEmpty()) "${node.name}($c)" else "($c)"
                    else ->
                        if (!node.name.isNullOrEmpty()) "${node.name}($c/$m)" else "($c/$m)"
                }
                emit(label, hl)

                if (s.children.isNotEmpty()) {
                    val child = s.children[0]
                    if (formatCounter(child).isNotEmpty()) {
                        emit(":", false)
                        walk(child)
                    }
                }
            }
        }
    }

    walk(state)
    return spans
}