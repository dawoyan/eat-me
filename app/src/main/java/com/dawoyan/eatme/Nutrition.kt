package com.dawoyan.eatme

import org.json.JSONArray
import org.json.JSONObject
import java.time.Clock
import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.Locale

val nutrients = listOf("kcal", "protein g", "carbs g", "fat g", "fiber g")

data class Food(val name: String, val source: String, val values: List<Double?>) {
    fun json() = JSONObject().put("name", name).put("id", source)
        .put("values", JSONArray(values.map { it ?: JSONObject.NULL }))

    companion object {
        fun read(json: JSONObject): Food {
            val values = json.getJSONArray("values")
            return Food(json.getString("name"), json.getString("id"),
                nutrients.indices.map { if (values.isNull(it)) null else values.getDouble(it) })
        }
    }
}

data class Portion(
    val food: Food, val grams: Double, val low: Double = grams, val high: Double = grams,
    val fraction: Double = 1.0, val preparation: String = ""
) {
    fun json() = JSONObject().put("food", food.json()).put("grams", grams)
        .put("low", low).put("high", high).put("fraction", fraction).put("prep", preparation)

    companion object {
        fun read(json: JSONObject) = Portion(Food.read(json.getJSONObject("food")),
            json.getDouble("grams"), json.getDouble("low"), json.getDouble("high"),
            json.getDouble("fraction"), json.getString("prep"))
    }
}

fun total(items: List<Portion>, weight: (Portion) -> Double): List<Double?> {
    val included = items.map { it to weight(it) }.filter { it.second > 0 }
    return nutrients.indices.map { index ->
        if (included.isEmpty() || included.any { it.first.food.values[index] == null }) null
        else included.sumOf { (portion, grams) -> portion.food.values[index]!! * grams / 100 }
    }
}

fun bedtimeIn(bedtime: LocalTime, clock: Clock): Duration {
    val now = ZonedDateTime.now(clock)
    val today = now.toLocalDate().atTime(bedtime).atZone(clock.zone)
    val next = if (today.isBefore(now))
        now.toLocalDate().plusDays(1).atTime(bedtime).atZone(clock.zone) else today
    return Duration.between(now, next)
}

class Catalog(private val foods: List<Food>) {
    private val normalized = foods.groupBy { words(it.name) }

    fun exactMatch(portion: Portion): Food? {
        val name = words(portion.food.name)
        val preparation = words(portion.preparation)
        return normalized[name + preparation]?.singleOrNull()
    }

    private fun words(value: String): Set<String> = Regex("[a-z0-9]+")
        .findAll(value.lowercase(Locale.ROOT)).map { it.value }.toSet()

    fun search(query: String): List<Food> {
        val alias = when (query.trim().lowercase(Locale.ROOT)) {
            "lavash", "լավաշ" -> "flatbread"
            "dolma", "տոլմա" -> "grape leaves"
            "harissa", "հարիսա" -> "wheat"
            "khorovats", "խորոված" -> "grilled"
            "spas", "սպաս" -> "yogurt"
            "gata", "գաթա" -> "pastry"
            else -> query
        }
        val words = alias.lowercase(Locale.ROOT).trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return foods.filter { food -> words.all { food.name.contains(it, ignoreCase = true) } }
            .sortedBy { it.name.length }.take(25)
    }
}

data class Observation(val quality: String, val portions: List<Portion>, val assumption: String)

/**
 * Reads a model's answer leniently: small on-device models wrap JSON in prose or code fences, quote numbers, skip
 * fields or put grams out of order. Bad rows are dropped or repaired instead of failing the whole photo.
 */
fun parseObservation(raw: String): Observation {
    require(raw.length <= 12_000) { "answer too long" }
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    require(start >= 0 && end > start) { "no JSON in answer: ${raw.take(120)}" }
    val root = JSONObject(raw.substring(start, end + 1))
    fun num(row: JSONObject, vararg keys: String): Double? = keys.firstNotNullOfOrNull { key ->
        when (val v = row.opt(key)) {
            is Number -> v.toDouble()
            is String -> Regex("[0-9]+(\\.[0-9]+)?").find(v)?.value?.toDoubleOrNull()
            else -> null
        }
    }?.takeIf { it.isFinite() }
    val foods = root.optJSONArray("foods") ?: root.optJSONArray("items") ?: org.json.JSONArray()
    val portions = (0 until minOf(foods.length(), 10)).mapNotNull { index ->
        val row = foods.optJSONObject(index) ?: return@mapNotNull null
        val name = (row.optString("label").ifBlank { row.optString("name") }).trim().take(70)
        val grams = num(row, "estimatedGrams", "grams", "weight") ?: return@mapNotNull null
        if (name.isEmpty() || grams <= 0) return@mapNotNull null
        val g = grams.coerceAtMost(5000.0)
        val low = (num(row, "minGrams") ?: g * 0.6).coerceIn(0.0, g)
        val high = (num(row, "maxGrams") ?: g * 1.4).coerceIn(g, 5000.0)
        Portion(Food(name, "unmatched", List(nutrients.size) { null }), g, low, high,
            preparation = row.optString("preparation").trim().take(40))
    }
    val quality = root.optString("imageQuality").takeIf { it in setOf("adequate", "unclear", "non_food") }
        ?: if (portions.isEmpty()) "unclear" else "adequate"
    val assumption = root.optString("assumption").ifBlank { "Portion estimated without a scale" }.take(160)
    return Observation(quality, if (quality == "adequate") portions else emptyList(), assumption)
}
