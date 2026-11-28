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

    /**
     * The closest food for what the AI named (e.g. "Red apple" + "fresh" → "Apples, raw"), or null when nothing is
     * close enough. Ranks by the AI's main noun (its last word) being in the food's first part, other words present,
     * the cooking state agreeing (boiled rice is not "uncooked"), and penalises brands and processed forms.
     */
    fun bestMatch(portion: Portion): Food? =
        exactMatch(portion) ?: ranked(portion.food.name, portion.preparation).firstOrNull()?.takeIf { it.second > 3.0 }?.first

    private fun ranked(name: String, preparation: String): List<Pair<Food, Double>> {
        val label = name.lowercase(Locale.ROOT).split(Regex("\\s+"))
            .joinToString(" ") { alias[it] ?: it }
        val lt = tokens(label)
        if (lt.isEmpty()) return emptyList()
        val head = lt.last()
        val core = lt.filter { it !in noise }.ifEmpty { listOf(head) }
        val want = (tokens(preparation) + lt).flatMap { prepWords[it].orEmpty() }.toSet()
        val cooking = want.any { it in cookingWords }
        val out = mutableListOf<Pair<Food, Double>>()
        for (entry in indexed) {
            if (head !in entry.all) continue
            var score = 0.0
            for (w in core) score += if (w in entry.first) 3.0 else if (w in entry.all) 1.5 else 0.0
            if (head in entry.first) score += 3.0
            if (entry.first.toSet() == core.toSet()) score += 2.0
            for (w in lt) if (w in noise && w in entry.all) score += 0.5
            for (w in want) if (w in entry.all) score += 1.5
            if (cooking && entry.all.any { it == "raw" || it == "uncooked" || it == "dry" }) score -= 3.0
            if (!cooking && want.isEmpty() && "raw" in entry.all) score += 0.5
            score -= 1.0 * entry.all.count { it in processed && it !in lt }
            if (entry.branded) score -= 1.5
            if (entry.food.source == "generic") score += 1.0
            score -= 0.08 * entry.all.size + 0.5 * maxOf(0, entry.first.size - core.size)
            out += entry.food to score
        }
        return out.sortedByDescending { it.second }
    }

    private class Entry(val food: Food, val first: List<String>, val all: Set<String>, val branded: Boolean)
    private val indexed by lazy {
        foods.map { f ->
            Entry(f, tokens(f.name.substringBefore(',')), tokens(f.name).toSet(),
                Regex("\\b[A-Z]{3,}\\b").containsMatchIn(f.name) || "®" in f.name)
        }
    }

    private fun stem(w: String) = when {
        w.endsWith("ies") && w.length > 4 -> w.dropLast(3) + "y"
        w.endsWith("oes") && w.length > 4 -> w.dropLast(2)
        w.endsWith("s") && !w.endsWith("ss") && w.length > 3 -> w.dropLast(1)
        else -> w
    }
    private fun tokens(value: String) = Regex("[a-z]+").findAll(value.lowercase(Locale.ROOT)).map { stem(it.value) }.toList()

    private companion object {
        val translations = mapOf(
            "խնձոր" to "apple", "яблоко" to "apple", "банан" to "banana", "բանան" to "banana",
            "նարինջ" to "orange", "апельсин" to "orange", "տանձ" to "pear", "груша" to "pear",
            "խաղող" to "grapes", "виноград" to "grapes", "ելակ" to "strawberry", "клубника" to "strawberry",
            "հաց" to "bread", "хлеб" to "bread", "ձու" to "egg", "яйцо" to "egg", "яйца" to "egg",
            "կաթ" to "milk", "молоко" to "milk", "պանիր" to "cheese", "сыр" to "cheese",
            "մածուն" to "yogurt", "йогурт" to "yogurt", "կարագ" to "butter", "масло" to "butter",
            "հավ" to "chicken", "курица" to "chicken", "куриное филе" to "chicken breast", "հավի կրծքամիս" to "chicken breast",
            "տավարի միս" to "beef", "говядина" to "beef", "խոզի միս" to "pork", "свинина" to "pork",
            "խոզապուխտ" to "ham", "ветчина" to "ham", "ձուկ" to "fish", "рыба" to "fish",
            "բրինձ" to "rice", "рис" to "rice", "կարտոֆիլ" to "potato", "картофель" to "potato", "картошка" to "potato",
            "լոլիկ" to "tomato", "помидор" to "tomato", "томат" to "tomato", "վարունգ" to "cucumber", "огурец" to "cucumber",
            "գազար" to "carrot", "морковь" to "carrot", "սոխ" to "onion", "лук" to "onion",
            "լոբի" to "beans", "фасоль" to "beans", "ոսպ" to "lentils", "чечевица" to "lentils",
            "ընկույզ" to "walnut", "грецкий орех" to "walnut", "մեղր" to "honey", "мёд" to "honey", "мед" to "honey",
            "մակարոն" to "pasta", "макароны" to "pasta", "վարսակ" to "oats", "овсянка" to "oats",
            "ջուր" to "water", "вода" to "water", "սուրճ" to "coffee", "кофе" to "coffee", "թեյ" to "tea", "чай" to "tea",
            "լավաշ" to "flatbread", "лаваш" to "flatbread", "տոլմա" to "dolma", "долма" to "dolma",
            "խորոված" to "khorovats", "шашлык" to "grilled", "գաթա" to "pastry", "гата" to "pastry")
        val prepWords = mapOf("fresh" to listOf("raw"), "uncooked" to listOf("raw"), "steamed" to listOf("cooked"),
            "boiled" to listOf("boiled", "cooked"), "fried" to listOf("fried"), "grilled" to listOf("grilled", "cooked"),
            "baked" to listOf("baked", "cooked"), "roasted" to listOf("roasted", "cooked"), "cooked" to listOf("cooked"),
            "plain" to listOf("plain"))
        val cookingWords = setOf("boiled", "fried", "grilled", "baked", "roasted", "cooked")
        val noise = setOf("red", "green", "yellow", "white", "black", "fresh", "sliced", "whole", "plain", "piece",
            "of", "a", "with", "and", "the", "small", "large", "medium", "homemade", "slice")
        val processed = setOf("dried", "dry", "canned", "frozen", "dehydrated", "powder", "juice", "concentrate", "mix",
            "sweetened", "flour", "baby", "infant", "formula", "fast", "restaurant", "sun", "toddler", "imitation", "substitute")
        val alias = mapOf("lavash" to "lavash", "լավաշ" to "lavash", "dolma" to "dolma", "khorovats" to "khorovats",
            "matnakash" to "bread white", "spas" to "yogurt", "fries" to "french fries")
    }

    private fun words(value: String): Set<String> = Regex("[a-z0-9]+")
        .findAll(value.lowercase(Locale.ROOT)).map { it.value }.toSet()

    fun search(query: String): List<Food> {
        val translated = translations[query.trim().lowercase(Locale.ROOT)] ?: query
        val alias = when (translated.trim().lowercase(Locale.ROOT)) {
            "lavash", "լավաշ" -> "flatbread"
            "dolma", "տոլմա" -> "grape leaves"
            "harissa", "հարիսա" -> "wheat"
            "khorovats", "խորոված" -> "grilled"
            "spas", "սպաս" -> "yogurt"
            "gata", "գաթա" -> "pastry"
            else -> translated
        }
        val words = alias.lowercase(Locale.ROOT).trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val exact = foods.filter { food -> words.all { w -> Regex("\\b" + Regex.escape(w), RegexOption.IGNORE_CASE).containsMatchIn(food.name) } }
            .sortedBy { it.name.length }.take(25)
        return exact.ifEmpty { ranked(translated, "").take(25).map { it.first } }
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
