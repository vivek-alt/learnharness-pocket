package ai.learnharness.core.render

import ai.learnharness.core.layout.DepthAnchorMode
import ai.learnharness.core.serial.CoreJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.round
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/render-settings.test.ts` — the sanitizer, the
 * eleven-stop ladders, the physics log sliders, and the display unit.
 */
class RenderSettingsTest {

    private fun json(vararg pairs: Pair<String, JsonElement>): JsonElement =
        buildJsonObject { for ((key, value) in pairs) put(key, value) }

    private fun str(v: String) = JsonPrimitive(v)
    private fun num(v: Number) = JsonPrimitive(v)
    private fun bool(v: Boolean) = JsonPrimitive(v)

    // ─── sanitizeRenderSettings ────────────────────────────────────────────

    @Test
    fun garbageInGivesFullDefaultsOut() {
        assertEquals(DEFAULT_RENDER_SETTINGS, sanitizeRenderSettings(null))
        assertEquals(DEFAULT_RENDER_SETTINGS, sanitizeRenderSettings(JsonPrimitive("junk")))
        assertEquals(DEFAULT_RENDER_SETTINGS, sanitizeRenderSettings(JsonPrimitive(42)))
    }

    @Test
    fun partialInputGetsDefaultsForTheGaps() {
        val s = sanitizeRenderSettings(json("sizeUnits" to str("world"), "nodeSize" to num(6)))
        assertEquals(6.0, s.nodeSize)
        assertEquals(DEFAULT_RENDER_SETTINGS.edgeWidth, s.edgeWidth)
        assertEquals(DEFAULT_RENDER_SETTINGS.labelSize, s.labelSize)
        assertEquals(DEFAULT_RENDER_SETTINGS.labelZoom, s.labelZoom)
        assertEquals(DEFAULT_RENDER_SETTINGS.clusterLabels, s.clusterLabels)
        assertEquals(DEFAULT_RENDER_SETTINGS.clusterLabelSize, s.clusterLabelSize)
    }

    @Test
    fun outOfRangeValuesSnapToLadderEndsAndWrongTypesReset() {
        val s = sanitizeRenderSettings(
            json(
                "sizeUnits" to str("world"),
                "nodeSize" to num(999),
                "edgeWidth" to num(0),
                "arrowLength" to num(-5),
                "labelZoom" to num(100),
                "labelSize" to str("big"),
                "clusterLabels" to str("yes"),
                "clusterLabelSize" to str("huge"),
            ),
        )
        assertEquals(NODE_SIZE_LADDER.last(), s.nodeSize)
        assertEquals(EDGE_WIDTH_LADDER.first(), s.edgeWidth)
        assertEquals(ARROW_LENGTH_LADDER.first(), s.arrowLength)
        assertEquals(LABEL_ZOOM_LADDER.last(), s.labelZoom)
        assertEquals(DEFAULT_RENDER_SETTINGS.labelSize, s.labelSize, "NaN-safe reset")
        assertEquals(DEFAULT_RENDER_SETTINGS.clusterLabels, s.clusterLabels)
        assertEquals(DEFAULT_RENDER_SETTINGS.clusterLabelSize, s.clusterLabelSize, "NaN-safe reset")
    }

    @Test
    fun theLadderLawSnapsAnyFiniteValueToTheNearestStop() {
        assertEquals(2.0, snapToLadder(2.18, NODE_SIZE_LADDER))
        assertEquals(4.0, snapToLadder(3.9, NODE_SIZE_LADDER))
        assertEquals(0.75, snapToLadder(0.63, NODE_SIZE_LADDER), "0.63 is nearer 0.75 than 0.5")
        assertEquals(1.0, snapToLadder(1.25, NODE_SIZE_LADDER), "ties break low")
        assertEquals(
            20.0,
            sanitizeRenderSettings(json("sizeUnits" to str("world"), "clusterLabelSize" to num(21))).clusterLabelSize,
        )
    }

    @Test
    fun clusterLabelSizeSnapsToItsOwnLadder() {
        assertEquals(
            CLUSTER_LABEL_SIZE_LADDER[ladderIndex(14.0, CLUSTER_LABEL_SIZE_LADDER)],
            DEFAULT_RENDER_SETTINGS.clusterLabelSize,
        )
        assertEquals(
            CLUSTER_LABEL_SIZE_LADDER.last(),
            sanitizeRenderSettings(json("sizeUnits" to str("world"), "clusterLabelSize" to num(999))).clusterLabelSize,
        )
        assertEquals(
            CLUSTER_LABEL_SIZE_LADDER.first(),
            sanitizeRenderSettings(json("sizeUnits" to str("world"), "clusterLabelSize" to num(1))).clusterLabelSize,
        )
    }

    @Test
    fun theLowEndsAcceptSmallSizesAtTheLadderFloors() {
        val s = sanitizeRenderSettings(
            json(
                "sizeUnits" to str("world"),
                "nodeSize" to num(0.3),
                "edgeWidth" to num(0.1),
                "arrowLength" to num(0.2),
                "labelSize" to num(0.3),
            ),
        )
        assertEquals(0.25, s.nodeSize)
        assertEquals(0.1, s.edgeWidth)
        assertEquals(0.25, s.arrowLength)
        assertEquals(0.5, s.labelSize)
    }

    @Test
    fun aFullyValidObjectPassesThroughUnchanged() {
        val valid = GraphRenderSettings(
            sizeUnits = "world",
            nodeSize = 4.0,
            edgeWidth = 2.0,
            arrowLength = 3.0,
            labelZoom = 2.0,
            labelSize = 4.0,
            clusterLabels = false,
            clusterLabelSize = 20.0,
            regions = DEFAULT_REGION_TUNING,
            physics = DEFAULT_PHYSICS_TUNING,
        )
        assertEquals(valid, sanitizeRenderSettings(CoreJson.json.encodeToJsonElement(GraphRenderSettings.serializer(), valid)))
    }

    @Test
    fun retiredSupportsKeysSilentlyDrop() {
        val cleaned = sanitizeRenderSettings(json("showSupports" to bool(false), "supportsWidth" to num(0.9)))
        assertEquals(DEFAULT_RENDER_SETTINGS, cleaned)
    }

    @Test
    fun thePreSeptemberStoredFlatShapeStillLoads() {
        val s = sanitizeRenderSettings(
            json(
                "nodeSize" to num(4),
                "edgeWidth" to num(1),
                "arrowLength" to num(5),
                "labelZoom" to num(0.5),
                "clusterLabels" to bool(true),
            ),
        )
        assertEquals(DEFAULT_REGION_TUNING, s.regions)
        assertEquals(DEFAULT_PHYSICS_TUNING, s.physics)
        assertEquals(DEFAULT_RENDER_SETTINGS.nodeSize, s.nodeSize, "legacy sizes reset")
        assertEquals(1.0, s.edgeWidth)
        assertEquals(0.5, s.labelZoom)
    }

    @Test
    fun theWorldUnitPivotResetsOnlyTheSizeFields() {
        val s = sanitizeRenderSettings(
            json(
                "nodeSize" to num(2),
                "labelSize" to num(2),
                "arrowLength" to num(2),
                "edgeWidth" to num(3),
                "labelZoom" to num(0.75),
                "clusterLabelSize" to num(21),
                "regions" to json(
                    "dilation" to num(28),
                    "blur" to num(8.1),
                    "bitmap" to num(512),
                    "edgeAlpha" to num(0.6),
                    "enabled" to bool(false),
                ),
                "physics" to json("linkStrength" to num(2)),
            ),
        )
        assertEquals("world", s.sizeUnits, "the sanitizer always stamps")
        assertEquals(DEFAULT_RENDER_SETTINGS.nodeSize, s.nodeSize)
        assertEquals(DEFAULT_RENDER_SETTINGS.labelSize, s.labelSize)
        assertEquals(DEFAULT_RENDER_SETTINGS.arrowLength, s.arrowLength)
        assertEquals(DEFAULT_REGION_TUNING.dilation, s.regions.dilation)
        // Unchanged semantics survive, snapped to the ladder.
        assertEquals(3.0, s.edgeWidth)
        assertEquals(0.75, s.labelZoom)
        assertEquals(20.0, s.clusterLabelSize)
        assertEquals(10.0, s.regions.blur)
        assertEquals(512, s.regions.bitmap)
        assertEquals(0.6, s.regions.edgeAlpha)
        assertFalse(s.regions.enabled)
        assertEquals(2.0, s.physics.linkStrength)
    }

    @Test
    fun aStampedWorldUnitFileKeepsItsSizeValues() {
        val s = sanitizeRenderSettings(
            json("sizeUnits" to str("world"), "nodeSize" to num(6), "arrowLength" to num(8), "labelSize" to num(3)),
        )
        assertEquals(6.0, s.nodeSize)
        assertEquals(8.0, s.arrowLength)
        assertEquals(3.0, s.labelSize)
    }

    @Test
    fun theSeptemberDefaultsAreTheLiveTunedBake() {
        assertEquals(2.0, DEFAULT_RENDER_SETTINGS.nodeSize)
        assertEquals(1.0, DEFAULT_RENDER_SETTINGS.edgeWidth)
        assertEquals(2.0, DEFAULT_RENDER_SETTINGS.arrowLength)
        assertEquals(3.0, DEFAULT_RENDER_SETTINGS.labelSize)
        assertEquals(0.5, DEFAULT_RENDER_SETTINGS.labelZoom)
        assertEquals(20.0, DEFAULT_REGION_TUNING.dilation)
        assertEquals(40.0, DEFAULT_REGION_TUNING.blur)
        assertEquals(0.2, DEFAULT_REGION_TUNING.edgeAlpha)
        assertEquals(256, DEFAULT_REGION_TUNING.bitmap)
    }

    @Test
    fun nestedSectionsSanitizeWithoutTouchingTheRest() {
        val s = sanitizeRenderSettings(
            json(
                "sizeUnits" to str("world"),
                "nodeSize" to num(3),
                "regions" to json("blur" to num(-5), "bitmap" to num(999), "edgeAlpha" to num(9)),
                "physics" to json("linkStrength" to num(99), "gravity" to num(7), "depthMode" to str("sideways")),
            ),
        )
        assertEquals(3.0, s.nodeSize)
        assertEquals(REGION_BLUR_LADDER.first(), s.regions.blur)
        assertEquals(512, s.regions.bitmap)
        assertEquals(1.0, s.regions.edgeAlpha)
        assertEquals(DEFAULT_REGION_TUNING.dilation, s.regions.dilation)
        assertEquals(4.0, s.physics.linkStrength, "sweep-validated cap")
        assertEquals(0.48, s.physics.gravity)
        assertEquals(DepthAnchorMode.OFF, s.physics.depthMode)
        assertEquals(DEFAULT_PHYSICS_TUNING.chargeStrength, s.physics.chargeStrength)
    }

    @Test
    fun thePreWaveShapeWithoutLabelSizeStillLoads() {
        val s = sanitizeRenderSettings(
            json(
                "sizeUnits" to str("world"),
                "nodeSize" to num(4),
                "edgeWidth" to num(1),
                "arrowLength" to num(5),
                "labelZoom" to num(0.5),
                "clusterLabels" to bool(true),
            ),
        )
        assertEquals(DEFAULT_RENDER_SETTINGS.labelSize, s.labelSize)
        assertEquals(4.0, s.nodeSize)
        assertEquals(0.5, s.labelZoom)
    }

    // ─── ladder mapping ────────────────────────────────────────────────────

    private val ladders: List<Triple<String, List<Double>, Double>> = listOf(
        Triple("nodeSize", NODE_SIZE_LADDER, DEFAULT_RENDER_SETTINGS.nodeSize),
        Triple("edgeWidth", EDGE_WIDTH_LADDER, DEFAULT_RENDER_SETTINGS.edgeWidth),
        Triple("arrowLength", ARROW_LENGTH_LADDER, DEFAULT_RENDER_SETTINGS.arrowLength),
        Triple("labelSize", LABEL_SIZE_LADDER, DEFAULT_RENDER_SETTINGS.labelSize),
        Triple("labelZoom", LABEL_ZOOM_LADDER, DEFAULT_RENDER_SETTINGS.labelZoom),
        Triple("clusterLabelSize", CLUSTER_LABEL_SIZE_LADDER, DEFAULT_RENDER_SETTINGS.clusterLabelSize),
        Triple("regions.dilation", REGION_DILATION_LADDER, DEFAULT_REGION_TUNING.dilation),
        Triple("regions.blur", REGION_BLUR_LADDER, DEFAULT_REGION_TUNING.blur),
        Triple("regions.edgeAlpha", REGION_EDGE_ALPHA_LADDER, DEFAULT_REGION_TUNING.edgeAlpha),
    )

    @Test
    fun everyLadderHasElevenStopsAndEveryDefaultIsDeadCenter() {
        for ((name, ladder, dflt) in ladders) {
            assertEquals(11, ladder.size, name)
            assertEquals(dflt, ladder[5], name)
        }
    }

    @Test
    fun everyValueIsANiceNumber() {
        for ((name, ladder, _) in ladders) {
            for (v in ladder) {
                assertTrue(abs(v * 40 - round(v * 40)) < 1e-9, "$name stop $v isn't a clean fortieth")
                assertEquals(v, round(v * 1000) / 1000, "$name stop $v has float noise")
            }
        }
    }

    @Test
    fun positionsRoundTripEveryStop() {
        for ((name, ladder, _) in ladders) {
            for ((i, stop) in ladder.withIndex()) {
                val p = i * 10.0
                assertEquals(stop, fromLadderPosition(p, ladder), "$name @ $p")
                assertEquals(p, toLadderPosition(stop, ladder), "$name stop $i")
            }
        }
    }

    @Test
    fun offLadderPositionsSnapAndExtremesClamp() {
        for ((name, ladder, _) in ladders) {
            assertEquals(ladder.first(), fromLadderPosition(-20.0, ladder), name)
            assertEquals(ladder.last(), fromLadderPosition(120.0, ladder), name)
            assertEquals(ladder[5], fromLadderPosition(54.0, ladder), name)
            assertEquals(ladder[6], fromLadderPosition(58.0, ladder), name)
        }
    }

    @Test
    fun displayUnitsAreAbsolute() {
        assertEquals("1×", labelZoomDisplay(0.5))
        assertEquals("8×", labelZoomDisplay(4.0))
        assertEquals("1.5×", labelZoomDisplay(0.75))
        assertEquals("48×", labelZoomDisplay(24.0))
        assertEquals("0.5×", labelZoomDisplay(0.25))
        assertEquals("0.13×", labelZoomDisplay(0.0625), "rounded to 2 decimals")
    }

    // ─── physics sliders ───────────────────────────────────────────────────

    @Test
    fun everyRegionAndPhysicsDefaultSitsDeadCenterAtPosition50() {
        val pairs = listOf(
            Triple(-CHARGE_RANGE.max, -CHARGE_RANGE.min, -DEFAULT_PHYSICS_TUNING.chargeStrength),
            Triple(LINK_STRENGTH_RANGE.min, LINK_STRENGTH_RANGE.max, DEFAULT_PHYSICS_TUNING.linkStrength),
            Triple(LINK_DISTANCE_RANGE.min, LINK_DISTANCE_RANGE.max, DEFAULT_PHYSICS_TUNING.linkDistance),
            Triple(GRAVITY_RANGE.min, GRAVITY_RANGE.max, DEFAULT_PHYSICS_TUNING.gravity),
            Triple(VELOCITY_DECAY_RANGE.min, VELOCITY_DECAY_RANGE.max, DEFAULT_PHYSICS_TUNING.velocityDecay),
            Triple(DEPTH_STRENGTH_RANGE.min, DEPTH_STRENGTH_RANGE.max, DEFAULT_PHYSICS_TUNING.depthStrength),
            Triple(DEPTH_SPACING_RANGE.min, DEPTH_SPACING_RANGE.max, DEFAULT_PHYSICS_TUNING.depthSpacing),
            Triple(DEPTH_BASE_RADIUS_RANGE.min, DEPTH_BASE_RADIUS_RANGE.max, DEFAULT_PHYSICS_TUNING.depthBaseRadius),
        )
        for ((min, max, dflt) in pairs) {
            assertTrue(abs(toSliderPosition(dflt, min, max) - 50) < 0.6, "default $dflt in [$min, $max]")
        }
        assertTrue(
            abs(toOffSliderPosition(DEFAULT_PHYSICS_TUNING.clusterPull, CLUSTER_PULL_RANGE.min, CLUSTER_PULL_RANGE.max) - 50) < 0.6,
        )
    }

    @Test
    fun theChargeBumpDefaultsToMinus240DeadCenter() {
        assertEquals(-240.0, DEFAULT_PHYSICS_TUNING.chargeStrength)
        assertTrue(abs(toSliderPosition(240.0, 120.0, 480.0) - 50) < 1e-9)
    }

    @Test
    fun offSliderMappingMapsPositionZeroToOffAndTheLogPartRoundTrips() {
        assertEquals(0.0, toOffSliderPosition(0.0, CLUSTER_PULL_RANGE.min, CLUSTER_PULL_RANGE.max))
        assertEquals(0.0, fromOffSliderPosition(0.0, CLUSTER_PULL_RANGE.min, CLUSTER_PULL_RANGE.max))
        val v = fromOffSliderPosition(
            toOffSliderPosition(0.15, CLUSTER_PULL_RANGE.min, CLUSTER_PULL_RANGE.max),
            CLUSTER_PULL_RANGE.min,
            CLUSTER_PULL_RANGE.max,
        )
        assertTrue(abs(v - 0.15) < 1e-9)

        val stepIn = CLUSTER_PULL_RANGE.min *
            (CLUSTER_PULL_RANGE.max / CLUSTER_PULL_RANGE.min).pow(5.0 / 100.0)
        assertTrue(
            abs(fromOffSliderPosition(5.0, CLUSTER_PULL_RANGE.min, CLUSTER_PULL_RANGE.max) - stepIn) < 1e-9,
        )
    }

    @Test
    fun blurIsWorldUnitsAndSnapsToTheLadder() {
        assertEquals(40.0, DEFAULT_REGION_TUNING.blur)
        assertEquals(10.0, sanitizeRegionTuning(json("blur" to num(3.7))).blur)
        assertEquals(10.0, sanitizeRegionTuning(json("blur" to num(7.2))).blur)
        assertEquals(REGION_BLUR_LADDER.first(), sanitizeRegionTuning(json("blur" to num(-5))).blur)
        assertEquals(REGION_BLUR_LADDER.last(), sanitizeRegionTuning(json("blur" to num(999))).blur)
        assertEquals(100.0, sanitizeRegionTuning(json("blur" to num(99))).blur)
        assertEquals(REGION_BLUR_LADDER.first(), sanitizeRegionTuning(json("blur" to num(0))).blur)
    }

    @Test
    fun enabledIsTheComputeOffSwitch() {
        assertTrue(DEFAULT_REGION_TUNING.enabled)
        assertTrue(sanitizeRegionTuning(json()).enabled)
        assertFalse(sanitizeRegionTuning(json("enabled" to bool(false))).enabled)
        assertTrue(sanitizeRegionTuning(json("enabled" to bool(true))).enabled)
        assertTrue(sanitizeRegionTuning(json("enabled" to str("no"))).enabled)
        assertFalse(
            sanitizeRegionTuning(json("enabled" to bool(false), "blur" to num(99), "bitmap" to num(99999))).enabled,
        )
    }
}
