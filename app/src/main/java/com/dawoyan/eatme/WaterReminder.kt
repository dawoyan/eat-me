package com.dawoyan.eatme

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.time.LocalTime

object WaterReminder {
    fun update(context: Context, enabled: Boolean) {
        val intent = PendingIntent.getBroadcast(context, 42, Intent(context, WaterReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.cancel(intent)
        if (enabled) alarm.setInexactRepeating(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + AlarmManager.INTERVAL_HOUR * 2, AlarmManager.INTERVAL_HOUR * 2, intent)
    }
}

class WaterReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            WaterReminder.update(context, context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("waterReminder", false))
            return
        }
        if (!context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("waterReminder", false) || LocalTime.now().hour !in 9..21) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel("water", "Water reminders", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, "water").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Time for water").setContentText("Take a moment to drink some water.")
            .setContentIntent(open).setAutoCancel(true).build()
        try { NotificationManagerCompat.from(context).notify(42, notification) } catch (_: SecurityException) { }
    }
}
