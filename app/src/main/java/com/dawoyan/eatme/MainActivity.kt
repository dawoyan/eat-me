package com.dawoyan.eatme

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.genai.common.FeatureStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Clock
import java.time.LocalTime
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val background = Color.rgb(16, 25, 22)
    private val surface = Color.rgb(29, 43, 36)
    private val mint = Color.rgb(175, 242, 199)
    private val muted = Color.rgb(181, 201, 188)
    private lateinit var body: LinearLayout
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val diary by lazy { Diary(applicationContext) }
    private val vision by lazy { Vision(applicationContext) }
    private val catalog by lazy {
        val foods = listOf("usda.json", "generic_foods.json").flatMap { name ->
            val rows = JSONArray(assets.open(name).bufferedReader().use { it.readText() })
            (0 until rows.length()).map { Food.read(rows.getJSONObject(it)) }
        }
        Catalog(foods)
    }
    private var provider: ProcessCameraProvider? = null
    private var statsMonth = YearMonth.now()
    private var statsDay = LocalDate.now()
    private var screen = "Camera"
    private var shot: Bitmap? = null
    private var items = mutableListOf<Portion>()
    private var mealId = UUID.randomUUID().toString()
    private var editing = false
    private var busy = false
    private var analysis: Job? = null
    private var modelTask: Job? = null
    private var labelTask: Job? = null
    private var details = ""
    private var assumption = ""
    private var settingsStatus: TextView? = null
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (screen == "Camera") camera()
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) { prefs.edit().putBoolean("waterReminder", false).apply(); WaterReminder.update(this, false); toast("Notifications are needed for water reminders.") }
        if (screen == "Settings") settings()
    }
    private val gallery = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        it?.let { uri -> openPhoto(uri) }
    }
    @Volatile private var importPercent: Int? = null
    private val importModel = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val uri = it.data?.data
        if (it.resultCode == RESULT_OK && uri != null && importPercent == null) {
            importPercent = 0
            vision.startImport(uri, { p -> importPercent = p }) { err ->
                importPercent = null
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    if (err == null) toast("Model imported: ${vision.modelName}")
                    else AlertDialog.Builder(this).setTitle("Import failed").setMessage(err).setPositiveButton("Close", null).show()
                    if (screen == "Settings") settings()
                }
            }
            settings()
        }
    }

    private val saveLog = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) {
        it?.let { uri ->
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val text = DebugLog.export(applicationContext, 5)
                        checkNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { w -> w.write(text) }
                    }
                    toast("Log saved")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { toast("Could not save log: ${e.message}") }
            }
        }
    }

    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        it?.let { uri ->
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val snapshot = JSONObject().put("version", 1)
                            .put("meals", JSONArray(diary.all().map { it.json() }))
                            .put("measurements", measurementJson())
                        checkNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { writer ->
                            writer.write(snapshot.toString(2))
                        }
                    }
                    toast("Diary exported")
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { toast("Could not export diary") }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLog.init(applicationContext)
        Thread.getDefaultUncaughtExceptionHandler().let { previous ->
            Thread.setDefaultUncaughtExceptionHandler { t, e -> DebugLog.e("crash on ${t.name}", e); previous?.uncaughtException(t, e) }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    screen == "Camera" -> finish()
                    screen == "Choose food" -> result()
                    screen == "Day details" -> statistics()
                    editing && screen == "Meal" -> history()
                    else -> camera()
                }
            }
        })
        val draft = savedInstanceState?.getString("draft")
        if (draft != null) {
            val meal = Meal.read(JSONObject(draft))
            mealId = meal.id
            items = meal.items.toMutableList()
            editing = savedInstanceState.getBoolean("editing")
            result()
        } else {
            camera()
            if (!prefs.getBoolean("cameraAsked", false)) {
                prefs.edit().putBoolean("cameraAsked", true).apply()
                if (!hasCameraPermission()) permission.launch(Manifest.permission.CAMERA)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (screen in listOf("Meal", "Choose food", "Analyzing")) {
            outState.putString("draft", Meal(mealId, java.time.Instant.now(),
                ZoneId.systemDefault().id, items).json().toString())
            outState.putBoolean("editing", editing)
        }
    }

    override fun onStop() {
        labelTask?.cancel()
        super.onStop()
        if (screen == "Analyzing") {
            analysis?.cancel()
            details = "Analysis interrupted. Add foods manually or retry."
            result()
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun rounded(fill: Int, radius: Int = 18) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
    }
    private fun text(value: String, size: Float = 16f, color: Int = muted) = TextView(this).apply {
        this.text = value
        textSize = size
        setTextColor(color)
        setLineSpacing(dp(2).toFloat(), 1f)
        setPadding(0, dp(5), 0, dp(5))
    }
    private fun heading(value: String, size: Float = 22f) = text(value, size, Color.WHITE).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private fun button(value: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        setTextColor(if (primary) this@MainActivity.background else mint)
        background = rounded(if (primary) mint else surface, 20)
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { action() }
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun LinearLayout.block(view: View) {
        addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }
    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEachIndexed { index, view ->
            addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (index > 0) marginStart = dp(6)
            })
        }
    }

    private fun page(name: String, title: String, scroll: Boolean = true) {
        if (screen == "Camera") provider?.unbindAll()
        settingsStatus = null
        screen = name
        val root = column().apply { setBackgroundColor(this@MainActivity.background) }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left + dp(16), bars.top + dp(8), bars.right + dp(16),
                maxOf(bars.bottom, keyboard.bottom) + dp(8))
            insets
        }
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(heading(title, 30f), LinearLayout.LayoutParams(0, -2, 1f))
            if (name != "Camera") addView(button("Camera") { camera() })
        }
        root.block(top)
        body = column()
        if (scroll) {
            root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

    private fun camera() {
        analysis?.cancel()
        labelTask?.cancel()
        shot = null
        busy = false
        items.clear()
        editing = false
        details = ""
        assumption = ""
        page("Camera", "Eat-me", false)
        body.block(row(button("History") { history() }, button("Statistics") { statistics() }, button("Settings") { settings() }))
        val targetBody = body
        val frame = FrameLayout(this).apply { background = rounded(surface); clipToOutline = true }
        body.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f).apply { bottomMargin = dp(10) })
        val status = text("Opening rear camera…").apply { gravity = Gravity.CENTER }
        frame.addView(status, FrameLayout.LayoutParams(-1, -1))
        body.block(row(
            button("Gallery") { if (!busy) gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            button("Manual entry") { startDraft(); result() }
        ))
        if (!hasCameraPermission()) {
            status.text = "Allow camera access to photograph a meal."
            body.block(button("Allow camera", true) { permission.launch(Manifest.permission.CAMERA) })
            return
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (screen != "Camera" || body !== targetBody || isDestroyed) return@addListener
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                val preview = PreviewView(this).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                }
                val feed = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
                val capture = ImageCapture.Builder().setTargetRotation(frame.display?.rotation ?: android.view.Surface.ROTATION_0).build()
                val camera = cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, feed, capture)
                frame.removeAllViews()
                frame.addView(preview, FrameLayout.LayoutParams(-1, -1))
                val guide = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setStroke(dp(2), Color.WHITE)
                        setColor(Color.TRANSPARENT)
                    }
                    alpha = .55f
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                frame.addView(guide, FrameLayout.LayoutParams(dp(160), dp(160), Gravity.CENTER))
                val shutter = button("Capture meal", true) {
                    if (busy) return@button
                    busy = true
                    val file = File(cacheDir, "capture-${UUID.randomUUID()}.jpg")
                    capture.targetRotation = frame.display?.rotation ?: android.view.Surface.ROTATION_0
                    capture.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), mainExecutor,
                        object : ImageCapture.OnImageSavedCallback {
                            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                                if (screen == "Camera" && body === targetBody && !isDestroyed) {
                                    openPhoto(Uri.fromFile(file), file)
                                } else file.delete()
                            }
                            override fun onError(exception: ImageCaptureException) {
                                file.delete()
                                if (body === targetBody) {
                                    busy = false
                                    toast("Capture failed. Please try again.")
                                }
                            }
                        })
                }
                val light = button("Flash off") {}
                light.isEnabled = camera.cameraInfo.hasFlashUnit()
                light.setOnClickListener {
                    val enabled = capture.flashMode != ImageCapture.FLASH_MODE_ON
                    capture.flashMode = if (enabled) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
                    light.text = if (enabled) "Flash on" else "Flash off"
                }
                body.block(row(light, shutter))
            } catch (_: Exception) {
                status.text = "Rear camera unavailable. You can import a photo or enter a meal."
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun hasCameraPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun startDraft() {
        mealId = UUID.randomUUID().toString()
        items.clear()
        editing = false
        assumption = ""
        details = ""
    }

    private fun openPhoto(uri: Uri, temporary: File? = null) {
        val previous = body
        busy = true
        lifecycleScope.launch {
            try {
                val bitmap = withContext(Dispatchers.IO) {
                    val source = if (temporary == null) ImageDecoder.createSource(contentResolver, uri)
                        else ImageDecoder.createSource(temporary)
                    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        val scale = minOf(1f, 960f / maxOf(info.size.width, info.size.height))
                        decoder.setTargetSize(maxOf(1, (info.size.width * scale).roundToInt()),
                            maxOf(1, (info.size.height * scale).roundToInt()))
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }
                if (body !== previous || screen != "Camera") return@launch
                startDraft()
                shot = bitmap
                if (prefs.getString("model", "Auto") == "Manual") result() else analyze()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { toast("This photo could not be opened.") }
            finally {
                temporary?.delete()
                if (body === previous) busy = false
            }
        }
    }

    private fun photo() {
        shot?.let { bitmap ->
            body.addView(ImageView(this).apply {
                contentDescription = "Meal photograph"
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageBitmap(bitmap)
            }, LinearLayout.LayoutParams(-1, dp(210)))
        }
    }

    private fun analyze() {
        val bitmap = shot ?: return
        page("Analyzing", "Analyzing meal")
        photo()
        body.block(ProgressBar(this))
        body.block(text("Identifying foods on this device…"))
        body.block(button("Cancel and enter manually") {
            analysis?.cancel()
            details = "Analysis canceled"
            result()
        })
        analysis = lifecycleScope.launch {
            val started = SystemClock.elapsedRealtime()
            val response = vision.analyze(bitmap, prefs.getString("model", "Auto") ?: "Auto")
            details = if (response == null) "Local recognition unavailable. Add foods manually or set up a model." +
                    vision.lastError.takeIf { it.isNotBlank() }?.let { "\n\n$it" }.orEmpty()
                else "${response.second} · ${(SystemClock.elapsedRealtime() - started) / 1000f} s" +
                    vision.lastError.takeIf { it.isNotBlank() }?.let { "\n\nTried before:\n$it" }.orEmpty()
            DebugLog.d("result: ${response?.second} items=${response?.first?.portions?.map { it.food.name to it.grams }}")
            if (response != null) {
                assumption = response.first.assumption
                items = withContext(Dispatchers.Default) {
                    response.first.portions.map { portion ->
                        val match = catalog.bestMatch(portion)
                        DebugLog.d("match '${portion.food.name}' (${portion.preparation}) -> ${match?.name}")
                        if (match == null) portion else portion.copy(food = match,
                            preparation = listOf("AI: ${portion.food.name}", portion.preparation).filter { it.isNotBlank() }.joinToString(" · "))
                    }.toMutableList()
                }
                if (items.isEmpty()) details += " · No usable food observations"
            }
            result()
        }
    }

    private fun result() {
        page("Meal", if (editing) "Edit meal" else "Meal estimate")
        photo()
        if (details.isNotEmpty()) {
            body.block(button("Analysis details") {
                AlertDialog.Builder(this).setTitle("Local analysis").setMessage(details)
                    .setPositiveButton("Close", null).show()
            })
        }
        if (details.startsWith("Local recognition") || details.contains("No usable")) {
            body.block(text("Add foods manually or try a clearer photo."))
        }
        if (items.isEmpty()) body.block(text("Add foods and portions to estimate nutrition."))
        if (items.isNotEmpty()) {
            body.block(heading("Full meal · total before eating"))
            body.block(text(nutrition(total(items) { it.grams })))
            if (items.any { it.low != it.high }) {
                val low = total(items) { it.low }[0]
                val high = total(items) { it.high }[0]
                if (prefs.getBoolean("calories", true) && low != null && high != null) {
                    body.block(text("Portion estimate · ${low.roundToInt()}–${high.roundToInt()} kcal"))
                }
            }
            body.block(heading("Foods and portions"))
            items.forEachIndexed { index, item ->
                body.block(button("${item.food.name} · ${item.grams.roundToInt()} g · ${(item.fraction * 100).roundToInt()}% eaten") {
                    editPortion(index)
                })
                if (item.preparation.isNotBlank()) body.block(text(item.preparation))
                if (item.food.source == "unmatched") {
                    body.block(button("Match nutrition") { chooseFood(index) })
                } else {
                    body.block(text(nutrition(total(listOf(item)) { it.grams }) +
                        when (item.food.source) { "label" -> " · User label"; "generic" -> " · Typical values"; else -> " · USDA FDC ${item.food.source}" }, 14f))
                    body.block(button("Change food match") { chooseFood(index) })
                }
            }
            body.block(text(assumption.ifBlank { "Add oil, sauce or dressing separately if included." }))
            body.block(heading("Total eaten"))
            body.block(text(nutrition(total(items) { it.grams * it.fraction })))
        }
        body.block(row(button("Add food") { chooseFood(null) }, button("Add label data") { customFood(null) }))
        if (shot != null) body.block(button("Read package label or barcode") { readPackage() })
        body.block(heading("Meal timing"))
        val clock = Clock.systemDefaultZone()
        val time = LocalTime.now(clock)
        val bedtime = prefs.getString("bedtime", "").orEmpty().takeIf { it.isNotEmpty() }?.let(LocalTime::parse)
        val minutes = bedtime?.let { bedtimeIn(it, clock).toMinutes() }
        body.block(text("Local time · ${time.format(DateTimeFormatter.ofPattern("HH:mm"))}" +
            if (minutes == null) "" else "   ·   Bedtime in ${minutes / 60}h ${minutes % 60}m"))
        if (items.isNotEmpty() && minutes != null && minutes < prefs.getInt("interval", 150)) {
            val first = items.first()
            body.block(text("If you’re hungry and prefer a smaller meal before bed, you could start with about " +
                "${(first.grams / 2).roundToInt()} g of ${first.food.name} and save the rest for later."))
        }
        body.block(heading("Logged today"))
        body.block(text(todayText(), 15f))
        body.block(row(button("Retake") { camera() }, button("Log meal", true) {
            if (items.none { it.grams * it.fraction > 0 }) {
                toast("Enter an amount eaten before logging.")
            } else {
                try {
                    diary.save(mealId, items.toList())
                    history()
                } catch (_: Exception) { toast("Could not save the meal.") }
            }
        }))
        if (shot != null && items.isEmpty()) body.block(button("Retry recognition") { analyze() })
    }

    private fun nutrition(values: List<Double?>): String {
        val labels = listOf("Calories", "Protein", "Carbs", "Fat", "Fiber")
        return nutrients.indices.filter { it != 0 || prefs.getBoolean("calories", true) }.joinToString("  ·  ") { i ->
            val value = values[i]
            val formatted = if (value == null) "Unknown" else if (i == 0) "${value.roundToInt()} kcal"
                else "${formatMeasure(value)} g"
            "${labels[i]}: $formatted"
        }
    }

    private fun todayText(): String {
        val zone = ZoneId.systemDefault()
        val today = java.time.LocalDate.now(zone)
        val meals = diary.all().filter { it.at.atZone(zone).toLocalDate() == today }
        if (meals.isEmpty()) return "No meals logged today."
        return "Today’s total eaten\n" + nutrition(total(meals.flatMap { it.items }) { it.grams * it.fraction }) + "\nLogged meals only"
    }

    private fun field(hint: String, initial: String = "", numeric: Boolean = false) = EditText(this).apply {
        this.hint = hint
        contentDescription = hint
        isSingleLine = true
        if (numeric) inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        setText(initial)
    }

    private fun chooseFood(index: Int?) {
        page("Choose food", "Find food")
        val query = field("Food name · English / Հայերեն / Русский", index?.let {
            items[it].food.name
        }.orEmpty())
        body.block(query)
        body.block(button("Enter nutrition from a label") { customFood(index) })
        val matches = column()
        body.block(matches)
        fun refresh() {
            matches.removeAllViews()
            val found = catalog.search(query.text.toString())
            if (found.isEmpty()) matches.block(text("No match found. Try another name or enter nutrition from a label."))
            found.forEach { food ->
                matches.block(button(food.name) {
                    if (index == null) items.add(Portion(food, 100.0))
                    else items[index] = items[index].copy(food = food)
                    result()
                    editPortion(index ?: items.lastIndex)
                })
            }
        }
        query.doAfterTextChanged { refresh() }
        refresh()
    }

    private fun readPackage() {
        val photo = shot ?: return
        if (labelTask?.isActive == true) return
        val currentBody = body
        val scanning = text("Reading the label on this device…")
        body.block(scanning)
        labelTask = lifecycleScope.launch {
            try {
                val scan = scanPackage(photo)
                if (body !== currentBody) return@launch
                val message = buildString {
                    if (scan.barcode != null) append("Barcode: ${scan.barcode}\n")
                    if (scan.text.isNotBlank()) append(scan.text)
                    if (isEmpty()) append("No readable text or product barcode. Try a close-up or enter values manually.")
                }
                val content = ScrollView(this@MainActivity).apply {
                    addView(text(message).apply {
                        setPadding(dp(20), dp(12), dp(20), dp(12))
                        setTextIsSelectable(true)
                    })
                }
                AlertDialog.Builder(this@MainActivity).setTitle("Review package information")
                    .setView(content).setNegativeButton("Close", null)
                    .setPositiveButton("Enter per 100 g") { _, _ -> customFood(null, scan.text) }.show()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { toast("Could not read the package. Enter label values manually.") }
            finally { currentBody.removeView(scanning) }
        }
    }

    private fun customFood(index: Int?, reference: String = "") {
        val layout = column().apply { setPadding(dp(14), 0, dp(14), 0) }
        val previous = index?.let { items[it] }
        val name = field("Food name", previous?.food?.name.orEmpty())
        layout.block(name)
        if (reference.isNotBlank()) layout.block(text(reference.take(1400), 14f))
        val entries = nutrients.map { nutrient -> field("$nutrient per 100 g", numeric = true).also { layout.block(it) } }
        val dialog = AlertDialog.Builder(this).setTitle("Label values per 100 g")
            .setView(ScrollView(this).apply { addView(layout) }).setNegativeButton("Cancel", null)
            .setPositiveButton("Add", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val label = name.text.toString().trim()
                val values = entries.map { it.text.toString().toDoubleOrNull() }
                if (label.length !in 1..150 || entries.withIndex().any { (i, entry) ->
                        entry.text.isNotBlank() && (values[i] == null || values[i]!! !in 0.0..1000.0)
                    }) {
                    toast("Enter a food name and valid nonnegative values.")
                    return@setOnClickListener
                }
                val food = Food(label, "label", values)
                if (index == null) items.add(Portion(food, 100.0))
                else items[index] = items[index].copy(food = food)
                dialog.dismiss()
                result()
                editPortion(index ?: items.lastIndex)
            }
        }
        dialog.show()
    }

    private var activePortionDialog: AlertDialog? = null

    private fun editPortion(index: Int) {
        val item = items[index]
        val layout = column().apply { setPadding(dp(14), 0, dp(14), 0) }
        val grams = field("Full amount in grams", item.grams.toString(), true)
        val fraction = field("Percent eaten", (item.fraction * 100).roundToInt().toString(), true)
        val prep = field("Preparation", item.preparation)
        layout.block(grams)
        layout.block(fraction)
        layout.block(row(*listOf("¼" to 25, "½" to 50, "¾" to 75, "All" to 100).map { (label, value) ->
            button(label) { fraction.setText(value.toString()) }
        }.toTypedArray()))
        layout.block(prep)
        layout.block(button("Change food or label values") {
            activePortionDialog?.dismiss()
            chooseFood(index)
        })
        val dialog = AlertDialog.Builder(this).setTitle(item.food.name).setView(layout)
            .setNegativeButton("Cancel", null).setNeutralButton("Remove") { _, _ -> items.removeAt(index); result() }
            .setPositiveButton("Apply", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val weight = grams.text.toString().toDoubleOrNull()
                val percent = fraction.text.toString().toDoubleOrNull()
                val preparation = prep.text.toString().trim()
                if (weight == null || weight !in 0.1..5000.0 || percent == null ||
                    percent !in 0.0..100.0 || preparation.length > 80) {
                    toast("Use 0.1–5000 g, 0–100% eaten and a short preparation description.")
                    return@setOnClickListener
                }
                val unchanged = weight == item.grams
                items[index] = item.copy(grams = weight, fraction = percent / 100, preparation = preparation,
                    low = if (unchanged) item.low else weight, high = if (unchanged) item.high else weight)
                dialog.dismiss()
                result()
            }
        }
        activePortionDialog = dialog
        dialog.setOnDismissListener { activePortionDialog = null }
        dialog.show()
    }

    private fun measurementJson(): JSONObject = try {
        JSONObject(prefs.getString("measurements", "{}").orEmpty())
    } catch (_: Exception) { JSONObject() }

    private fun measurements(): Map<LocalDate, JSONObject> {
        val data = measurementJson()
        return data.keys().asSequence().mapNotNull { key ->
            try { LocalDate.parse(key) to data.getJSONObject(key) } catch (_: Exception) { null }
        }.toMap()
    }

    private fun measurementText(entry: JSONObject): String {
        val weight = entry.optDouble("weight", Double.NaN)
        val height = entry.optDouble("height", Double.NaN)
        val fat = entry.optDouble("fat", Double.NaN)
        val waist = entry.optDouble("waist", Double.NaN)
        return buildList {
            if (weight.isFinite()) add("${formatMeasure(weight)} kg")
            if (height.isFinite()) add("${formatMeasure(height)} cm tall")
            if (weight.isFinite() && height.isFinite() && height > 0) add("BMI ${formatMeasure(weight / ((height / 100) * (height / 100)))}")
            if (fat.isFinite()) add("${formatMeasure(fat)}% body fat")
            if (waist.isFinite()) add("${formatMeasure(waist)} cm waist")
        }.joinToString(" · ")
    }

    private fun formatMeasure(value: Double) = String.format(java.util.Locale.getDefault(), "%.1f", value)

    private fun statistics() {
        page("Statistics", "Progress")
        val meals = diary.all()
        val zone = ZoneId.systemDefault()
        val entries = measurements()
        val latest = entries.entries.maxByOrNull { it.key }
        body.block(text("Your meals and measurements, together in one calendar.", 15f))
        if (latest != null) {
            body.block(heading("Latest measurements", 20f))
            body.block(text("${latest.key.format(DateTimeFormatter.ofPattern("MMM d, yyyy"))} · ${measurementText(latest.value)}"))
            val weights = entries.entries.sortedBy { it.key }.mapNotNull { e ->
                e.value.optDouble("weight", Double.NaN).takeIf { it.isFinite() }?.let { e.key to it }
            }
            if (weights.size > 1) {
                val change = weights.last().second - weights.first().second
                body.block(text("Weight change since ${weights.first().first.format(DateTimeFormatter.ofPattern("MMM d, yyyy"))}: ${if (change > 0) "+" else ""}${formatMeasure(change)} kg"))
            }
        }
        body.block(button("Add or update today's measurements", true) { statsDay = LocalDate.now(); editMeasurements(statsDay) })
        body.block(row(button("‹ Previous") { statsMonth = statsMonth.minusMonths(1); statistics() },
            button(statsMonth.format(DateTimeFormatter.ofPattern("MMMM yyyy"))) {},
            button("Next ›") { statsMonth = statsMonth.plusMonths(1); statistics() }))
        val monthMeals = meals.filter { YearMonth.from(it.at.atZone(zone)) == statsMonth }
        body.block(text("${monthMeals.size} meals logged this month" + if (monthMeals.isEmpty()) "" else "\n" + nutrition(total(monthMeals.flatMap { it.items }) { it.grams * it.fraction })))
        body.block(text("Tap a day to see its meals or update measurements. ● Meal  ◆ Measurements", 13f))
        body.block(row(*listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun").map { label -> text(label, 12f).apply { gravity = Gravity.CENTER } }.toTypedArray()))
        val first = statsMonth.atDay(1)
        val offset = first.dayOfWeek.value - 1
        val count = statsMonth.lengthOfMonth()
        for (week in 0 until ((offset + count + 6) / 7)) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (weekday in 0..6) {
                val number = week * 7 + weekday - offset + 1
                val cell = if (number in 1..count) {
                    val date = statsMonth.atDay(number)
                    val hasMeal = meals.any { it.at.atZone(zone).toLocalDate() == date }
                    val hasMeasurement = entries.containsKey(date)
                    button("$number\n${if (hasMeal) "●" else ""}${if (hasMeasurement) "◆" else ""}", date == LocalDate.now()) { statsDay = date; dayDetails(date) }.apply {
                        textSize = 12f; setPadding(0, 0, 0, 0); minHeight = dp(50); minimumHeight = dp(50)
                        contentDescription = "$date${if (hasMeal) ", meals logged" else ""}${if (hasMeasurement) ", measurements recorded" else ""}"
                    }
                } else View(this)
                line.addView(cell, LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(2) })
            }
            body.block(line)
        }
        body.block(text("Nutrition totals use amounts eaten; missing values are shown as unknown.", 13f))
    }

    private fun dayDetails(date: LocalDate) {
        statsDay = date
        statsMonth = YearMonth.from(date)
        page("Day details", date.format(DateTimeFormatter.ofPattern("MMM d, yyyy")))
        body.block(button("‹ Calendar") { statistics() })
        val entry = measurements()[date]
        body.block(heading("Body measurements"))
        body.block(text(entry?.let { measurementText(it) } ?: "No measurements recorded."))
        body.block(button(if (entry == null) "Add measurements" else "Edit measurements") { editMeasurements(date) })
        if (entry != null) body.block(button("Delete measurements") {
            confirm("Delete measurements for this day?") {
                val data = measurementJson(); data.remove(date.toString())
                prefs.edit().putString("measurements", data.toString()).apply(); dayDetails(date)
            }
        })
        val meals = diary.all().filter { it.at.atZone(ZoneId.systemDefault()).toLocalDate() == date }
        body.block(heading("Meals"))
        if (meals.isEmpty()) body.block(text("No meals logged on this day."))
        else {
            body.block(text("Day total eaten\n" + nutrition(total(meals.flatMap { it.items }) { it.grams * it.fraction })))
            meals.forEach { meal ->
                body.block(heading(meal.at.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm")), 18f))
                body.block(text(meal.items.joinToString { "${it.food.name} · ${(it.grams * it.fraction).roundToInt()} g" }))
                body.block(text(nutrition(total(meal.items) { it.grams * it.fraction }), 14f))
                body.block(button("Edit meal") { editing = true; mealId = meal.id; items = meal.items.toMutableList(); details = ""; assumption = ""; result() })
            }
        }
    }

    private fun editMeasurements(date: LocalDate) {
        val entries = measurements()
        val existing = entries[date]
        val prior = entries.filter { (day, value) -> !day.isAfter(date) && value.has("height") }.maxByOrNull { it.key }?.value
        val layout = column().apply { setPadding(dp(20), 0, dp(20), 0) }
        layout.block(text("Measurements for ${date.format(DateTimeFormatter.ofPattern("MMM d, yyyy"))}. Height is carried forward; other fields are optional."))
        fun initial(key: String, carry: Boolean = false): String {
            val value = (existing ?: if (carry) prior else null)?.optDouble(key, Double.NaN) ?: Double.NaN
            return if (value.isFinite()) value.toString() else ""
        }
        val weight = field("Weight (kg)", initial("weight"), true)
        val height = field("Height (cm)", initial("height", true), true)
        val fat = field("Body fat (%)", initial("fat"), true)
        val waist = field("Waist (cm)", initial("waist"), true)
        listOf(weight, height, fat, waist).forEach { layout.block(it) }
        val dialog = AlertDialog.Builder(this).setTitle("Body measurements").setView(ScrollView(this).apply { addView(layout) })
            .setNegativeButton("Cancel", null).setPositiveButton("Save", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val fields = listOf(Triple("weight", weight, 1.0..500.0), Triple("height", height, 30.0..300.0), Triple("fat", fat, 0.0..100.0), Triple("waist", waist, 1.0..300.0))
                val data = JSONObject()
                for ((key, input, range) in fields) {
                    val raw = input.text.toString().trim().replace(',', '.')
                    if (raw.isNotEmpty()) {
                        val value = raw.toDoubleOrNull()
                        if (value == null || !value.isFinite() || value !in range) { input.error = "Enter a valid value"; return@setOnClickListener }
                        data.put(key, value)
                    }
                }
                if (data.length() == 0) { toast("Enter at least one measurement."); return@setOnClickListener }
                val all = measurementJson(); all.put(date.toString(), data)
                prefs.edit().putString("measurements", all.toString()).apply()
                dialog.dismiss(); dayDetails(date)
            }
        }
        dialog.show()
    }

    private fun history() {
        shot = null
        page("History", "Meal diary")
        body.block(text(todayText()))
        body.block(button("Export JSON") { export.launch("eat-me-diary.json") })
        val meals = diary.all()
        if (meals.isEmpty()) body.block(text("Your saved meals will appear here."))
        meals.forEach { meal ->
            val at = meal.at.atZone(ZoneId.of(meal.zone)).format(DateTimeFormatter.ofPattern("MMM d · HH:mm"))
            body.block(heading(at))
            body.block(text(meal.items.joinToString { "${it.food.name} · ${(it.grams * it.fraction).roundToInt()} g eaten" }))
            body.block(text("Meal total eaten\n" + nutrition(total(meal.items) { it.grams * it.fraction })))
            body.block(row(button("Edit") {
                editing = true
                mealId = meal.id
                items = meal.items.toMutableList()
                details = ""
                assumption = ""
                result()
            }, button("Delete") {
                confirm("Delete this meal?") { diary.delete(meal.id); history() }
            }))
        }
    }

    private fun settings() {
        page("Settings", "Settings")
        val enabled = prefs.getBoolean("waterReminder", false)
        body.block(heading("Water reminder"))
        body.block(text("A reminder about every 2 hours between 9:00 and 22:00. Timing may vary with battery settings."))
        body.block(button(if (enabled) "Water reminders · On" else "Water reminders · Off") {
            val next = !enabled
            prefs.edit().putBoolean("waterReminder", next).apply()
            WaterReminder.update(this, next)
            if (next && android.os.Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else settings()
        })
        val current = prefs.getString("model", "Auto")
        body.block(heading("Local recognition"))
        body.block(text("Auto uses compatible Gemini Nano already available through Android first. Gemma is a separate fallback."))
        body.block(button("Model mode · $current") {
            val choices = arrayOf("Auto", "Gemini Nano", "Gemma", "Manual")
            AlertDialog.Builder(this).setTitle("Choose model").setSingleChoiceItems(choices, choices.indexOf(current)) { dialog, i ->
                prefs.edit().putString("model", choices[i]).apply()
                dialog.dismiss()
                settings()
            }.setNegativeButton("Cancel", null).show()
        })
        val state = text("Checking system model…")
        settingsStatus = state
        body.block(state)
        val nanoButton = button("Set up Gemini Nano") {
            modelTask = lifecycleScope.launch {
                try {
                    vision.prepareNano { settingsStatus?.text = it }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { toast("Gemini Nano setup failed.") }
                finally {
                    modelTask = null
                    if (screen == "Settings" && !isDestroyed) settings()
                }
            }
            settings()
        }
        nanoButton.isEnabled = false
        body.block(nanoButton)
        if (modelTask == null) lifecycleScope.launch {
            val status = try { vision.nanoStatus() } catch (_: kotlinx.coroutines.TimeoutCancellationException) { -1 }
            catch (e: CancellationException) { throw e } catch (_: Exception) { -1 }
            if (settingsStatus === state && modelTask == null) {
                state.text = when (status) {
                    FeatureStatus.AVAILABLE -> "Gemini Nano · Ready"
                    FeatureStatus.DOWNLOADABLE -> "Gemini Nano · Setup available"
                    FeatureStatus.DOWNLOADING -> "Gemini Nano · System download in progress"
                    else -> "Gemini Nano · Unavailable on this device"
                }
                nanoButton.isEnabled = status == FeatureStatus.DOWNLOADABLE
            }
        } else {
            state.text = "Model setup in progress…"
            body.block(button("Cancel setup") { modelTask?.cancel() })
        }
        body.block(heading("Vision model (Gemma)"))
        val downloading = vision.downloadProgress()
        val copying = importPercent
        val modelState = text(when {
            copying != null -> "Importing model… $copying%"
            downloading != null -> "Downloading Gemma… $downloading% (continues in the background)"
            vision.installed -> "Ready · ${vision.modelName} · ${(vision.active?.length() ?: 0) / 1_000_000} MB"
            !vision.supported -> "Requires a 64-bit ARM device."
            else -> "Not installed. Download Gemma 4 E2B (2.59 GB, once; Wi-Fi is better), or import any LiteRT-LM .litertlm vision model file. Without a model, photos are recognized by simple image labels."
        })
        body.block(modelState)
        if (copying != null || downloading != null) lifecycleScope.launch {
            kotlinx.coroutines.delay(1500)
            if (screen == "Settings" && settingsStatus === state && !isDestroyed) settings()
        }
        if (downloading != null) body.block(button("Cancel download") { vision.cancelDownload(); settings() })
        if (copying == null && downloading == null && vision.supported) {
            if (vision.installed) body.block(button("Delete model") {
                confirm("Delete the installed model?") {
                    lifecycleScope.launch { vision.deleteModels(); settings() }
                }
            })
            body.block(row(button(if (vision.installed) "Download Gemma again" else "Download Gemma") {
                AlertDialog.Builder(this).setTitle("Download Gemma 4 E2B?")
                    .setMessage("Downloads 2.59 GB with Android's download manager. It continues in the background with a notification; you can leave Eat-me.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Download") { _, _ ->
                        vision.download()?.let { toast(it) }
                        settings()
                    }.show()
            }, button("Import model file") {
                try {
                    importModel.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    })
                } catch (_: android.content.ActivityNotFoundException) { toast("Android Files is unavailable.") }
            }))
        }
        vision.lastError.takeIf { it.isNotBlank() }?.let { body.block(text("Last problem: $it", 13f)) }
        body.block(heading("Meal preferences"))
        val bedtime = prefs.getString("bedtime", "").orEmpty()
        body.block(button("Bedtime · ${bedtime.ifBlank { "Unset" }}") {
            val fields = column().apply { setPadding(dp(14), 0, dp(14), 0) }
            val input = field("Bedtime HH:mm", bedtime)
            val interval = field("Preferred meal-to-bed minutes", prefs.getInt("interval", 150).toString(), true)
            fields.block(input)
            fields.block(interval)
            val dialog = AlertDialog.Builder(this).setTitle("Meal timing").setView(fields)
                .setNegativeButton("Cancel", null).setPositiveButton("Save", null).create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val clockTime = input.text.toString().trim()
                    val length = interval.text.toString().toIntOrNull()
                    if ((clockTime.isNotEmpty() && (!clockTime.matches(Regex("[0-9]{2}:[0-9]{2}")) ||
                                runCatching { LocalTime.parse(clockTime) }.isFailure)) || length == null || length !in 0..720) {
                        toast("Use HH:mm and a preferred interval of 0–720 minutes.")
                    } else {
                        prefs.edit().putString("bedtime", clockTime).putInt("interval", length).apply()
                        dialog.dismiss()
                        settings()
                    }
                }
            }
            dialog.show()
        })
        val showCalories = prefs.getBoolean("calories", true)
        body.block(button(if (showCalories) "Hide calories" else "Show calories") {
            prefs.edit().putBoolean("calories", !showCalories).apply()
            settings()
        })
        body.block(heading("Debug"))
        body.block(text("Save the last 5 minutes of the app log (recognition steps, model answers, errors) to send for fixing.", 13f))
        body.block(button("Save debug log (last 5 min)") {
            saveLog.launch("eat-me-log-${java.time.LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))}.txt")
        })
        body.block(heading("Privacy"))
        body.block(text("Photos stay on this device. The diary stores food and portion data."))
        body.block(button("Delete all meals") { confirm("Delete all saved meals?") { diary.clear(); toast("Diary deleted") } })
    }

    private fun confirm(message: String, action: () -> Unit) {
        AlertDialog.Builder(this).setMessage(message).setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ -> action() }.show()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
