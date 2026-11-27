package ai.learnharness.data.store

import ai.learnharness.core.render.GraphRenderSettings
import ai.learnharness.core.render.sanitizeRenderSettings
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.data.db.LearnHarnessDatabase
import ai.learnharness.data.db.RenderSettingsEntity
import kotlinx.serialization.json.encodeToJsonElement

/**
 * The graph render-settings blob (`data/render-settings.json` on desktop).
 * Room-backed here because it belongs to the graph family's single store.
 *
 * Reads sanitize, writes sanitize too — the reference discipline: a stored
 * value can never silently shift a slider out of range. A corrupt/missing
 * row reads as null so callers fall back to DEFAULT_RENDER_SETTINGS.
 */
class RoomRenderSettingsStore(private val db: LearnHarnessDatabase) {
    private val dao = db.renderSettingsDao()

    fun read(): GraphRenderSettings? = blockingIo {
        val entity = dao.get(ROW_ID)
        if (entity == null) {
            null
        } else {
            val raw = runCatching { CoreJson.json.parseToJsonElement(entity.json) }.getOrNull()
            if (raw == null) null else sanitizeRenderSettings(raw)
        }
    }

    fun write(settings: GraphRenderSettings): GraphRenderSettings = blockingIo {
        val element = CoreJson.json.encodeToJsonElement(GraphRenderSettings.serializer(), settings)
        val clean = sanitizeRenderSettings(element)
        dao.upsert(
            RenderSettingsEntity(
                id = ROW_ID,
                json = CoreJson.json.encodeToString(GraphRenderSettings.serializer(), clean),
            ),
        )
        clean
    }

    /** Direct element form (the desktop import path). */
    fun writeRaw(raw: kotlinx.serialization.json.JsonElement): GraphRenderSettings = blockingIo {
        val clean = sanitizeRenderSettings(raw)
        dao.upsert(
            RenderSettingsEntity(
                id = ROW_ID,
                json = CoreJson.json.encodeToString(GraphRenderSettings.serializer(), clean),
            ),
        )
        clean
    }

    private companion object {
        const val ROW_ID = "current"
    }
}
