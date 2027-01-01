package com.astrion.remote.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * HA's own rule for a valid entity id. It must be this strict: HA rejects a whole
 * subscription if a single id in it is malformed.
 */
private val ENTITY_ID = Regex("(?!.+__)(?!_)[0-9a-z_]+(?<!_)\\.(?!_)[0-9a-z_]+(?<!_)")

/**
 * Every entity the cards mention. Any option that looks like an entity id counts, at any
 * depth, so new card types need no change here. Extra matches (e.g. "scene.turn_on") are
 * harmless because HA ignores ids it doesn't have; a missed one would leave a card blank.
 * Hotkeys are not included: they call services but never read a state.
 */
fun DashboardConfig.watchedEntities(): Set<String> {
    val ids = mutableSetOf<String>()
    fun walk(value: JsonElement) {
        when (value) {
            is JsonObject -> value.values.forEach(::walk)
            is JsonArray -> value.forEach(::walk)
            is JsonPrimitive -> if (value.isString && ENTITY_ID.matches(value.content)) ids += value.content
        }
    }
    pages.forEach { page -> page.cards.forEach { walk(it.options) } }
    return ids
}
