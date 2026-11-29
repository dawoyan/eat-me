package com.dawoyan.eatme

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.sqrt

/** A meal the user named once ("Mom's dolma"), with its ingredients and photo fingerprints to spot it again. */
data class Dish(val id: String, val name: String, val items: List<Portion>, val prints: List<FloatArray> = emptyList()) {
    fun json() = JSONObject().put("id", id).put("name", name)
        .put("items", JSONArray(items.map { it.json() }))
        .put("prints", JSONArray(prints.map { p -> JSONArray(p.map { it.toDouble() }) }))

    companion object {
        fun read(o: JSONObject): Dish {
            val items = o.getJSONArray("items")
            val prints = o.optJSONArray("prints") ?: JSONArray()
            return Dish(o.getString("id"), o.getString("name"),
                (0 until items.length()).map { Portion.read(items.getJSONObject(it)) },
                (0 until prints.length()).map { i -> prints.getJSONArray(i).let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } } })
        }
    }
}

/** The user's dishes, kept in files/dishes.json. */
class DishBook(context: Context) {
    private val file = File(context.filesDir, "dishes.json")

    @Synchronized fun all(): List<Dish> = try {
        val a = JSONArray(file.readText()); (0 until a.length()).map { Dish.read(a.getJSONObject(it)) }
    } catch (_: Exception) { emptyList() }

    @Synchronized private fun write(list: List<Dish>) {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(JSONArray(list.map { it.json() }).toString())
        tmp.renameTo(file)
    }

    /** Saves (or replaces by id) a dish; a new photo fingerprint is added, keeping the last 12. */
    fun save(id: String?, name: String, items: List<Portion>, print: FloatArray?): Dish {
        val list = all().toMutableList()
        val old = list.find { it.id == id } ?: list.find { it.name.equals(name.trim(), ignoreCase = true) }
        val prints = (old?.prints.orEmpty() + listOfNotNull(print)).takeLast(12)
        val dish = Dish(old?.id ?: UUID.randomUUID().toString(), name.trim(), items.map { it.copy(fraction = 1.0) }, prints)
        list.removeAll { it.id == dish.id }
        list.add(0, dish)
        write(list)
        return dish
    }

    /** Remembers one more photo of [id], so it is recognised better next time. */
    fun addPrint(id: String, print: FloatArray) {
        val list = all().toMutableList()
        val i = list.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return
        list[i] = list[i].copy(prints = (list[i].prints + print).takeLast(12))
        write(list)
    }

    fun delete(id: String) = write(all().filterNot { it.id == id })

    /** The dish whose photos look most like [print], with similarity 0..1, when it is close enough. */
    fun recognise(print: FloatArray, threshold: Float = 0.80f): Pair<Dish, Float>? =
        all().mapNotNull { d -> d.prints.maxOfOrNull { cosine(it, print) }?.let { d to it } }
            .maxByOrNull { it.second }?.takeIf { it.second >= threshold }
}

fun cosine(a: FloatArray, b: FloatArray): Float {
    if (a.size != b.size) return 0f
    var dot = 0f; var na = 0f; var nb = 0f
    for (i in a.indices) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
    return if (na == 0f || nb == 0f) 0f else dot / (sqrt(na) * sqrt(nb))
}

/** Photo fingerprints with MediaPipe's MobileNet-V3 image embedder (bundled, runs offline). */
class DishEye(private val context: Context) {
    private var embedder: ImageEmbedder? = null

    @Synchronized fun print(photo: Bitmap): FloatArray? = try {
        val e = embedder ?: ImageEmbedder.createFromOptions(context, ImageEmbedder.ImageEmbedderOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("image_embedder.tflite").build())
            .setL2Normalize(true).build()).also { embedder = it }
        val bmp = if (photo.config == Bitmap.Config.ARGB_8888) photo else photo.copy(Bitmap.Config.ARGB_8888, false)
        e.embed(BitmapImageBuilder(bmp).build()).embeddingResult().embeddings().first().floatEmbedding()
    } catch (t: Throwable) {
        if (t is VirtualMachineError && t !is OutOfMemoryError) throw t
        DebugLog.e("dish print failed", t); null
    }
}

/**
 * Ingredient words in Armenian and Russian → English, so "լոլիկ", "помидоры" and "tomato" all find the same food.
 * Russian/Armenian endings are handled by matching the longest dictionary stem a word starts with.
 */
object Words {
    private val dict: Map<String, String> = mapOf(
        // Armenian
        "լոլիկ" to "tomato", "վարունգ" to "cucumber", "կարտոֆիլ" to "potato", "սոխ" to "onion", "սխտոր" to "garlic",
        "գազար" to "carrot", "կաղամբ" to "cabbage", "բադրիջան" to "eggplant", "պղպեղ" to "pepper", "դդմիկ" to "squash",
        "դդում" to "pumpkin", "ճակնդեղ" to "beet", "կանաչի" to "parsley", "սամիթ" to "dill", "ռեհան" to "basil",
        "համեմ" to "coriander", "սպանախ" to "spinach", "սունկ" to "mushroom", "լոբի" to "bean", "ոսպ" to "lentil",
        "սիսեռ" to "chickpea", "ոլոռ" to "pea", "եգիպտացորեն" to "corn", "բրինձ" to "rice", "ձավար" to "bulgur",
        "հաճար" to "wheat", "ալյուր" to "flour", "հաց" to "bread", "լավաշ" to "lavash", "մակարոն" to "pasta",
        "միս" to "beef", "տավարի" to "beef", "խոզի" to "pork", "գառան" to "lamb", "ոչխարի" to "lamb", "հավ" to "chicken",
        "հավի" to "chicken", "ձուկ" to "fish", "իշխան" to "trout", "ձու" to "egg", "կաթ" to "milk", "մածուն" to "yogurt",
        "թան" to "yogurt", "պանիր" to "cheese", "կարագ" to "butter", "թթվասեր" to "sour cream", "սերուցք" to "cream",
        "կաթնաշոռ" to "cottage cheese", "ձեթ" to "oil", "յուղ" to "oil", "աղ" to "salt", "շաքար" to "sugar",
        "մեղր" to "honey", "խնձոր" to "apple", "տանձ" to "pear", "ծիրան" to "apricot", "դեղձ" to "peach",
        "խաղող" to "grape", "նուռ" to "pomegranate", "բանան" to "banana", "նարինջ" to "orange", "կիտրոն" to "lemon",
        "ձմերուկ" to "watermelon", "սեխ" to "melon", "ելակ" to "strawberry", "բալ" to "cherry", "սալոր" to "plum",
        "թուզ" to "fig", "ընկույզ" to "walnut", "նուշ" to "almond", "չամիչ" to "raisin", "շոկոլադ" to "chocolate",
        "սուրճ" to "coffee", "թեյ" to "tea", "գինի" to "wine", "գարեջուր" to "beer", "ջուր" to "water",
        "խորոված" to "khorovats", "տոլմա" to "dolma", "հարիսա" to "harissa", "գաթա" to "gata", "սպաս" to "yogurt",
        "ապուր" to "soup", "աղցան" to "salad", "երշիկ" to "sausage", "նրբերշիկ" to "frankfurter", "խմոր" to "dough",
        // Russian
        "помидор" to "tomato", "томат" to "tomato", "огур" to "cucumber", "картоф" to "potato", "картошк" to "potato",
        "лук" to "onion", "чеснок" to "garlic", "морков" to "carrot", "капуст" to "cabbage", "баклажан" to "eggplant",
        "перец" to "pepper", "перц" to "pepper", "кабач" to "squash", "тыкв" to "pumpkin", "свекл" to "beet",
        "петрушк" to "parsley", "укроп" to "dill", "базилик" to "basil", "кинз" to "coriander", "шпинат" to "spinach",
        "гриб" to "mushroom", "фасол" to "bean", "чечевиц" to "lentil", "нут" to "chickpea", "горох" to "pea",
        "горош" to "pea", "кукуруз" to "corn", "рис" to "rice", "булгур" to "bulgur", "гречк" to "buckwheat",
        "овсян" to "oats", "пшениц" to "wheat", "мук" to "flour", "хлеб" to "bread", "лаваш" to "lavash",
        "макарон" to "pasta", "спагетти" to "spaghetti", "говядин" to "beef", "говяж" to "beef", "свинин" to "pork",
        "свин" to "pork", "баранин" to "lamb", "курин" to "chicken", "куриц" to "chicken", "индейк" to "turkey",
        "рыб" to "fish", "форел" to "trout", "лосос" to "salmon", "яйц" to "egg", "яичниц" to "egg fried",
        "молок" to "milk", "кефир" to "kefir", "йогурт" to "yogurt", "мацун" to "yogurt", "сыр" to "cheese",
        "творог" to "cottage cheese", "масл" to "oil", "сливочн" to "butter", "сметан" to "sour cream", "сливк" to "cream",
        "сол" to "salt", "сахар" to "sugar", "мед" to "honey", "мёд" to "honey", "яблок" to "apple", "груш" to "pear",
        "абрикос" to "apricot", "персик" to "peach", "виноград" to "grape", "гранат" to "pomegranate", "банан" to "banana",
        "апельсин" to "orange", "лимон" to "lemon", "арбуз" to "watermelon", "дын" to "melon", "клубник" to "strawberry",
        "вишн" to "cherry", "черешн" to "cherry", "слив" to "plum", "инжир" to "fig", "орех" to "walnut",
        "миндал" to "almond", "изюм" to "raisin", "шоколад" to "chocolate", "кофе" to "coffee", "чай" to "tea",
        "вин" to "wine", "пив" to "beer", "вод" to "water", "шашлык" to "khorovats", "долм" to "dolma",
        "суп" to "soup", "борщ" to "borscht", "салат" to "salad", "колбас" to "sausage", "сосиск" to "frankfurter",
        "пицц" to "pizza", "торт" to "cake", "пирож" to "pastry", "блин" to "pancake", "печень" to "cookie",
        "варен" to "boiled", "жарен" to "fried", "печен" to "baked", "свеж" to "raw",
    )
    private val stems = dict.keys.sortedByDescending { it.length }

    /** English for [text] when it has Armenian or Russian words; English text comes back unchanged. */
    fun english(text: String): String {
        if (text.none { it in 'Ա'..'ֆ' || it in 'А'..'я' || it == 'ё' }) return text
        return text.lowercase(Locale.ROOT).split(Regex("[\\s,]+")).filter { it.isNotBlank() }.joinToString(" ") { w ->
            dict[w] ?: stems.firstOrNull { it.length >= 3 && w.startsWith(it) }?.let { dict[it] } ?: w
        }
    }
}
