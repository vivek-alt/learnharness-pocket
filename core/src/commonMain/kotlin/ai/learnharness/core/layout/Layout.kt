package ai.learnharness.core.layout

import ai.learnharness.core.contracts.GraphEdge
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.ImpLink
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.question.seededRandom
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The layout engine — d3-force, everywhere (DECIDED 2026-09-13).
 *
 * One engine owns the equilibrium: the merge-time incremental settle AND
 * the live drag physics run the SAME force set (links as springs, charge
 * repulsion, weak gravity), so the positions ledger and the transient
 * simulation agree on what "resting" means. (FA2 was replaced after a
 * research round: it has no annealing/pinning/settle model and mixing it
 * with a different live engine visibly re-flows the graph on every drag.)
 *
 * Layout EVOLVES instead of reshuffling (Option A): each settle warm-starts
 * from the positions ledger and spring-ties every previously-positioned
 * node toward its anchor (a per-node anchor force). New nodes seed near
 * their positioned neighbors; orphans seed on the rim OUTSIDE the core and
 * are anchored there, so they read as "not yet connected knowledge".
 *
 * Design constraints (kept deliberately, for live physics):
 *  - PURE: no fs, no server types — this module runs server-side (the
 *    merge settle) and in the browser (the live simulation). A pinned node
 *    is just fx/fy; an anchored node is a spring.
 *  - DETERMINISTIC: seeds derive from node id; d3-force ticks are
 *    deterministic — same inputs, same layout. (d3-force v3's only
 *    randomness is its own LCG-seeded jiggle — ported verbatim below, so
 *    the Kotlin port is bit-for-bit deterministic too.)
 */

/** Link input: edges are undirected for layout purposes. The contracts'
 *  GraphEdge carries the exact {from, to} shape, so it is reused via this
 *  alias — derived-view edge lists flow through with no conversion. */
typealias LayoutEdge = GraphEdge

/** Implication-node id prefix (the mint law lives in core/graph's
 *  newGraphChainId). Layout-side: links TOUCHING an imp node get HALF
 *  the base rest length — the argument's geometry (a converging point)
 *  sits tight against its premises/conclusion instead of spread like a
 *  real proposition citizen (owner ruling, rendering arc 2026-09-30). */
private const val IMP_ID_PREFIX = "arg_"

const val LINK_DISTANCE = 40.0

/** TS `impLinkId`: the string/number/object id of a link endpoint. */
private fun impLinkId(v: Any): String = if (v is LayoutNode) v.id else v.toString()

/** 2026-09-17: −120 → −240 (user: repulsion default too weak); the default
 *  is shared with render-settings (gm-centered in CHARGE_RANGE). */
const val CHARGE_STRENGTH = -240.0

/** Per-tick anchor re-blend: fraction of an anchored node's displacement
 *  from its previous position that SURVIVES each tick. 0.85 = gentle
 *  evolution where forces are strong, stillness where they are not — the
 *  exact FA2-era constant. Position-space (alpha-independent), so it
 *  cannot be overpowered by d3's long-range link springs the way a
 *  force-space anchor can (forceLink is a Hooke spring:
 *  strength*(d-L)*alpha). */
private const val ANCHOR_RETENTION = 0.85

/** Gravity strengths. d3 manyBody repulsion falls off as 1/d, so two
 *  20-node blobs at distance d push with ~n1*n2*|charge|/d; cluster
 *  spacing settles where that equals g*d*n/2 — g=0.03 lands clusters
 *  ~400 world units apart (the FA2-era density), and the anchor re-blend
 *  (position-space, alpha-independent) keeps gravity's transient sag
 *  from ever moving an anchored node at rest. */
private const val BOOTSTRAP_GRAVITY = 0.2

/** Exported: the live sim reuses this so its rest state matches the
 *  server settle's equilibrium (one engine, one rest). */
const val INCREMENTAL_GRAVITY = 0.12

/** Exported: default cluster-centroid pull strength (tuned by replay —
 *  compact enough to read as blobs, weak enough that cluster shape is
 *  still the edge network's). */
const val CLUSTER_PULL_STRENGTH = 0.15

/** How the inference rank is expressed spatially (playground, 2026-09-13):
 *  the graph's follows/supports edges encode derivation (premise →
 *  conclusion), so depth-0 nodes (no incoming edges — the fundamentals)
 *  can anchor a shared baseline and every derivation level rises from it.
 *  vertical: levels are horizontal rows, arrows point up.
 *  radial: levels are concentric rings, foundations at the center, the
 *  outer boundary IS the edge of the user's knowledge.
 *  off: today's free layout. */
@Serializable
enum class DepthAnchorMode {
    @SerialName("off")
    OFF,

    @SerialName("vertical")
    VERTICAL,

    @SerialName("radial")
    RADIAL,
}

data class DepthAnchor(
    val mode: DepthAnchorMode,

    /** Anchor pull toward the level (same units as clusterPull). */
    val strength: Double,

    /** Distance between consecutive inference levels (world units). */
    val spacing: Double,

    /** Baseline point: vertical mode uses .y as the depth-0 line; radial
     *  mode uses the full point as the ring center. Default (0,0). */
    val center: Position? = null,

    /** Inner ring radius (radial only; depth-0 nodes sit at this ring). */
    val baseRadius: Double? = null,
)

/** Inference depth per node: the longest chain of directed edges from a
 *  base node. CYCLE-SAFE (2026-09-13, user requirement — the DAG property
 *  is typical, not guaranteed): Tarjan SCC condensation collapses each
 *  strongly connected component to one super-node, ranks the (always
 *  acyclic) condensation, and every cycle member shares its component's
 *  depth — mutual support reads as equal footing. Iterative Tarjan (no
 *  recursion depth limits), O(V+E), deterministic. */
fun inferenceDepths(
    nodes: List<LayoutNode>,
    edges: List<LayoutEdge>,
): Map<String, Double> {
    val valid = LinkedHashSet<String>()
    for (n in nodes) valid.add(n.id)
    val adj = LinkedHashMap<String, MutableList<String>>()
    for (e in edges) {
        if (e.from == e.to || e.from !in valid || e.to !in valid) continue
        adj.getOrPut(e.from) { mutableListOf() }.add(e.to)
    }

    // Iterative Tarjan SCC.
    val num = HashMap<String, Int>()
    val low = HashMap<String, Int>()
    val onStack = HashSet<String>()
    val stack = mutableListOf<String>()
    val comp = HashMap<String, Int>()
    var counter = 0
    var compCount = 0
    for (start in valid) {
        if (num.containsKey(start)) continue
        num[start] = counter
        low[start] = counter
        counter++
        stack.add(start)
        onStack.add(start)
        val work = mutableListOf(Frame(start, 0))
        while (work.isNotEmpty()) {
            val frame = work.last()
            val v = frame.v
            val outs = adj[v] ?: emptyList()
            if (frame.i < outs.size) {
                val i = frame.i
                frame.i = i + 1
                val w = outs[i]
                if (!num.containsKey(w)) {
                    num[w] = counter
                    low[w] = counter
                    counter++
                    stack.add(w)
                    onStack.add(w)
                    work.add(Frame(w, 0))
                } else if (onStack.contains(w)) {
                    low[v] = min(low[v]!!, num[w]!!)
                }
            } else {
                work.removeAt(work.size - 1)
                if (low[v] == num[v]) {
                    var w: String
                    do {
                        w = stack.removeAt(stack.size - 1)
                        onStack.remove(w)
                        comp[w] = compCount
                    } while (w != v)
                    compCount++
                }
                if (work.isNotEmpty()) {
                    val parent = work.last().v
                    low[parent] = min(low[parent]!!, low[v]!!)
                }
            }
        }
    }

    // Condensation predecessors, then longest path. Tarjan emits sinks
    // first, so descending comp index = topological order (sources first).
    val preds = Array(compCount) { HashSet<Int>() }
    for (e in edges) {
        val a = comp[e.from]
        val b = comp[e.to]
        if (a == null || b == null || a == b) continue
        preds[b].add(a)
    }
    val depth = DoubleArray(compCount)
    for (c in compCount - 1 downTo 0) {
        var d = 0.0
        for (p in preds[c]) d = max(d, depth[p] + 1.0)
        depth[c] = d
    }
    val out = LinkedHashMap<String, Double>()
    for (n in nodes) {
        val ci = comp[n.id]
        // TS: depth[comp.get(n.id)!] ?? 0 — the ?? 0 is unreachable (every
        // node id is in valid, hence in comp); kept as the honest guard.
        out[n.id] = if (ci != null) depth[ci] else 0.0
    }
    return out
}

/** One iterative-Tarjan work frame: node + next adjacency index. */
private class Frame(val v: String, var i: Int)

/** Center-of-mass gravity (SimOptions.gravity): pulls loose components
 *  inward. Weak — anchors, not gravity, hold the evolved layout's frame. */
data class Gravity(
    val x: Double,
    val y: Double,
    val strength: Double,
)

/** One cluster's member node ids — the { members } shape the centroid pull
 *  consumes (the settle's birth-session communities / Louvain output
 *  conform structurally). */
data class ClusterPartition(
    val members: List<String>,
)

/** Cluster centroid pull (the "virtual node" without the node). */
data class ClusterPull(
    val clusters: List<ClusterPartition>,
    val strength: Double,
)

data class SimOptions(
    /** Link spring rest length (world units). */
    val linkDistance: Double? = null,

    /** Link spring stiffness MULTIPLIER (1 = d3's default
     *  1/min(degree) stiffness). */
    val linkStrength: Double? = null,

    /** Many-body repulsion strength (negative). */
    val chargeStrength: Double? = null,

    /** Center-of-mass gravity: pulls loose components inward. Weak —
     *  anchors, not gravity, hold the evolved layout's frame. */
    val gravity: Gravity? = null,

    /** Alpha decay per tick — higher = snappier settle. The merge settle
     *  uses d3's default 0.0228 (~300 ticks); the live sim passes ~0.05. */
    val alphaDecay: Double? = null,

    /** Velocity damping per tick (d3 default 0.4). Higher = more friction. */
    val velocityDecay: Double? = null,

    /** Inference-depth anchoring (see DepthAnchor). Off by default. */
    val depthAnchor: DepthAnchor? = null,

    /** The LOGICAL edge list (proposition→conclusion, imp hops
     *  contracted) for the depth machinery — orphan detection AND the
     *  rank pass (owner, 2026-09-30). Absent = edges (legacy
     *  behavior). Springs ALWAYS run over edges — the drawn arrows. */
    val logicalEdges: List<LayoutEdge>? = null,

    /** The derived imp nodes' chain linkage (id + members), straight
     *  from deriveView. Drives the IMP MIDPOINT ANCHOR (owner,
     *  2026-09-30): an implication node's depth is the average of the
     *  HIGHEST premise row and the conclusion's row — strictly above
     *  every premise, strictly below the conclusion, uniform in vertical
     *  (a row) and radial (a ring) modes. Absent = imp nodes keep the
     *  legacy orphan exemption (never depth-anchored). */
    val impLinks: List<ImpLink>? = null,

    /** Cluster centroid pull (the "virtual node" without the node):
     *  members of each cluster accelerate toward their own cluster's
     *  centroid. Two O(n) passes per tick — cheaper than a real virtual
     *  node (which would need one extra link spring per member plus a
     *  maintained position). Strength 0 or absent = force off.
     *  Callers supply the partition (Louvain output shape). */
    val clusterPull: ClusterPull? = null,
)

/** A node the simulation mutates (x/y/vx/vy; fx/fy = pinned). */
class LayoutNode(
    val id: String,
    var x: Double,
    var y: Double,
) {
    var vx = 0.0
    var vy = 0.0

    /** Pinned position (d3 semantics): non-null fx pins x each tick. */
    var fx: Double? = null

    /** Pinned position (d3 semantics): non-null fy pins y each tick. */
    var fy: Double? = null

    /** The node's index in the simulation's node list (d3 sets it on init). */
    var index = 0
}

/** A named force in the simulation: initialized on registration (or when
 *  the node set / random source changes), then applied once per tick with
 *  the current alpha. Custom per-tick closures need no initialization. */
interface Force {
    /** d3-style initialize: resolve node refs, precompute per-node
     *  tables. Called by the simulation when the force is registered and
     *  whenever nodes()/randomSource change. */
    fun initialize(nodes: List<LayoutNode>, random: () -> Double) {}

    /** One tick's force application. */
    fun apply(alpha: Double)
}

/**
 * The d3-force v3 simulation, ported bit-for-bit (simulation.js): alpha
 * annealing, insertion-ordered forces, per-axis pin integration. The
 * timer/event surface (restart/stop/on) has no Kotlin equivalent and is
 * deliberately dropped — callers drive the sim manually with tick(), and
 * a freshly created sim is already "stopped" (no autonomous ticking).
 */
class GraphSimulation internal constructor(nodes: List<LayoutNode>) {
    private var nodesList = nodes

    var alpha = 1.0
    var alphaMin = 0.001
    var alphaDecay = 1.0 - 0.001.pow(1.0 / 300.0)
    var alphaTarget = 0.0

    /** d3 stores the inverse: velocityDecay(x) sets the per-tick velocity
     *  MULTIPLIER to 1-x and the getter returns 1-multiplier. */
    private var velocityDecayFactor = 0.6
    var velocityDecay: Double
        get() = 1 - velocityDecayFactor
        set(value) {
            velocityDecayFactor = 1 - value
        }

    /** d3-force v3's default random source: a deterministic LCG (see
     *  lcg()). Only used for the degenerate jiggle; replacing it
     *  re-initializes all forces, exactly like d3's randomSource(). */
    var randomSource: () -> Double = lcg()
        set(value) {
            field = value
            for (f in forces.values) f.initialize(nodesList, value)
        }

    private val forces = LinkedHashMap<String, Force>()

    init {
        initializeNodes()
    }

    /** One simulation tick (d3 tick(1)): anneal alpha, apply every force
     *  in registration order, then integrate positions. */
    fun tick() {
        alpha += (alphaTarget - alpha) * alphaDecay
        for (f in forces.values) f.apply(alpha)
        for (node in nodesList) {
            val fx = node.fx
            if (fx == null) {
                node.vx *= velocityDecayFactor
                node.x += node.vx
            } else {
                node.x = fx
                node.vx = 0.0
            }
            val fy = node.fy
            if (fy == null) {
                node.vy *= velocityDecayFactor
                node.y += node.vy
            } else {
                node.y = fy
                node.vy = 0.0
            }
        }
    }

    fun nodes(): List<LayoutNode> = nodesList

    /** Replace the node list (d3: re-initializes nodes + every force). */
    fun nodes(ns: List<LayoutNode>): GraphSimulation {
        nodesList = ns
        initializeNodes()
        for (f in forces.values) f.initialize(ns, randomSource)
        return this
    }

    fun force(name: String): Force? = forces[name]

    /** Register (initializing) or remove (null) the named force. */
    fun force(name: String, f: Force?): GraphSimulation {
        if (f == null) {
            forces.remove(name)
        } else {
            f.initialize(nodesList, randomSource)
            forces[name] = f
        }
        return this
    }

    fun find(x: Double, y: Double, radius: Double? = null): LayoutNode? {
        // d3: radius == null ? Infinity : radius * radius.
        var r = if (radius == null) Double.POSITIVE_INFINITY else radius * radius
        var closest: LayoutNode? = null
        for (node in nodesList) {
            val dx = x - node.x
            val dy = y - node.y
            val d2 = dx * dx + dy * dy
            if (d2 < r) {
                closest = node
                r = d2
            }
        }
        return closest
    }

    private fun initializeNodes() {
        for ((i, node) in nodesList.withIndex()) {
            node.index = i
            node.fx?.let { node.x = it }
            node.fy?.let { node.y = it }
            if (node.x.isNaN() || node.y.isNaN()) {
                // d3's phyllotaxis default seeding (only when x/y unset).
                val radius = INITIAL_RADIUS * sqrt(0.5 + i)
                val angle = i * INITIAL_ANGLE
                node.x = radius * cos(angle)
                node.y = radius * sin(angle)
            }
            if (node.vx.isNaN() || node.vy.isNaN()) {
                node.vx = 0.0
                node.vy = 0.0
            }
        }
    }

    private companion object {
        const val INITIAL_RADIUS = 10.0
        val INITIAL_ANGLE = PI * (3 - sqrt(5.0))
    }
}

/**
 * d3-force v3's default random source (lcg.js): a deterministic linear
 * congruential generator seeded at 1. Only ever consumed by jiggle() in
 * the degenerate exactly-coincident branches — which is why the reference
 * calls the ticks deterministic. Bit-for-bit: a*s+c < 2^53 in JS, so the
 * Double modulo equals exact Long modulo; s.toDouble()/m reproduces the
 * JS division.
 */
private fun lcg(): () -> Double {
    val a = 1664525L
    val c = 1013904223L
    val m = 4294967296L // 2^32
    var s = 1L
    return {
        s = (a * s + c) % m
        s.toDouble() / m
    }
}

/** A link as d3 sees it (id strings resolve to node refs on init). */
private class SimLink(
    var source: Any,
    var target: Any,
) {
    var index = 0
}

/** forceLink (d3-force v3 link.js), ported bit-for-bit. */
private class LinkForce(
    private val links: List<SimLink>,
    private val id: (d: LayoutNode, i: Int, nodes: List<LayoutNode>) -> String,
    private val strength: (l: SimLink) -> Double,
    private val distance: (l: SimLink) -> Double,
) : Force {
    private var random: () -> Double = { 0.0 }
    private var strengths = DoubleArray(0)
    private var distances = DoubleArray(0)
    private var count = IntArray(0)
    private var bias = DoubleArray(0)

    override fun initialize(nodes: List<LayoutNode>, random: () -> Double) {
        this.random = random
        val m = links.size
        val nodeById = HashMap<String, LayoutNode>()
        for ((i, d) in nodes.withIndex()) nodeById[id(d, i, nodes)] = d

        // Resolve string endpoints to node refs; degree per node.
        val cnt = IntArray(nodes.size)
        for (i in 0 until m) {
            val link = links[i]
            link.index = i
            if (link.source !is LayoutNode) link.source = find(nodeById, link.source as String)
            if (link.target !is LayoutNode) link.target = find(nodeById, link.target as String)
            val s = link.source as LayoutNode
            val t = link.target as LayoutNode
            cnt[s.index] = cnt[s.index] + 1
            cnt[t.index] = cnt[t.index] + 1
        }

        // Bias: each endpoint's share of the displacement.
        val b = DoubleArray(m)
        for (i in 0 until m) {
            val link = links[i]
            val si = (link.source as LayoutNode).index
            val ti = (link.target as LayoutNode).index
            b[i] = cnt[si].toDouble() / (cnt[si] + cnt[ti])
        }

        strengths = DoubleArray(m)
        for (i in 0 until m) strengths[i] = strength(links[i])
        distances = DoubleArray(m)
        for (i in 0 until m) distances[i] = distance(links[i])
        count = cnt
        bias = b
    }

    override fun apply(alpha: Double) {
        for (i in links.indices) {
            val link = links[i]
            val source = link.source as LayoutNode
            val target = link.target as LayoutNode
            val dx = target.x + target.vx - source.x - source.vx
            var x = if (dx != 0.0) dx else jiggle()
            val dy = target.y + target.vy - source.y - source.vy
            var y = if (dy != 0.0) dy else jiggle()
            var l = sqrt(x * x + y * y)
            l = (l - distances[i]) / l * alpha * strengths[i]
            x *= l
            y *= l
            val b = bias[i]
            target.vx -= x * b
            target.vy -= y * b
            source.vx += x * (1 - b)
            source.vy += y * (1 - b)
        }
    }

    private fun jiggle(): Double = (random() - 0.5) * 1e-6

    private fun find(nodeById: Map<String, LayoutNode>, nodeId: String): LayoutNode {
        val node = nodeById[nodeId]
        if (node == null) throw IllegalArgumentException("node not found: $nodeId")
        return node
    }
}

/** forceManyBody (d3-force v3 manyBody.js + d3-quadtree v3), ported
 *  bit-for-bit: a fresh quadtree per tick, visitAfter accumulate (center
 *  of mass), then the Barnes-Hut apply traversal per node
 *  (theta2 = 0.81, distanceMin2 = 1, distanceMax2 = Infinity). */
private class ChargeForce(private val strengthValue: Double) : Force {
    private var nodes: List<LayoutNode>? = null
    private var random: () -> Double = { 0.0 }
    private var strengths = DoubleArray(0)
    private var alpha = 0.0
    private var currentNode: LayoutNode? = null

    override fun initialize(nodes: List<LayoutNode>, random: () -> Double) {
        this.nodes = nodes
        this.random = random
        // d3: strengths[node.index] = +strength(node, i, nodes) — a
        // constant here (d3's .strength(+x) coerces to a number).
        val arr = DoubleArray(nodes.size)
        for (node in nodes) arr[node.index] = strengthValue
        strengths = arr
    }

    override fun apply(alpha: Double) {
        val nodesList = nodes ?: return
        this.alpha = alpha
        val tree = Quadtree(nodesList, { it.x }, { it.y })
        tree.visitAfter { quad, _, _, _, _ -> accumulate(quad) }
        for (node in nodesList) {
            currentNode = node
            tree.visit { quad, x0, _, x1, _ -> applyToQuad(quad, x0, x1) }
        }
    }

    private fun accumulate(quad: Quad) {
        var strength = 0.0
        if (quad.children != null) {
            // Internal node: weighted center of mass of the children.
            var x = 0.0
            var y = 0.0
            var weight = 0.0
            for (i in 0..3) {
                val q = quad.children!![i]
                if (q != null) {
                    val c = abs(q.value)
                    if (c != 0.0) {
                        strength += q.value
                        weight += c
                        x += c * q.x
                        y += c * q.y
                    }
                }
            }
            quad.x = x / weight
            quad.y = y / weight
        } else {
            // Leaf node: sum the coincident chain's strengths.
            val head = quad
            head.x = head.data!!.x
            head.y = head.data!!.y
            var q: Quad? = head
            while (q != null) {
                strength += strengths[q.data!!.index]
                q = q.next
            }
        }
        quad.value = strength
    }

    /** The per-node Barnes-Hut visit callback. Returns true to prune the
     *  subtree, false to descend (d3 returns truthy/falsy — visit descends
     *  only when the callback is falsy AND the quad has children). */
    private fun applyToQuad(quad: Quad, x0: Double, x1: Double): Boolean {
        // d3: if (!quad.value) return true — 0 (and NaN) prune.
        if (quad.value == 0.0 || quad.value.isNaN()) return true
        val node = currentNode!!
        var x = quad.x - node.x
        var y = quad.y - node.y
        val w = x1 - x0
        var l = x * x + y * y

        // Apply the Barnes-Hut approximation if possible.
        // Limit forces for very close nodes; randomize direction if coincident.
        if (w * w / THETA2 < l) {
            if (l < DISTANCE_MAX2) {
                if (x == 0.0) {
                    x = jiggle()
                    l += x * x
                }
                if (y == 0.0) {
                    y = jiggle()
                    l += y * y
                }
                if (l < DISTANCE_MIN2) l = sqrt(DISTANCE_MIN2 * l)
                node.vx += x * quad.value * alpha / l
                node.vy += y * quad.value * alpha / l
            }
            return true
        } else if (quad.children != null || l >= DISTANCE_MAX2) {
            // Internal node: descend. Leaf beyond max distance: stop.
            return false
        }

        // Limit forces for very close nodes; randomize direction if coincident.
        if (quad.data !== node || quad.next != null) {
            if (x == 0.0) {
                x = jiggle()
                l += x * x
            }
            if (y == 0.0) {
                y = jiggle()
                l += y * y
            }
            if (l < DISTANCE_MIN2) l = sqrt(DISTANCE_MIN2 * l)
        }

        var q: Quad? = quad
        do {
            val data = q!!.data
            if (data !== node) {
                val w2 = strengths[data!!.index] * alpha / l
                node.vx += x * w2
                node.vy += y * w2
            }
            q = q.next
        } while (q != null)
        return false
    }

    private fun jiggle(): Double = (random() - 0.5) * 1e-6

    private companion object {
        const val DISTANCE_MIN2 = 1.0
        val DISTANCE_MAX2 = Double.POSITIVE_INFINITY
        const val THETA2 = 0.81
    }
}

/** forceX (d3-force v3 x.js): position pull along x. */
private class XForce(
    private val x: Double,
    private val strengthValue: Double,
) : Force {
    private var nodes: List<LayoutNode>? = null
    private var strengths = DoubleArray(0)
    private var xz = DoubleArray(0)

    override fun initialize(nodes: List<LayoutNode>, random: () -> Double) {
        this.nodes = nodes
        val n = nodes.size
        strengths = DoubleArray(n)
        xz = DoubleArray(n)
        for (i in 0 until n) {
            // d3: strengths[i] = isNaN(xz[i] = +x(nodes[i], i, nodes)) ? 0 : +strength(...)
            xz[i] = x
            strengths[i] = if (xz[i].isNaN()) 0.0 else strengthValue
        }
    }

    override fun apply(alpha: Double) {
        val nodesList = nodes ?: return
        for (i in nodesList.indices) {
            val node = nodesList[i]
            node.vx += (xz[i] - node.x) * strengths[i] * alpha
        }
    }
}

/** forceY (d3-force v3 y.js): position pull along y. */
private class YForce(
    private val y: Double,
    private val strengthValue: Double,
) : Force {
    private var nodes: List<LayoutNode>? = null
    private var strengths = DoubleArray(0)
    private var yz = DoubleArray(0)

    override fun initialize(nodes: List<LayoutNode>, random: () -> Double) {
        this.nodes = nodes
        val n = nodes.size
        strengths = DoubleArray(n)
        yz = DoubleArray(n)
        for (i in 0 until n) {
            yz[i] = y
            strengths[i] = if (yz[i].isNaN()) 0.0 else strengthValue
        }
    }

    override fun apply(alpha: Double) {
        val nodesList = nodes ?: return
        for (i in nodesList.indices) {
            val node = nodesList[i]
            node.vy += (yz[i] - node.y) * strengths[i] * alpha
        }
    }
}

/** A raw per-tick closure force (d3 accepts plain functions as forces). */
private class ClosureForce(private val fn: (alpha: Double) -> Unit) : Force {
    override fun apply(alpha: Double) {
        fn(alpha)
    }
}

/** A quadtree cell: an internal node (children array) or a leaf (data +
 *  coincident chain). x/y/value are the manyBody accumulate scratch. */
private class Quad(
    var children: Array<Quad?>? = null,
    var data: LayoutNode? = null,
    var next: Quad? = null,
) {
    var x = 0.0
    var y = 0.0
    var value = 0.0
}

/** A traversal frame: a cell plus its current bounds (visit/visitAfter). */
private class QuadFrame(
    val node: Quad,
    val x0: Double,
    val y0: Double,
    val x1: Double,
    val y1: Double,
)

/** d3-quadtree v3 (add/cover/visit/visitAfter — the surface manyBody
 *  consumes), ported bit-for-bit. Built once per charge tick from the
 *  nodes' current positions. */
private class Quadtree(
    nodes: List<LayoutNode>,
    private val xFn: (LayoutNode) -> Double,
    private val yFn: (LayoutNode) -> Double,
) {
    private var root: Quad? = null
    private var x0 = Double.NaN
    private var y0 = Double.NaN
    private var x1 = Double.NaN
    private var y1 = Double.NaN

    init {
        addAll(nodes)
    }

    private fun addAll(data: List<LayoutNode>) {
        val n = data.size
        // d3 allocates a SPARSE `new Array(n)` here: a NaN-position point
        // skips its slot, leaving `undefined`, and the later `add` call
        // drops it (isNaN(undefined) === true). NaN-init reproduces that
        // exactly (a zero-initialized slot would be added at (0,0) instead).
        val xz = DoubleArray(n) { Double.NaN }
        val yz = DoubleArray(n) { Double.NaN }
        var ax0 = Double.POSITIVE_INFINITY
        var ay0 = Double.POSITIVE_INFINITY
        var ax1 = Double.NEGATIVE_INFINITY
        var ay1 = Double.NEGATIVE_INFINITY

        // Compute the points and their extent.
        for (i in 0 until n) {
            val d = data[i]
            val x = xFn(d)
            val y = yFn(d)
            if (x.isNaN() || y.isNaN()) continue
            xz[i] = x
            yz[i] = y
            if (x < ax0) ax0 = x
            if (x > ax1) ax1 = x
            if (y < ay0) ay0 = y
            if (y > ay1) ay1 = y
        }

        // If there were no (valid) points, abort.
        if (ax0 > ax1 || ay0 > ay1) return

        // Expand the tree to cover the new points.
        cover(ax0, ay0)
        cover(ax1, ay1)

        // Add the new points (addAll calls add() directly — the extent
        // already covers every point, no per-point cover).
        for (i in 0 until n) add(xz[i], yz[i], data[i])
    }

    private fun add(x: Double, y: Double, d: LayoutNode) {
        if (x.isNaN() || y.isNaN()) return // ignore invalid points
        var parent: Quad? = null
        val leaf = Quad(data = d)
        var cx0 = x0
        var cy0 = y0
        var cx1 = x1
        var cy1 = y1
        var i = 0

        // If the tree is empty, initialize the root as a leaf.
        var node: Quad = root ?: run {
            root = leaf
            return
        }

        // Find the existing leaf for the new point, or add it.
        while (true) {
            val children = node.children ?: break
            val xm = (cx0 + cx1) / 2
            val right = x >= xm
            if (right) cx0 = xm else cx1 = xm
            val ym = (cy0 + cy1) / 2
            val bottom = y >= ym
            if (bottom) cy0 = ym else cy1 = ym
            parent = node
            i = (if (bottom) 2 else 0) or (if (right) 1 else 0)
            val child = children[i]
            if (child == null) {
                children[i] = leaf
                return
            }
            node = child
        }

        // Is the new point exactly coincident with the existing point?
        val xp = xFn(node.data!!)
        val yp = yFn(node.data!!)
        if (x == xp && y == yp) {
            leaf.next = node
            if (parent != null) parent!!.children!![i] = leaf else root = leaf
            return
        }

        // Otherwise, split the leaf node until the old and new point are
        // separated. d3's `parent` starts as the parent cell and becomes the
        // freshly created quadrant array after the first split; `cell` tracks
        // that array while `oldLeaf` keeps the node being separated.
        var cell: Array<Quad?>? = null
        do {
            val arr = arrayOfNulls<Quad>(4)
            if (cell != null) {
                cell[i] = Quad(children = arr)
            } else if (parent != null) {
                parent!!.children!![i] = Quad(children = arr)
            } else {
                root = Quad(children = arr)
            }
            cell = arr
            val xm = (cx0 + cx1) / 2
            val right = x >= xm
            if (right) cx0 = xm else cx1 = xm
            val ym = (cy0 + cy1) / 2
            val bottom = y >= ym
            if (bottom) cy0 = ym else cy1 = ym
            i = (if (bottom) 2 else 0) or (if (right) 1 else 0)
            val j = (if (yp >= ym) 2 else 0) or (if (xp >= xm) 1 else 0)
            if (i == j) continue
            arr[j] = node
            arr[i] = leaf
            return
        } while (true)
    }

    private fun cover(x: Double, y: Double) {
        if (x.isNaN() || y.isNaN()) return // ignore invalid points
        var cx0 = x0
        var cy0 = y0
        var cx1 = x1
        var cy1 = y1

        // If the quadtree has no extent, initialize them.
        // Integer extent is necessary so that if we later double the
        // extent, the existing quadrant boundaries don't change due to
        // floating point error!
        if (cx0.isNaN()) {
            cx1 = floor(x) + 1
            cx0 = floor(x)
            cy1 = floor(y) + 1
            cy0 = floor(y)
        } else {
            // Otherwise, double repeatedly to cover.
            var z = cx1 - cx0
            if (z == 0.0) z = 1.0
            var node: Quad? = root
            while (cx0 > x || x >= cx1 || cy0 > y || y >= cy1) {
                val i = (if (y < cy0) 2 else 0) or (if (x < cx0) 1 else 0)
                val parent = arrayOfNulls<Quad>(4)
                parent[i] = node
                // d3 wraps the old root in a fresh quadrant array; the Kotlin
                // cell is the corresponding internal Quad.
                node = Quad(children = parent)
                z *= 2
                when (i) {
                    0 -> {
                        cx1 = cx0 + z
                        cy1 = cy0 + z
                    }
                    1 -> {
                        cx0 = cx1 - z
                        cy1 = cy0 + z
                    }
                    2 -> {
                        cx1 = cx0 + z
                        cy0 = cy1 - z
                    }
                    else -> { // i is always 0..3 (a two-bit quadrant index)
                        cx0 = cx1 - z
                        cy0 = cy1 - z
                    }
                }
            }
            // d3: if (this._root && this._root.length) this._root = node —
            // the wrap only replaces the root when it was an internal node.
            if (root?.children != null) root = node
        }

        x0 = cx0
        y0 = cy0
        x1 = cx1
        y1 = cy1
    }

    /** d3 visit: depth-first, callback returns true to prune. */
    fun visit(callback: (Quad, Double, Double, Double, Double) -> Boolean) {
        val quads = ArrayDeque<QuadFrame>()
        root?.let { quads.addLast(QuadFrame(it, x0, y0, x1, y1)) }
        while (quads.isNotEmpty()) {
            val q = quads.removeLast()
            val node = q.node
            if (!callback(node, q.x0, q.y0, q.x1, q.y1) && node.children != null) {
                val xm = (q.x0 + q.x1) / 2
                val ym = (q.y0 + q.y1) / 2
                node.children!![3]?.let { quads.addLast(QuadFrame(it, xm, ym, q.x1, q.y1)) }
                node.children!![2]?.let { quads.addLast(QuadFrame(it, q.x0, ym, xm, q.y1)) }
                node.children!![1]?.let { quads.addLast(QuadFrame(it, xm, q.y0, q.x1, ym)) }
                node.children!![0]?.let { quads.addLast(QuadFrame(it, q.x0, q.y0, xm, ym)) }
            }
        }
    }

    /** d3 visitAfter: post-order (children before parents). */
    fun visitAfter(callback: (Quad, Double, Double, Double, Double) -> Unit) {
        val quads = ArrayDeque<QuadFrame>()
        val next = ArrayDeque<QuadFrame>()
        root?.let { quads.addLast(QuadFrame(it, x0, y0, x1, y1)) }
        while (quads.isNotEmpty()) {
            val q = quads.removeLast()
            val node = q.node
            if (node.children != null) {
                val xm = (q.x0 + q.x1) / 2
                val ym = (q.y0 + q.y1) / 2
                node.children!![0]?.let { quads.addLast(QuadFrame(it, q.x0, q.y0, xm, ym)) }
                node.children!![1]?.let { quads.addLast(QuadFrame(it, xm, q.y0, q.x1, ym)) }
                node.children!![2]?.let { quads.addLast(QuadFrame(it, q.x0, ym, xm, q.y1)) }
                node.children!![3]?.let { quads.addLast(QuadFrame(it, xm, ym, q.x1, q.y1)) }
            }
            next.addLast(q)
        }
        while (next.isNotEmpty()) {
            val q = next.removeLast()
            callback(q.node, q.x0, q.y0, q.x1, q.y1)
        }
    }
}

/**
 * The one force set. Returns a STOPPED simulation — callers drive it
 * manually (tick-per-frame live, or a bounded tick loop when settling).
 * Deterministic; mutates `nodes` in place (d3 semantics: impure by design,
 * zero per-tick allocation).
 */
fun createGraphSimulation(
    nodes: List<LayoutNode>,
    edges: List<LayoutEdge>,
    options: SimOptions = SimOptions(),
): GraphSimulation {
    // Link stiffness: d3's default is 1/min(deg) (degree-scaled springs).
    // linkStrength multiplies it, so 1 = unchanged default behavior.
    val degree = LinkedHashMap<String, Int>()
    for (e in edges) {
        degree[e.from] = (degree[e.from] ?: 0) + 1
        degree[e.to] = (degree[e.to] ?: 0) + 1
    }
    val linkStrength = options.linkStrength ?: 1.0
    val linkDistance = options.linkDistance ?: LINK_DISTANCE

    val sim = GraphSimulation(nodes)
        .force(
            "link",
            LinkForce(
                links = edges.map { SimLink(it.from, it.to) },
                id = { d, _, _ -> d.id },
                // Per-link rest length (rendering arc, owner 2026-09-30): a
                // link touching an implication node (arg_-prefixed id) gets
                // HALF the base distance, default or user-tuned alike.
                distance = { l ->
                    if (impLinkId(l.source).startsWith(IMP_ID_PREFIX) ||
                        impLinkId(l.target).startsWith(IMP_ID_PREFIX)
                    ) {
                        linkDistance / 2
                    } else {
                        linkDistance
                    }
                },
                strength = { l ->
                    (linkStrength * 1) / minOf(
                        degree[(l.source as LayoutNode).id] ?: 1,
                        degree[(l.target as LayoutNode).id] ?: 1,
                    )
                },
            ),
        )
        .force("charge", ChargeForce(options.chargeStrength ?: CHARGE_STRENGTH))
    sim.alphaDecay = options.alphaDecay ?: 0.0228
    sim.velocityDecay = options.velocityDecay ?: 0.4
    // d3's .stop() here stops the (never-started) tick timer; the Kotlin
    // simulation has no autonomous timer — it is always ticked manually.

    // Gravity, mode-projected: in vertical mode the depth force OWNS the
    // y axis, so gravity goes x-only (it would fight the level lines); in
    // radial mode a center pull is purely radial and would fight the
    // rings, so it is dropped entirely (rings already bound the radius).
    // Depth mode projections (DECIDED 2026-09-13), with the ORPHAN RULE
    // (user-decided, same day): a node with no edges at all has no
    // dependency structure — depth is a property of inference chains, so
    // stamping unconnected propositions onto the baseline / base ring
    // assigns them meaning they don't have. Orphans are exempt from the
    // depth force and keep the REGULAR view's forces instead (full center
    // gravity + full cluster pull, unprojected). AMENDED (owner,
    // 2026-09-30 physics follow-up): in VERTICAL mode the central pole is
    // a HORIZONTAL force for everyone — structured and orphan/imp alike —
    // y belongs to the depth rows and to nothing else; the full regular
    // pull survives only in radial mode (where the rings own the radius).
    val mode = options.depthAnchor?.mode ?: DepthAnchorMode.OFF
    // The depth machinery reads the LOGICAL edge list when supplied —
    // structure is inference over propositions, not the drawn geometry.
    val depthEdges = options.logicalEdges ?: edges
    var orphan: UByteArray? = null
    var depthsComputed: MutableMap<String, Double>? = null
    if (mode != DepthAnchorMode.OFF) {
        val connected = LinkedHashSet<String>()
        val valid = LinkedHashSet<String>()
        for (n in nodes) valid.add(n.id)
        for (e in depthEdges) {
            // Self-loops and dangling endpoints are not a structure (same
            // guards as inferenceDepths).
            if (e.from == e.to || e.from !in valid || e.to !in valid) continue
            connected.add(e.from)
            connected.add(e.to)
        }
        // Proposition ranks first; then the IMP MIDPOINT ANCHOR (owner,
        // 2026-09-30): an implication node's depth = (highest premise row
        // + conclusion row) / 2 — the junction sits strictly above every
        // premise and strictly below the conclusion (a conclusion is
        // always >= highest premise + 1), uniform in both modes: a row in
        // vertical, a ring in radial. Imp ids WITHOUT a supplied link
        // keep the legacy exemption.
        // (TS mutates inferenceDepths' returned map in place; the Kotlin
        //  port copies it into a fresh mutable map — same content, same
        //  insertion order.)
        val depthsMap = LinkedHashMap(
            inferenceDepths(nodes.filter { !it.id.startsWith(IMP_ID_PREFIX) }, depthEdges),
        )
        depthsComputed = depthsMap
        val anchored = LinkedHashSet<String>()
        options.impLinks?.let { impLinks ->
            for (link in impLinks) {
                val conclusionDepth = depthsMap[link.conclusion]
                if (conclusionDepth == null || link.premises.isEmpty()) continue
                var highest = Double.NEGATIVE_INFINITY
                var complete = true
                for (premise in link.premises) {
                    val d = depthsMap[premise]
                    if (d == null) {
                        complete = false
                        break
                    }
                    if (d > highest) highest = d
                }
                if (!complete) continue
                depthsMap[link.id] = (highest + conclusionDepth) / 2
                anchored.add(link.id)
            }
        }
        orphan = UByteArray(nodes.size)
        for ((i, n) in nodes.withIndex()) {
            // IMP nodes with a midpoint anchor are STRUCTURED (they sit on
            // their half-row); unlinked arg_ ids keep the orphan exemption.
            if (n.id !in connected && !(n.id.startsWith(IMP_ID_PREFIX) && n.id in anchored)) {
                orphan!![i] = 1u
            }
        }
    }

    val g = options.gravity
    if (g != null && mode == DepthAnchorMode.OFF) {
        sim.force("x", XForce(g.x, g.strength))
        sim.force("y", YForce(g.y, g.strength))
    } else if (g != null) {
        // Mode-projected gravity, EXACTLY d3's forceX/forceY math
        // (restoring force x strength x alpha). VERTICAL (owner,
        // 2026-09-30 physics follow-up): the central pole is
        // horizontal-ONLY for EVERY node — structured (the depth force
        // owns y) and orphan/imp alike (an unstructured node has no row
        // to sit on and no pole to sag toward; its y is free). RADIAL:
        // orphans keep the full regular pull; structured nodes get nothing
        // (the rings own the radius).
        val gravity = g
        val orphanMask = orphan!!
        sim.force("gravity", ClosureForce { alpha ->
            for (i in nodes.indices) {
                val n = nodes[i]
                if (mode == DepthAnchorMode.VERTICAL) {
                    n.vx = n.vx + (gravity.x - n.x) * gravity.strength * alpha
                } else if (orphanMask[i].toInt() != 0) {
                    n.vx = n.vx + (gravity.x - n.x) * gravity.strength * alpha
                    n.vy = n.vy + (gravity.y - n.y) * gravity.strength * alpha
                }
                // radial + structured: nothing — the rings own the radius.
            }
        })
    }

    // Cluster centroid pull: the membership index is resolved ONCE (nodes
    // don't change clusters mid-sim); each tick is two allocation-free
    // O(n) passes (sum, then pull). Singletons (<2 members) skip themselves.
    val cp = options.clusterPull
    if (cp != null && cp.strength > 0 && cp.clusters.isNotEmpty()) {
        val clusterIdx = LinkedHashMap<String, Int>()
        cp.clusters.forEachIndexed { i, c ->
            for (id in c.members) clusterIdx[id] = i
        }
        val nodeCluster = nodes.map { clusterIdx[it.id] ?: -1 }
        val k = cp.clusters.size
        val sumX = DoubleArray(k)
        val sumY = DoubleArray(k)
        val cnt = DoubleArray(k)
        val strength = cp.strength
        // The cluster centroid pull also respects the depth mode: vertical
        // -> x-only (the depth force owns y); radial -> tangential only
        // (the radial component would drag members off their rings; the
        // tangential component still tightens each cluster's angular
        // spread, which is all clustering needs to do there).
        val ringCx = options.depthAnchor?.center?.x ?: 0.0
        val ringCy = options.depthAnchor?.center?.y ?: 0.0
        sim.force("clusterPull", ClosureForce { alpha ->
            sumX.fill(0.0)
            sumY.fill(0.0)
            cnt.fill(0.0)
            for (i in nodes.indices) {
                val ci = nodeCluster[i]
                if (ci < 0) continue
                val n = nodes[i]
                sumX[ci] = sumX[ci] + n.x
                sumY[ci] = sumY[ci] + n.y
                cnt[ci] = cnt[ci] + 1
            }
            for (i in nodes.indices) {
                val ci = nodeCluster[i]
                if (ci < 0 || cnt[ci] < 2) continue
                val n = nodes[i]
                val px = n.x
                val py = n.y
                val ux = sumX[ci] / cnt[ci] - px
                val uy = sumY[ci] / cnt[ci] - py
                if (orphan != null && orphan!![i].toInt() != 0) {
                    // Orphans: full regular-view pull (see the ORPHAN RULE above).
                    n.vx = n.vx + ux * strength * alpha
                    n.vy = n.vy + uy * strength * alpha
                } else if (mode == DepthAnchorMode.VERTICAL) {
                    n.vx = n.vx + ux * strength * alpha
                } else if (mode == DepthAnchorMode.RADIAL) {
                    val rx = px - ringCx
                    val ry = py - ringCy
                    val r = hypot(rx, ry)
                    if (r > 1e-9) {
                        // Tangential component: u - (u.rHat)rHat
                        val dot = (ux * rx + uy * ry) / (r * r)
                        n.vx = n.vx + (ux - dot * rx) * strength * alpha
                        n.vy = n.vy + (uy - dot * ry) * strength * alpha
                    }
                } else {
                    n.vx = n.vx + ux * strength * alpha
                    n.vy = n.vy + uy * strength * alpha
                }
            }
        })
    }

    // ── Inference-depth anchoring ────────────────────────────────────────
    // The rank is COMPUTED (not simulated): per-node target scalar derived
    // from inferenceDepths, then one O(n) pull pass per tick. Soft knob —
    // high strength approaches pinned rows/rings while low strength leaves
    // organic sag.
    val da = options.depthAnchor
    if (da != null && da.mode != DepthAnchorMode.OFF && da.strength > 0) {
        // The rank map (propositions + imp midpoint anchors) was computed
        // with the orphan mask above — one pass, shared.
        val depths = depthsComputed!!
        val strength = da.strength
        val spacing = da.spacing
        val c = da.center ?: Position(0.0, 0.0)
        val orphanMask = orphan // ORPHAN RULE: depth skips unstructured nodes
        if (da.mode == DepthAnchorMode.VERTICAL) {
            val baseY = c.y
            sim.force("depth", ClosureForce { alpha ->
                for (i in nodes.indices) {
                    if (orphanMask != null && orphanMask[i].toInt() != 0) continue
                    val n = nodes[i]
                    val targetY = baseY - (depths[n.id] ?: 0.0) * spacing
                    n.vy = n.vy + (targetY - n.y) * strength * alpha
                }
            })
        } else {
            val baseR = da.baseRadius ?: 0.0
            val cx0 = c.x
            val cy0 = c.y
            sim.force("depth", ClosureForce { alpha ->
                for (i in nodes.indices) {
                    if (orphanMask != null && orphanMask[i].toInt() != 0) continue
                    val n = nodes[i]
                    val dx = n.x - cx0
                    val dy = n.y - cy0
                    // Degenerate direction at the exact ring center: nudge
                    // outward on a deterministic axis.
                    val r = hypot(dx, dy)
                    val ux = if (r > 1e-9) dx / r else 1.0
                    val uy = if (r > 1e-9) dy / r else 0.0
                    val target = baseR + (depths[n.id] ?: 0.0) * spacing
                    val mag = (target - r) * strength * alpha
                    n.vx = n.vx + ux * mag
                    n.vy = n.vy + uy * mag
                }
            })
        }
    }
    return sim
}

data class IncrementalLayoutOptions(
    /** Manual ticks for the settle (default 300 — d3's anneal to alphaMin). */
    val ticks: Int? = null,

    /** Per-tick anchor re-blend (default 0.85; 1 = fully pinned). */
    val anchorRetention: Double? = null,

    /** Center-of-mass gravity strength override (tuning/A-B experiments;
     *  defaults to the internal bootstrap/incremental constants). */
    val gravityStrength: Double? = null,

    /** Cluster partition (Louvain output shape). Supplied by callers so
     *  this module stays louvain-free; absent = no cluster pull. */
    val clusters: List<ClusterPartition>? = null,

    /** Cluster centroid pull strength (default CLUSTER_PULL_STRENGTH). */
    val clusterPullStrength: Double? = null,

    /** Inference-depth anchoring (see DepthAnchor). center defaults to
     *  the anchored core's centroid. */
    val depthAnchor: DepthAnchor? = null,

    /** The LOGICAL edge list for the depth pass (see SimOptions). */
    val logicalEdges: List<LayoutEdge>? = null,

    /** The imp chain linkage for the midpoint anchor (see SimOptions). */
    val impLinks: List<ImpLink>? = null,
)

/**
 * One incremental settle. `nodes`/`edges` describe the CURRENT graph;
 * `previous` is the positions ledger (empty on the very first settle —
 * then this degrades to a seeded-scatter bootstrap). Returns positions
 * for EVERY node in `nodes`.
 */
fun incrementalLayout(
    nodes: List<GraphNode>,
    edges: List<LayoutEdge>,
    previous: Map<String, Position>,
    options: IncrementalLayoutOptions = IncrementalLayoutOptions(),
): Map<String, Position> {
    val ticks = options.ticks ?: 300
    val retention = options.anchorRetention ?: ANCHOR_RETENTION

    // Anchors: the warm-start set (the previous rest state).
    val anchors = LinkedHashMap<String, Position>()
    for (node in nodes) {
        val prev = previous[node.id]
        if (prev != null) anchors[node.id] = Position(prev.x, prev.y)
    }

    // The anchored core's bounding box + centroid, for rim seeds.
    var minX = Double.POSITIVE_INFINITY
    var maxX = Double.NEGATIVE_INFINITY
    var minY = Double.POSITIVE_INFINITY
    var maxY = Double.NEGATIVE_INFINITY
    var cx = 0.0
    var cy = 0.0
    for (a in anchors.values) {
        minX = min(minX, a.x)
        maxX = max(maxX, a.x)
        minY = min(minY, a.y)
        maxY = max(maxY, a.y)
        cx += a.x
        cy += a.y
    }
    val hasCore = anchors.isNotEmpty()
    if (hasCore) {
        cx /= anchors.size
        cy /= anchors.size
    }
    val coreRadius = if (hasCore) max(maxX - minX, maxY - minY) / 2 else 1.0

    // Adjacency for neighbor seeding (undirected: edges include assertions).
    val adjacency = LinkedHashMap<String, MutableList<String>>()
    fun linkTo(a: String, b: String) {
        if (a == b) return
        adjacency.getOrPut(a) { mutableListOf() }.add(b)
    }
    for (e in edges) {
        linkTo(e.from, e.to)
        linkTo(e.to, e.from)
    }

    // The rim radius derives from the CONNECTED core's mean radius — orphans
    // never inflate it (a max-span-based radius feeds back: each batch's
    // rim pushes the next batch's rim farther out, and the layout runs
    // away). 1.7x matches the density the FA2-era settle produced
    // (orphan mean r ~338 vs connected ~194).
    var rimRadius = 0.0
    var connectedAnchored = 0
    for ((id, a) in anchors) {
        if (adjacency[id].isNullOrEmpty()) continue
        connectedAnchored++
        rimRadius += hypot(a.x - cx, a.y - cy)
    }
    if (connectedAnchored > 0) rimRadius = (rimRadius / connectedAnchored) * 1.7
    else if (hasCore) rimRadius = coreRadius * 1.15 // no connected anchors yet: bbox fallback
    rimRadius += 4

    // Seed every node.
    val simNodes = nodes.map { node ->
        val rand = seededRandom(node.id)
        val anchor = anchors[node.id]
        var x: Double
        var y: Double
        if (anchor != null) {
            // Warm start: resume from the previous rest position.
            x = anchor.x
            y = anchor.y
        } else {
            // New node: seed near its positioned neighbors (the cluster it
            // arrived with), else on the rim outside the core, else scatter.
            var sx = 0.0
            var sy = 0.0
            var found = 0
            for (nbr in adjacency[node.id] ?: emptyList()) {
                val na = anchors[nbr]
                if (na != null) {
                    sx += na.x
                    sy += na.y
                    found++
                }
            }
            if (found > 0) {
                x = sx / found + (rand() - 0.5) * 8
                y = sy / found + (rand() - 0.5) * 8
            } else if (hasCore) {
                val angle = rand() * PI * 2
                val radius = rimRadius + rand() * 8
                x = cx + cos(angle) * radius
                y = cy + sin(angle) * radius
                // An orphan's intended rest spot IS the rim seed: anchor it
                // there so gravity cannot sink it into the core. (A later
                // batch linking it to the graph pulls it in naturally —
                // but then it also has a previous position, and its anchor
                // becomes that previous position, exactly like any node.)
                anchors[node.id] = Position(x, y)
            } else {
                // Bootstrap: the classic seeded scatter.
                x = (rand() - 0.5) * 100
                y = (rand() - 0.5) * 100
            }
        }
        // d3 is fine with coincident seeds (no division), but nudge exact
        // overlaps of a brand-new node onto its only neighbor anyway.
        if (x == 0.0 && y == 0.0) x = 0.5
        LayoutNode(node.id, x, y)
    }

    val sim = createGraphSimulation(
        simNodes,
        edges,
        SimOptions(
            gravity = Gravity(
                x = cx,
                y = cy,
                strength = options.gravityStrength
                    ?: if (hasCore) INCREMENTAL_GRAVITY else BOOTSTRAP_GRAVITY,
            ),
            clusterPull = options.clusters?.let {
                ClusterPull(it, options.clusterPullStrength ?: CLUSTER_PULL_STRENGTH)
            },
            depthAnchor = if (options.depthAnchor != null && options.depthAnchor.mode != DepthAnchorMode.OFF) {
                options.depthAnchor.copy(center = options.depthAnchor.center ?: Position(cx, cy))
            } else {
                options.depthAnchor
            },
            logicalEdges = options.logicalEdges,
            impLinks = options.impLinks,
        ),
    )
    val dMode = options.depthAnchor?.mode ?: DepthAnchorMode.OFF
    val dCenter = options.depthAnchor?.center ?: Position(cx, cy)
    val byId = simNodes.associateBy { it.id }
    for (i in 0 until ticks) {
        sim.tick()
        // Anchor re-blend (position space, alpha-independent — see the
        // ANCHOR_RETENTION note). Pinned nodes (fx/fy) are left to d3.
        // DEPTH-MODE PROJECTION: the re-blend preserves the user's
        // arrangement in the FREE dimension only — x in vertical mode, the
        // angle in radial mode — because the depth force owns the
        // constrained dimension (a node's level/ring is meaning, not
        // memory). Off-mode: full 2D blend as before.
        if (hasCore && retention < 1) {
            for ((id, a) in anchors) {
                val n = byId[id] ?: continue
                if (n.fx != null || n.fy != null) continue
                val x = n.x
                val y = n.y
                when (dMode) {
                    DepthAnchorMode.VERTICAL -> {
                        n.x = a.x + (x - a.x) * retention
                    }
                    DepthAnchorMode.RADIAL -> {
                        val rx = x - dCenter.x
                        val ry = y - dCenter.y
                        val r = hypot(rx, ry)
                        val ax = a.x - dCenter.x
                        val ay = a.y - dCenter.y
                        val ar = hypot(ax, ay)
                        if (r > 1e-9 && ar > 1e-9) {
                            val theta = atan2(ry, rx)
                            val thetaA = atan2(ay, ax)
                            val blended = thetaA +
                                atan2(sin(theta - thetaA), cos(theta - thetaA)) * retention
                            n.x = dCenter.x + r * cos(blended)
                            n.y = dCenter.y + r * sin(blended)
                        }
                    }
                    DepthAnchorMode.OFF -> {
                        n.x = a.x + (x - a.x) * retention
                        n.y = a.y + (y - a.y) * retention
                    }
                }
            }
        }
    }

    val out = LinkedHashMap<String, Position>()
    for (n in simNodes) out[n.id] = Position(n.x, n.y)
    return out
}
