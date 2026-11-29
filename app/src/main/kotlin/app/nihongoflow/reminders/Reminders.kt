package app.nihongoflow.reminders

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.nihongoflow.MainActivity
import app.nihongoflow.NihongoFlowApplication
import app.nihongoflow.R
import app.nihongoflow.core.workload.PlanMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * One gentle daily reminder, only on days with something to study, never a streak or a
 * count of what was missed. Off until the learner switches it on.
 */
object Reminders {
    private const val CHANNEL = "daily"
    private const val PREFS = "reminders"

    data class Setting(val on: Boolean, val hour: Int, val minute: Int)

    fun setting(context: Context): Setting {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Setting(p.getBoolean("on", false), p.getInt("hour", 19), p.getInt("minute", 0))
    }

    fun save(context: Context, setting: Setting) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("on", setting.on).putInt("hour", setting.hour).putInt("minute", setting.minute).apply()
        schedule(context)
    }

    fun canNotify(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Sets (or clears) the next alarm. Inexact, so the phone can batch it to save battery. */
    fun schedule(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = PendingIntent.getBroadcast(
            context, 0, Intent(context, ReminderReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        alarms.cancel(pending)
        val s = setting(context)
        if (!s.on) return
        val next = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, s.hour); set(Calendar.MINUTE, s.minute); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 60_000) add(Calendar.DAY_OF_YEAR, 1)
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.timeInMillis, pending)
    }

    internal fun show(context: Context, text: String) {
        if (!canNotify(context)) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Daily reminder", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Nihongo Flow")
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(1, n) }
    }
}

/** Fires at the reminder time and after a restart (to set the alarm again). */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Reminders.schedule(context)
            return
        }
        val done = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val study = (context.applicationContext as NihongoFlowApplication).container.study
                val plan = runCatching { study.plan() }.getOrNull()
                // Only on a normal, recovery or casual-holiday day with cards waiting: never on a
                // full holiday, a pause, a rest day, or once today's session is done.
                val remind = plan != null && plan.queue.isNotEmpty() &&
                    plan.mode in setOf(PlanMode.NORMAL, PlanMode.RECOVERY, PlanMode.CASUAL_HOLIDAY)
                if (remind) {
                    val minutes = plan!!.estimatedMinutes.coerceAtLeast(1)
                    Reminders.show(context, "A short session is ready when you are, about $minutes min.")
                }
            } finally {
                Reminders.schedule(context)
                done.finish()
            }
        }
    }
}
