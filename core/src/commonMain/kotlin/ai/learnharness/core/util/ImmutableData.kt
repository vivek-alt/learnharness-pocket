package ai.learnharness.core.util

/**
 * Identity cache for reads of host-owned immutable data (port of
 * core/immutable-data.ts). Kotlin lists are immutable snapshots already, so
 * the WeakSet ownership proof collapses to "input is a non-null list"; the
 * TypeBox validation-epoch logic has no Kotlin equivalent and is dropped.
 */
class ImmutableReadCache<T> {
    private data class Entry(val input: List<*>, val context: Any?, val value: Any?)

    // PORT NOTE: commonMain has no java.util.IdentityHashMap. A tiny linear
    // identity table preserves the reference's identity-keyed semantics
    // (lists are immutable snapshots; the cache is per-read and small).
    private val entries = mutableListOf<Entry>()

    fun read(input: List<*>?, context: Any?, compute: () -> T): T {
        if (input == null) return compute()
        val previous = entries.firstOrNull { it.input === input }
        if (previous != null && previous.context === context) {
            @Suppress("UNCHECKED_CAST")
            return previous.value as T
        }
        val value = compute()
        entries.removeAll { it.input === input }
        entries.add(Entry(input, context, value))
        return value
    }

    fun seed(input: List<*>, context: Any?, value: T) {
        entries.removeAll { it.input === input }
        entries.add(Entry(input, context, value))
    }
}
