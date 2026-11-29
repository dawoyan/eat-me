package com.dawoyan.eatme

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/** How a day went against the calorie goal. */
enum class DayState(val color: Int, val label: String) {
    GREEN(0xFF2E9E5B.toInt(), "On target"),
    YELLOW(0xFFC9A227.toInt(), "A little over"),
    RED(0xFFC2453A.toInt(), "Over the goal"),
    NONE(0xFF1D2B24.toInt(), "Nothing logged"),
}

object DayGoal {
    /** Green up to the goal, yellow up to 15 % over, red beyond. Too little logged (under 40 %) is yellow too. */
    fun state(kcal: Double?, goal: Int): DayState = when {
        kcal == null || kcal <= 0 -> DayState.NONE
        kcal > goal * 1.15 -> DayState.RED
        kcal > goal || kcal < goal * 0.4 -> DayState.YELLOW
        else -> DayState.GREEN
    }

    fun goal(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("kcalGoal", 2000)

    /** Calories eaten per day (known values only). */
    fun byDay(meals: List<Meal>, zone: ZoneId = ZoneId.systemDefault()): Map<LocalDate, Double> =
        meals.groupBy { it.at.atZone(zone).toLocalDate() }
            .mapValues { (_, day) -> day.flatMap { it.items }.sumOf { p -> (p.food.values[0] ?: 0.0) * p.grams * p.fraction / 100 } }

    /** After a meal is logged: tells "enough for today" once per day when the goal is reached. */
    fun checkEnough(context: Context, meals: List<Meal>) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("enoughNotice", true)) return
        val today = LocalDate.now()
        val eaten = byDay(meals)[today] ?: return
        val goal = goal(context)
        DebugLog.d("today ${eaten.roundToInt()} / $goal kcal")
        if (eaten < goal || prefs.getString("enoughDay", "") == today.toString()) return
        prefs.edit().putString("enoughDay", today.toString()).apply()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel("enough", "Daily goal reached", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(context, 7, Intent(context, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, "enough").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Enough for today ✋")
            .setContentText("${eaten.roundToInt()} of $goal kcal eaten. Your daily goal is reached.")
            .setContentIntent(open).setAutoCancel(true).build()
        try { NotificationManagerCompat.from(context).notify(43, n) } catch (_: SecurityException) { }
    }
}
