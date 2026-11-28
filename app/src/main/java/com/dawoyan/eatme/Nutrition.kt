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

fun parseObservation(raw: String): Observation {
    require(raw.length <= 12_000)
    val root = JSONObject(raw.trim().removePrefix("```json").removeSuffix("```").trim())
    require(root.get("schemaVersion") == 1)
    val quality = root.get("imageQuality") as String
    require(quality in setOf("adequate", "unclear", "non_food"))
    val foods = root.getJSONArray("foods")
    require(foods.length() <= 10 && (quality == "adequate" || foods.length() == 0))
    val assumption = root.get("assumption") as String
    require(assumption.length <= 160)
    val portions = (0 until foods.length()).map { index ->
        val row = foods.getJSONObject(index)
        val name = (row.get("label") as String).trim()
        val prep = (row.get("preparation") as String).trim()
        val grams = (row.get("estimatedGrams") as Number).toDouble()
        val low = (row.get("minGrams") as Number).toDouble()
        val high = (row.get("maxGrams") as Number).toDouble()
        require(name.length in 1..70 && prep.length <= 40 && low in 0.0..grams &&
            grams > 0 && grams <= high && high <= 5000)
        Portion(Food(name, "unmatched", List(nutrients.size) { null }), grams, low, high,
            preparation = prep)
    }
    return Observation(quality, portions, assumption)
}
