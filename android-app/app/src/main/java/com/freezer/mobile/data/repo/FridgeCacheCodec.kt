package com.freezer.mobile.data.repo

import com.freezer.mobile.data.api.BootstrapResponse
import kotlinx.serialization.json.Json

/**
 * Encodes the part of a bootstrap snapshot the FRIDGE STRUCTURE needs, so the workspace can be
 * drawn on the next cold start without waiting for the network.
 *
 * Why the whole snapshot instead of a mapped result: `FridgeUi` is a sealed hierarchy of UI
 * records and caching it would mean a hand-written serializer for every branch. The mapper
 * already knows how to turn `folders` + `boxesFull` into fridges, so caching exactly its inputs
 * keeps ONE code path for "how a fridge looks" - a cache that re-implemented the mapping would
 * drift from the network path the first time either changed.
 *
 * The `vials` of every box are stripped: samples live in Room (`samples` / `boxes.vialsJson`),
 * the fridge layout does not read them, and keeping them twice would multiply the cache size
 * with the sample count while adding nothing to the entry speed this cache exists for.
 */
object FridgeCacheCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    /** Serializes only what the fridge mapper reads. */
    fun encode(snapshot: BootstrapResponse): String {
        val stripped = snapshot.copy(
            user = null,
            announcements = emptyList(),
            vialUpdatedAt = emptyMap(),
            preferences = null,
            boxesFull = snapshot.boxesFull.mapValues { (_, box) -> box.copy(vials = emptyMap()) },
        )
        return json.encodeToString(BootstrapResponse.serializer(), stripped)
    }

    /** Returns null for an empty or unreadable cache: a miss must never break the screen. */
    fun decode(raw: String): BootstrapResponse? {
        if (raw.isBlank()) return null
        return runCatching { json.decodeFromString(BootstrapResponse.serializer(), raw) }
            .getOrNull()
    }
}
