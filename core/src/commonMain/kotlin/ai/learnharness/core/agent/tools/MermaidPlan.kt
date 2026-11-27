package ai.learnharness.core.agent.tools

import ai.learnharness.core.contracts.PlanEdge
import ai.learnharness.core.contracts.PlanNode

/**
 * Mermaid → PlanTree authoring format (the author-once protocol, 2026-09-03;
 * free-form pass 2026-09-11 — the muscle-protein session post-mortem: four
 * failed plan_init calls over ids the parser silently hated).
 * Port of src/agent/tools/mermaid-plan.ts.
 *
 * The teacher writes the session map as a mermaid block — the format models
 * are most fluent in — and plan_init canonicalizes it into the structured
 * PlanTree. Hand-parsed subset: deterministic, dependency-free, precise
 * line-numbered errors the teacher can act on (the same validate-and-retry
 * loop as the question schemas). Not the mermaid runtime — the server never
 * renders, it only needs the graph.
 *
 * THE ONE STRICT RULE: node ids are permanent slugs the teacher references
 * via quiz nodeId — lowercase words (a-z, 0-9) joined by hyphens OR
 * underscores (`chain-rule-intuition`, `mps_translation`). Everything else
 * is as free-form as mermaid allows:
 *   graph|flowchart TD|TB|LR|RL|BT   (direction is cosmetic — we layout
 *                                     ourselves; case-insensitive)
 *   %% comment lines
 *   node            — bare id (title falls back to the id)
 *   id[title]       — square-bracket label; any single-line title, a
 *                     surrounding "…" pair is stripped
 *   id("title")     — paren label
 *   a --> b         — requires edge (from = prerequisite); ==>, -.-> are
 *                     synonyms; chains a --> b --> c expand to pairs
 *   a[title] --> b[title] — inline labels anywhere an endpoint appears
 * Bare endpoints register as nodes; forward references are fine; duplicate
 * edges dedupe; the first label a node gets wins.
 */

data class ParsedPlan(
    val nodes: List<PlanNode>,
    val edges: List<PlanEdge>,
)

data class PlanParseResult(
    val ok: Boolean,
    /** All problems, each prefixed with its 1-based line number. */
    val problems: List<String>,
    val plan: ParsedPlan? = null,
)

/** Alias for the port's declared API surface; the reference type is
 *  `PlanParseResult` (mermaid-plan.ts). */
typealias MermaidPlanResult = PlanParseResult

private val HEADER_RE = Regex("""^(graph|flowchart)\s+(td|tb|lr|rl|bt)\s*$""", RegexOption.IGNORE_CASE)
private val SLUG_RE = Regex("""^[a-z0-9]+([_-][a-z0-9]+)*$""")

/** Any arrow spelling counts as a requires-edge; chains split on it. */
private val ARROW_RE = Regex("""-->|==>|-\.->""")

/** One edge endpoint: `id`, `id[title]`, or `id("title")`. */
// The id CANDIDATE class is deliberately broad — anything but whitespace,
// brackets, parens — so EVERY bad id (UPPER, dots, underscores…) reaches
// register()'s SPECIFIC slug message instead of dying at the regex layer
// with a generic parse error. The muscle-protein post-mortem: underscores
// failed HERE, the actionable message never fired, and the teacher spent
// four attempts hunting punctuation the parser didn't care about.
private val ENDPOINT_RE = Regex("""^([^\s()\[\]]+)\s*(?:\[([^\[\]]*)\]|\(\s*"([^"]*)"\s*\)|\(([^()]*)\))?$""")

private val NEWLINE_RE = Regex("""\r?\n""")

private data class Endpoint(
    val id: String,
    val label: String,
)

private fun parseEndpoint(text: String): Endpoint? {
    val m = ENDPOINT_RE.matchEntire(text.trim()) ?: return null
    val id = m.groups[1]?.value ?: return null
    // `m[2] ?? m[3] ?? m[4] ?? ""` — an unmatched group is null, an EMPTY
    // square-bracket label is still the winning (empty) group.
    var label = (m.groups[2]?.value ?: m.groups[3]?.value ?: m.groups[4]?.value ?: "").trim()
    // `id["title"]` is idiomatic mermaid — don't keep the quote pair in the title.
    if (label.length >= 2 &&
        ((label.startsWith("\"") && label.endsWith("\"")) ||
            (label.startsWith("'") && label.endsWith("'")))
    ) {
        label = label.substring(1, label.length - 1).trim()
    }
    return Endpoint(id = id, label = label)
}

/** Parse the mermaid subset. Collects ALL problems (never just the first). */
fun parseMermaidPlan(mermaid: String): PlanParseResult {
    val problems = mutableListOf<String>()
    val lines = NEWLINE_RE.split(mermaid)

    // Header: required, first non-empty non-comment line.
    val first = lines.indexOfFirst { it.trim().isNotEmpty() && !it.trim().startsWith("%%") }
    if (first == -1) {
        return PlanParseResult(
            ok = false,
            problems = listOf("The plan is empty — expected a `graph TD` block with nodes and `-->` requires-edges."),
        )
    }
    val header = lines[first].trim()
    if (!HEADER_RE.matches(header)) {
        problems.add(
            "line ${first + 1}: expected the header `graph TD` (or flowchart TD/TB) first, got `$header`.",
        )
    }

    val nodes = LinkedHashMap<String, String>() // id → title (first label wins)
    val edges = mutableListOf<PlanEdge>()
    val seenEdges = mutableSetOf<String>()

    fun register(endpoint: Endpoint, lineNo: Int) {
        val id = endpoint.id
        val label = endpoint.label
        if (!SLUG_RE.matches(id)) {
            problems.add(
                "line $lineNo: node id `$id` must be a lowercase slug (a-z, 0-9, joined by hyphens or " +
                    "underscores — e.g. `chain-rule-intuition`); ids are permanent and checks reference them.",
            )
            return
        }
        if (!nodes.containsKey(id)) nodes[id] = if (label.isNotEmpty()) label else id
        else if (label.isNotEmpty() && nodes[id] == id) nodes[id] = label
    }

    for (i in (first + 1) until lines.size) {
        val line = lines[i].trim()
        val no = i + 1
        if (line.isEmpty() || line.startsWith("%%")) continue

        // Edges (incl. chains): split on any arrow spelling; every segment is
        // an endpoint, consecutive pairs become requires-edges.
        val segments = ARROW_RE.split(line)
        if (segments.size >= 2) {
            val endpoints = mutableListOf<Endpoint>()
            var unreadable = false
            for (seg in segments) {
                val ep = parseEndpoint(seg)
                if (ep == null) {
                    problems.add(
                        "line $no: can't read the edge `$line` — expected `a[title] --> b[title]` " +
                            "(chains like `a --> b --> c` are fine).",
                    )
                    unreadable = true
                    break
                }
                endpoints.add(ep)
            }
            if (!unreadable) {
                for (ep in endpoints) register(ep, no)
                for (k in 0 until endpoints.size - 1) {
                    val from = endpoints[k]
                    val to = endpoints[k + 1]
                    if (from.id == to.id) {
                        problems.add("line $no: self-loop `${from.id} --> ${to.id}` — a node can't require itself.")
                        continue
                    }
                    val key = "${from.id}->${to.id}"
                    if (!seenEdges.contains(key)) {
                        seenEdges.add(key)
                        edges.add(PlanEdge(from = from.id, to = to.id))
                    }
                }
            }
        } else {
            val node = parseEndpoint(line)
            if (node == null) {
                problems.add(
                    "line $no: can't parse `$line` — ids are the strict part (lowercase slugs: a-z, 0-9, " +
                        "hyphens, underscores); node lines (`slug[title]`) and requires-edges (`a --> b`) are " +
                        "the accepted forms; subgraphs, styles, and classes are not part of the subset.",
                )
                continue
            }
            register(node, no)
        }
    }

    val plan = ParsedPlan(
        nodes = nodes.map { (id, title) -> PlanNode(id = id, title = title) },
        edges = edges,
    )
    if (problems.isNotEmpty()) return PlanParseResult(ok = false, problems = problems)
    if (plan.nodes.isEmpty()) {
        return PlanParseResult(ok = false, problems = listOf("No nodes found — the plan needs at least one."))
    }
    return PlanParseResult(ok = true, problems = emptyList(), plan = plan)
}
