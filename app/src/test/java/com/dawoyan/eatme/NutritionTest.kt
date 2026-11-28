package com.dawoyan.eatme

import org.junit.Assert.*
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

class NutritionTest {
    private val rice = Food("Cooked white rice", "123", listOf(130.0, 2.7, 28.2, 0.3, 0.4))

    @Test fun fullMealAndEatenAmountUseDifferentWeights() {
        val items = listOf(Portion(rice, 200.0, 150.0, 250.0, 0.25))
        assertEquals(260.0, total(items) { it.grams }[0]!!, 0.01)
        assertEquals(195.0, total(items) { it.low }[0]!!, 0.01)
        assertEquals(325.0, total(items) { it.high }[0]!!, 0.01)
        assertEquals(65.0, total(items) { it.grams * it.fraction }[0]!!, 0.01)
    }

    @Test fun unknownContributionsAreNotTreatedAsZero() {
        val unknown = Portion(Food("Sauce", "label", List(5) { null }), 25.0, fraction = 0.0)
        val items = listOf(Portion(rice, 100.0), unknown)
        assertNull(total(items) { it.grams }[0])
        assertEquals(130.0, total(items) { it.grams * it.fraction }[0]!!, 0.01)
    }

    @Test fun userCanChooseDifferentPreparations() {
        val raw = rice.copy(name = "Rice, white, raw")
        val catalog = Catalog(listOf(rice, raw))
        assertEquals(listOf(rice), catalog.search("white rice cooked"))
        assertEquals(listOf(raw), catalog.search("white rice raw"))
    }

    @Test fun modelValuesAreValidated() {
        val sample = """{"schemaVersion":1,"imageQuality":"adequate","foods":[{"label":"rice","preparation":"boiled","estimatedGrams":150,"minGrams":100,"maxGrams":200}],"assumption":"No scale"}"""
        val output = parseObservation(sample)
        assertEquals(150.0, output.portions.single().grams, 0.01)
        assertNull(output.portions.single().food.values[0])
        assertEquals(150.0, parseObservation("Sure! ```json\n" + sample.replace(":150", ":\"150 g\"") + "\n```").portions.single().grams, 0.01)
        assertEquals(5000.0, parseObservation(sample.replace(":150", ":6000")).portions.single().grams, 0.01)
        assertTrue(parseObservation(sample.replace(":150", ":-150")).portions.isEmpty())
        assertTrue(parseObservation(sample.replace("adequate", "non_food")).portions.isEmpty())
        assertThrows(Exception::class.java) { parseObservation("I see a plate of rice") }
    }

    @Test fun sleepAfterMidnightAndDaylightSavingsUseElapsedTime() {
        val armenia = ZoneId.of("Asia/Yerevan")
        val late = Clock.fixed(Instant.parse("2026-11-28T19:30:00Z"), armenia)
        assertEquals(150L, bedtimeIn(LocalTime.of(2, 0), late).toMinutes())
        val afterMidnight = Clock.fixed(Instant.parse("2026-11-28T20:30:00Z"), armenia)
        assertEquals(90L, bedtimeIn(LocalTime.of(2, 0), afterMidnight).toMinutes())
        val spring = Clock.fixed(Instant.parse("2026-03-29T00:30:00Z"), ZoneId.of("Europe/Paris"))
        assertEquals(60L, bedtimeIn(LocalTime.of(3, 30), spring).toMinutes())
    }

    @Test fun mealSnapshotPreservesNutritionAndSource() {
        val meal = Meal("meal", Instant.EPOCH, "Asia/Yerevan", listOf(Portion(rice, 120.0)))
        assertEquals(meal, Meal.read(meal.json()))
    }
}

class MatchTest {
    private val catalog by lazy {
        val foods = listOf("src/main/assets/usda.json", "src/main/assets/generic_foods.json").flatMap { path ->
            val rows = org.json.JSONArray(java.io.File(path).readText())
            (0 until rows.length()).map { Food.read(rows.getJSONObject(it)) }
        }
        Catalog(foods)
    }
    private fun match(label: String, prep: String = "") =
        catalog.bestMatch(Portion(Food(label, "unmatched", List(5) { null }), 100.0, preparation = prep))?.name

    @org.junit.Test fun aiNamesFindNutrition() {
        org.junit.Assert.assertTrue(match("Red apple", "fresh")!!.startsWith("Apples, raw"))
        org.junit.Assert.assertTrue(match("white rice", "boiled")!!.let { it.startsWith("Rice, white") && "cooked" in it })
        org.junit.Assert.assertTrue(match("banana")!!.startsWith("Bananas, raw"))
        org.junit.Assert.assertTrue(match("pizza")!!.startsWith("Pizza"))
        org.junit.Assert.assertTrue(match("lavash")!!.startsWith("Lavash"))
        org.junit.Assert.assertTrue(match("fried egg", "fried")!!.startsWith("Egg"))
        org.junit.Assert.assertTrue(match("chocolate cake")!!.contains("cake", ignoreCase = true))
        org.junit.Assert.assertNull(match("qwertyuiop"))
        org.junit.Assert.assertTrue(catalog.search("Red apple").first().name.startsWith("Apples"))
    }
}
