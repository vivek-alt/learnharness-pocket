package ai.learnharness.core.render

import ai.learnharness.core.layout.CHARGE_STRENGTH
import ai.learnharness.core.layout.CLUSTER_PULL_STRENGTH
import ai.learnharness.core.layout.DepthAnchorMode
import ai.learnharness.core.layout.INCREMENTAL_GRAVITY
import ai.learnharness.core.layout.LINK_DISTANCE
import ai.learnharness.core.serial.nested
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.round

/**
 * Graph render settings: the shape, the defaults, the sanitizer, and the
 * slider mapping (log-scaled, default-centered) — shared by the client
 * (components/graph-canvas.ts, graph-view.tsx), the server store
 * (src/store/render-settings.ts, which persists them to
 * data/render-settings.json), and the API route.
 *
 * This module is pure: no DOM, no d3, no node APIs — safe everywhere.
 *
 * Settings are server-persisted (render-settings.json); the localStorage
 * era is over. Whatever arrives from disk or the network is passed
 * through sanitizeRenderSettings before use — never trusted raw.
 *
 * SIZE SEMANTICS (2026-09-15 pivot): nodeSize, labelSize, arrowLength and
 * regions.dilation are WORLD UNITS — the same law as the physics
 * spacings. The world scale is canonical: identical settings render
 * identically at any graph size, at any zoom. (They were "screen px at
 * fit zoom" before, which made node sizes a function of graph extent —
 * the small-graph bug.)
 *
 * SLIDER LADDERS (2026-09-17, user-directed): every NON-physics knob moves
 * on a hand-authored 11-stop ladder — the classic two-per-octave
 * nice-number series (x1.5 / x1.33 alternation: ...1, 1.5, 2, 3, 4, 6,
 * 8, 12...) — with the DEFAULT dead-center at position 50 (slider step
 * 10, one stop per detent). A knob's possible values ARE the ladder, the
 * sanitizer snaps any incoming value to the nearest entry, and
 * out-of-range snaps to the end. Physics keeps the fine-grained log
 * sliders (user: "very fine tunable... good as they are").
 *
 * PORTING NOTE: the physics defaults and [DepthAnchorMode] come from the
 * layout port (ai.learnharness.core.layout): top-level
 * `CHARGE_STRENGTH`/`LINK_DISTANCE`/`INCREMENTAL_GRAVITY`/
 * `CLUSTER_PULL_STRENGTH` constants and `@Serializable enum class
 * DepthAnchorMode { @SerialName("off") OFF, @SerialName("vertical")
 * VERTICAL, @SerialName("radial") RADIAL }`. The `.toDouble()` calls
 * below compile whether those constants are ported as Int or Double.
 */

@Serializable
data class GraphRenderSettings(
    /**
     * Semantic stamp for the size-unit pivot (2026-09-15): "world" =
     * nodeSize/labelSize/arrowLength/regions.dilation are WORLD units;
     * absent = the old "screen px at fit zoom" semantics — the sanitizer
     * resets those four fields (their meaning changed, not their
     * magnitude) and keeps everything else.
     */
    val sizeUnits: String,
    val nodeSize: Double,
    val edgeWidth: Double,
    val arrowLength: Double,
    /** Camera-ratio threshold for node labels (see module doc). */
    val labelZoom: Double,
    /** Node + hover label font size, WORLD units (scales with camera). */
    val labelSize: Double,
    /** Toggle for the cluster region labels (hulls always draw). */
    val clusterLabels: Boolean,
    /** Cluster label font size, px on screen (camera-compensated —
     *  constant at any zoom, unlike labelSize which scales with the
     *  graph). Defaults to the old REGION_LABEL_SIZE constant (14). */
    val clusterLabelSize: Double,
    /** Region rendering (the blurred cluster tints). Server-persisted
     *  since 2026-09-13 (user request) — was session-only dev state. */
    val regions: RegionTuning,
    /** Live-sim physics + inference-depth anchoring. Server-persisted
     *  since 2026-09-13 (user request) — was session-only dev state. */
    val physics: PhysicsTuning,
)

private fun clamp(v: Double, min: Double, max: Double): Double = v.coerceIn(min, max)

/** A finite JSON NUMBER field (strict: string primitives do not count —
 *  TS `typeof v === "number" && Number.isFinite(v)`); null otherwise. */
private fun JsonElement?.num(field: String): Double? =
    (this as? JsonObject)?.get(field)?.jsonPrimitive
        ?.takeIf { !it.isString }
        ?.content
        ?.toDoubleOrNull()
        ?.takeIf { it.isFinite() }

/** A strict JSON STRING field (only string primitives — TS `typeof v ===
 *  "string"`); null otherwise. */
private fun JsonElement?.str(field: String): String? =
    (this as? JsonObject)?.get(field)?.jsonPrimitive?.takeIf { it.isString }?.content

/** A strict JSON BOOLEAN field (only boolean primitives — TS `typeof v
 *  === "boolean"`); null otherwise. */
private fun JsonElement?.boolean(field: String): Boolean? {
    val p = (this as? JsonObject)?.get(field)?.jsonPrimitive ?: return null
    return if (p.isString) null else p.content.toBooleanStrictOrNull()
}

/** Ladder knob: any finite value snaps to the nearest ladder entry (ties
 *  break low); non-numbers fall back to the default (dead-center anyway). */
private fun ladd(v: Double?, ladder: List<Double>, dflt: Double): Double =
    v?.let { snapToLadder(it, ladder) } ?: dflt

/**
 * Coerce arbitrary JSON (server file, network body, localStorage
 * leftovers) into valid settings: missing keys fall back to defaults,
 * out-of-range values clamp, wrong types reset. Never throws.
 */
fun sanitizeRenderSettings(raw: JsonElement?): GraphRenderSettings {
    // The size-unit pivot (2026-09-15): pre-"world" files stored sizes in
    // "screen px at fit zoom" — a unit whose meaning depended on the
    // graph's own extent (THE small-graph bug). Those values cannot be
    // carried into world units honestly, so they reset to defaults; the
    // reference default IS the old tuned look expressed in world units.
    val legacySizes = raw.str("sizeUnits") != "world"
    return GraphRenderSettings(
        sizeUnits = "world",
        nodeSize = if (legacySizes) DEFAULT_RENDER_SETTINGS.nodeSize else ladd(raw.num("nodeSize"), NODE_SIZE_LADDER, DEFAULT_RENDER_SETTINGS.nodeSize),
        edgeWidth = ladd(raw.num("edgeWidth"), EDGE_WIDTH_LADDER, DEFAULT_RENDER_SETTINGS.edgeWidth),
        arrowLength = if (legacySizes) DEFAULT_RENDER_SETTINGS.arrowLength else ladd(raw.num("arrowLength"), ARROW_LENGTH_LADDER, DEFAULT_RENDER_SETTINGS.arrowLength),
        labelZoom = ladd(raw.num("labelZoom"), LABEL_ZOOM_LADDER, DEFAULT_RENDER_SETTINGS.labelZoom),
        labelSize = if (legacySizes) DEFAULT_RENDER_SETTINGS.labelSize else ladd(raw.num("labelSize"), LABEL_SIZE_LADDER, DEFAULT_RENDER_SETTINGS.labelSize),
        clusterLabels = raw.boolean("clusterLabels") ?: DEFAULT_RENDER_SETTINGS.clusterLabels,
        clusterLabelSize = ladd(raw.num("clusterLabelSize"), CLUSTER_LABEL_SIZE_LADDER, DEFAULT_RENDER_SETTINGS.clusterLabelSize),
        // Nested sections (2026-09-13): old files lack them → defaults.
        // Legacy files also reset regions.dilation (its units changed with
        // the pivot); the rest of the section's semantics are untouched.
        regions = if (legacySizes) {
            sanitizeRegionTuning(raw.nested("regions")).copy(dilation = DEFAULT_REGION_TUNING.dilation)
        } else {
            sanitizeRegionTuning(raw.nested("regions"))
        },
        physics = sanitizePhysicsTuning(raw.nested("physics")),
    )
}

// ─── Region + physics tuning (moved from the renderer, 2026-09-13) ─────────────
//
// The renderer's region/physics controls became USER-FACING persisted
// settings: one shape + one sanitizer in core, consumed by the settings
// store, the panel, and the renderer's setRegionTuning/setPhysicsTuning.
// Every clamp below is a SWEEP-VALIDATED safe range (2026-09-13, real
// graph, renderer's exact sim): each field at both range ends AND all
// four range corners settles cleanly — no NaN, no explosion
// (linkStrength ≥ 8 explodes the layout, 5 wobbles; cap 4), no
// non-settle (velocityDecay 0 never damps; floor 0.1), no 3x sprawl
// (gravity 0 / charge -1000 excluded). 2026-09-17: CHARGE_RANGE narrowed
// to [120, 480] around the new −240 default — strictly inside the
// validated [30, 480], so every corner stays sweep-safe.

/** Region rendering knobs (the blurred cluster tints). */
@Serializable
data class RegionTuning(
    /** Dilation half-width of the round-cap edge strokes, WORLD units
     *  (the expansion of the cluster skeleton). */
    val dilation: Double,
    /** Region softness: the blur's reach, WORLD units (3 box-blur passes
     *  ≈ Gaussian). The 2026-09-15 world-unit pivot ended the bitmap-px
     *  era — the old reach scaled with the graph's span (blur × span /
     *  bitmap), so the same value read 6× softer on a 338-node graph
     *  than on a 13-node one. Now the reach is canonical like dilation. */
    val blur: Double,
    /** Max bitmap dimension (cell = worldSpan / this). Fixed set: see
     *  REGION_BITMAP_OPTIONS (dropdown in the panel). */
    val bitmap: Int,
    /** Region alpha, applied ONCE after the blur (dilate at full opacity
     *  → blur → scale). Constant interior, soft edges; overlaps of any
     *  count never stack (DECIDED 2026-09-14 — per-stroke alpha
     *  accumulated through source-over and double-counted orphans). */
    val edgeAlpha: Double,
    /** THE off switch (user 2026-09-15): false = the renderer never runs
     *  the region build — no splat, no blur, no readback, no bitmap
     *  allocation, no blit. Compute skipped, not just paint hidden.
     *  Cluster labels are decoupled and follow `clusterLabels`. */
    val enabled: Boolean,
)

val REGION_BITMAP_OPTIONS: List<Int> = listOf(128, 192, 256, 384, 512)

val DEFAULT_REGION_TUNING: RegionTuning = RegionTuning(
    dilation = 20.0,
    // New default 40 (owner, 2026-10-07): softer, wider region tints.
    blur = 40.0,
    bitmap = 256,
    edgeAlpha = 0.2,
    enabled = true,
)

/** Nearest member of a fixed option set (dropdowns have no free values). */
private fun snapToOption(value: Double, options: List<Int>): Int =
    options.fold(options.first()) { best, o -> if (abs(o - value) < abs(best - value)) o else best }

/**
 * Clamp/validate a region tuning. `bitmap` snaps to the nearest allowed
 * option (a fixed set — dropdown, not a free number).
 */
fun sanitizeRegionTuning(input: JsonElement?): RegionTuning {
    val d = DEFAULT_REGION_TUNING
    val bitmap = input.num("bitmap") ?: d.bitmap.toDouble()
    return RegionTuning(
        dilation = ladd(input.num("dilation"), REGION_DILATION_LADDER, d.dilation),
        blur = ladd(input.num("blur"), REGION_BLUR_LADDER, d.blur),
        bitmap = snapToOption(bitmap, REGION_BITMAP_OPTIONS),
        edgeAlpha = ladd(input.num("edgeAlpha"), REGION_EDGE_ALPHA_LADDER, d.edgeAlpha),
        // Old persisted files predate the switch: missing → on (the look
        // users tuned); only an explicit false turns regions off.
        enabled = input.boolean("enabled") ?: true,
    )
}

/**
 * Live-sim physics controls (user-facing since 2026-09-13): every value
 * feeds createGraphSimulation — the SAME engine the server settle runs —
 * so tuning the feel changes exactly what a drag relaxes toward.
 */
@Serializable
data class PhysicsTuning(
    /** Node repulsion (d3 charge, negative = push apart). */
    val chargeStrength: Double,
    /** Edge attraction: link-spring stiffness multiplier (1 = d3 default). */
    val linkStrength: Double,
    /** Link spring rest length (world units). */
    val linkDistance: Double,
    /** Central pull toward the graph centroid. */
    val gravity: Double,
    /** Per-cluster pull toward the cluster centroid. 0 = off. */
    val clusterPull: Double,
    /** Per-tick velocity damping (d3 default 0.4). */
    val velocityDecay: Double,
    /** Inference-depth anchoring mode (see DepthAnchor in core). */
    val depthMode: DepthAnchorMode,
    /** Depth-anchor pull strength. */
    val depthStrength: Double,
    /** Spacing between inference levels (world units). */
    val depthSpacing: Double,
    /** Inner ring radius, radial mode (world units). */
    val depthBaseRadius: Double,
)

val DEFAULT_PHYSICS_TUNING: PhysicsTuning = PhysicsTuning(
    chargeStrength = CHARGE_STRENGTH.toDouble(),
    linkStrength = 1.0,
    linkDistance = LINK_DISTANCE.toDouble(),
    gravity = INCREMENTAL_GRAVITY.toDouble(),
    clusterPull = CLUSTER_PULL_STRENGTH.toDouble(),
    velocityDecay = 0.4,
    depthMode = DepthAnchorMode.OFF,
    // 0.8 by sweep on the real graph: 215/216 arrows read upward with
    // organic sag (mean |dev| from level ~34u at spacing 60); 1.5 gives
    // crisp rows (dev ~18) if the promoted default wants them.
    depthStrength = 0.8,
    depthSpacing = 60.0,
    depthBaseRadius = 220.0,
)

/** Clamp anything into a usable tuning (sliders/JSON can be empty/NaN). */
fun sanitizePhysicsTuning(input: JsonElement?): PhysicsTuning {
    val d = DEFAULT_PHYSICS_TUNING
    fun num(field: String, fallback: Double): Double = input.num(field) ?: fallback
    return PhysicsTuning(
        chargeStrength = clamp(num("chargeStrength", d.chargeStrength), CHARGE_RANGE.min, CHARGE_RANGE.max),
        linkStrength = clamp(num("linkStrength", d.linkStrength), LINK_STRENGTH_RANGE.min, LINK_STRENGTH_RANGE.max),
        linkDistance = clamp(num("linkDistance", d.linkDistance), LINK_DISTANCE_RANGE.min, LINK_DISTANCE_RANGE.max),
        gravity = clamp(num("gravity", d.gravity), GRAVITY_RANGE.min, GRAVITY_RANGE.max),
        clusterPull = clamp(num("clusterPull", d.clusterPull), 0.0, CLUSTER_PULL_RANGE.max),
        velocityDecay = clamp(num("velocityDecay", d.velocityDecay), VELOCITY_DECAY_RANGE.min, VELOCITY_DECAY_RANGE.max),
        depthMode = when (input.str("depthMode")) {
            "vertical" -> DepthAnchorMode.VERTICAL
            "radial" -> DepthAnchorMode.RADIAL
            else -> DepthAnchorMode.OFF
        },
        depthStrength = clamp(num("depthStrength", d.depthStrength), DEPTH_STRENGTH_RANGE.min, DEPTH_STRENGTH_RANGE.max),
        depthSpacing = clamp(num("depthSpacing", d.depthSpacing), DEPTH_SPACING_RANGE.min, DEPTH_SPACING_RANGE.max),
        depthBaseRadius = clamp(num("depthBaseRadius", d.depthBaseRadius), DEPTH_BASE_RADIUS_RANGE.min, DEPTH_BASE_RADIUS_RANGE.max),
    )
}

// Sizes are WORLD UNITS (the 2026-09-15 pivot — see the ranges block
// below for the full story): the world scale is canonical, identical
// settings render identically at any graph size. The values are the
// 2026-09-13 re-tune (2px at fit on the reference graph) ÷ its kFit 0.69.
// The 2026-09-17 bake: the user's live-tuned values (tuned against the
// real graph after the world-unit pivot), each dead-center on its ladder.
val DEFAULT_RENDER_SETTINGS: GraphRenderSettings = GraphRenderSettings(
    sizeUnits = "world",
    nodeSize = 2.0,
    edgeWidth = 1.0,
    arrowLength = 2.0,
    // New default 0.5 — displays as 1× on the slider (owner, 2026-10-07:
    // "labels until zoom default one" — the owner speaks in display
    // values, and the display is ratio/0.5). Labels once zoomed past fit.
    labelZoom = 0.5,
    labelSize = 3.0,
    clusterLabels = true,
    clusterLabelSize = 14.0,
    regions = DEFAULT_REGION_TUNING,
    physics = DEFAULT_PHYSICS_TUNING,
)

// ─── The slider ladders (2026-09-17) ─────────────────────────────────────────
//
// Non-physics knobs move on hand-authored 11-stop ladders — the classic
// two-per-octave nice-number series (x1.5 / x1.33 alternation: quarter
// and half steps at the low end, integers above) — with the DEFAULT
// dead-center at index 5 / slider position 50. The slider steps by 10:
// one stop per detent, 21 positions → 11 values, all integers or clean
// fractions. The sanitizer snaps ANY incoming value to the nearest
// entry, so stored files can never hold (or render)
// 2.18137...977-style artifacts.

// Each ladder is authored around its DEFAULT at index 5: five stops down,
// five up, following the x1.5 / x4-3 alternation where it lands clean
// (powers of two at the floors where the series would go fractional).
val NODE_SIZE_LADDER: List<Double> = listOf(0.25, 0.5, 0.75, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0, 8.0, 12.0)
val EDGE_WIDTH_LADDER: List<Double> = listOf(0.1, 0.2, 0.4, 0.6, 0.8, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0)
val ARROW_LENGTH_LADDER: List<Double> = listOf(0.25, 0.5, 0.75, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0, 8.0, 12.0)
val LABEL_SIZE_LADDER: List<Double> = listOf(0.5, 0.75, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0, 8.0, 12.0, 16.0)
// Screen px at any zoom (drawn at size / k). 14 = the old REGION_LABEL_SIZE.
val CLUSTER_LABEL_SIZE_LADDER: List<Double> = listOf(7.0, 8.0, 9.0, 10.0, 12.0, 14.0, 16.0, 18.0, 20.0, 24.0, 28.0)
// Camera-ratio gates; the DISPLAY ladder reads 1.5×, 2×, 3×, 4×, 6×, 8×,
// 12×, 16×, 24×, 32×, 48× (labelZoomDisplay) with the user's tuned 8×
// (ratio 4) dead-center — it used to sit at the very end of the axis.
// Re-centered on the new default (owner, 2026-10-07): display 1× (ratio
// 0.5) sits dead-center; the upper stops keep the old familiar run, the
// lower stops go finer where the default now lives. Old stored values
// snap to the nearest stop (4 → 3, 24 → 3, 0.75 → 0.75).
val LABEL_ZOOM_LADDER: List<Double> = listOf(0.125, 0.175, 0.25, 0.35, 0.45, 0.5, 0.75, 1.0, 1.5, 2.0, 3.0)

// ─── Region + physics slider ranges ──────────────────────────────────────────
//
// Same laws as the size sliders: log-scaled, DEFAULT AT 50 (each default
// is the geometric mean of its ends), coarse 5-step tracks. Signed/zeroed
// fields get special treatment:
//   chargeStrength is NEGATIVE — the slider maps |charge| and displays
//   "-x"; clusterPull has an OFF zone — position 0 is exactly 0 (see
//   toOffSliderPosition), the log range starts one step in. Blur used to
//   have one too; it's a dropdown since 2026-09-13 (non-integers broke).

val REGION_DILATION_LADDER: List<Double> = listOf(4.0, 5.0, 7.5, 10.0, 15.0, 20.0, 30.0, 40.0, 60.0, 80.0, 120.0) // world units
// Re-centered on the new default 40 (owner, 2026-10-07): min 10 per the
// owner's suggestion, the old ceiling 120 kept, and every old stop from
// 15 up survives (4/5/7.5 snap to 10).
val REGION_BLUR_LADDER: List<Double> = listOf(10.0, 15.0, 20.0, 25.0, 30.0, 40.0, 50.0, 60.0, 80.0, 100.0, 120.0) // world units
val REGION_EDGE_ALPHA_LADDER: List<Double> = listOf(0.025, 0.05, 0.075, 0.1, 0.15, 0.2, 0.3, 0.4, 0.6, 0.8, 1.0)

/** Inclusive clamp range (TS: `{ min, max } as const`). */
data class ValueRange(val min: Double, val max: Double)

val CHARGE_RANGE = ValueRange(-480.0, -120.0) // |gm| = 240 (2026-09-17: default −240, dead-center; a subrange of the sweep-validated [30, 480])
val LINK_STRENGTH_RANGE = ValueRange(0.25, 4.0) // gm = 1
val LINK_DISTANCE_RANGE = ValueRange(10.0, 160.0) // gm = 40
val GRAVITY_RANGE = ValueRange(0.03, 0.48) // gm = 0.12
val CLUSTER_PULL_RANGE = ValueRange(0.0225, 1.0) // gm = 0.15; 0 = off
val VELOCITY_DECAY_RANGE = ValueRange(0.18, 0.9) // gm ≈ 0.40
val DEPTH_STRENGTH_RANGE = ValueRange(0.2, 3.2) // gm = 0.8
val DEPTH_SPACING_RANGE = ValueRange(15.0, 240.0) // gm = 60
val DEPTH_BASE_RADIUS_RANGE = ValueRange(55.0, 880.0) // gm = 220

/** Nearest ladder entry (ties break LOW — deterministic). */
fun snapToLadder(value: Double, ladder: List<Double>): Double =
    ladder.fold(ladder.first()) { best, v -> if (abs(v - value) < abs(best - value)) v else best }

/** Ladder index of a value (nearest; ties break low) — the slider
 *  position is index × 10 (step-10 track, 11 stops, default at 50). */
fun ladderIndex(value: Double, ladder: List<Double>): Int {
    var best = 0
    for (i in 1 until ladder.size) {
        if (abs(ladder[i] - value) < abs(ladder[best] - value)) best = i
    }
    return best
}

/** Setting value → ladder slider position [0, 100]. */
fun toLadderPosition(value: Double, ladder: List<Double>): Double =
    ladderIndex(clampToLadder(value, ladder), ladder) * 10.0

/** Ladder slider position [0, 100] → setting value (the ladder entry). */
fun fromLadderPosition(position: Double, ladder: List<Double>): Double {
    // JS Math.round is half-UP; kotlin.math.round ties to even, which would
    // send the 45/55 midpoints to the wrong stop.
    val i = floor(position / 10 + 0.5).toInt().coerceIn(0, ladder.size - 1)
    return ladder[i]
}

/** Clamp a value into the ladder's span (no snapping — bounds only). */
private fun clampToLadder(value: Double, ladder: List<Double>): Double =
    clamp(value, ladder.first(), ladder.last())

/** Off-aware slider mapping (position 0 → value 0 = OFF; the log range
 *  starts one step in). Inverse of fromOffSliderPosition. */
fun toOffSliderPosition(value: Double, min: Double, max: Double): Double {
    if (value <= 0) return 0.0
    return toSliderPosition(value, min, max)
}

/** Off-aware slider mapping: position 0 → 0 (off), else log-scaled. */
fun fromOffSliderPosition(position: Double, min: Double, max: Double): Double {
    if (position <= 0) return 0.0
    return fromSliderPosition(position, min, max)
}

/** Setting value → slider position [0, 100] (log scale, default at 50). */
fun toSliderPosition(value: Double, min: Double, max: Double): Double {
    val v = clamp(value, min, max)
    val logSpan = ln(max / min)
    return (100 * ln(v / min)) / logSpan
}

/** Slider position [0, 100] → setting value (inverse of
 *  toSliderPosition). */
fun fromSliderPosition(position: Double, min: Double, max: Double): Double {
    val p = clamp(position, 0.0, 100.0) / 100
    val logSpan = ln(max / min)
    return min * exp(p * logSpan)
}

/** Display units for labelZoom: ABSOLUTE since 2026-09-17 (ratio / 0.5 —
 *  anchored to the historical pre-bake default, so "8×" keeps its
 *  meaning now that 4 IS the default; the old default-relative form
 *  would have relabeled the user's tuned 8× as "1×"). */
fun labelZoomDisplay(labelZoom: Double): String {
    // JS Math.round is half-UP (0.0625 → 0.13×, not ties-to-even 0.12×).
    val v = floor((labelZoom / 0.5) * 100 + 0.5) / 100
    // JS prints whole numbers without a decimal part ("8×"); Kotlin's
    // Double.toString would render "8.0" — drop the trailing ".0".
    return "${v.toString().removeSuffix(".0")}×"
}
