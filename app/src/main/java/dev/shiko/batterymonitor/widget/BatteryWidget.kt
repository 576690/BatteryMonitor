package dev.shiko.batterymonitor.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.BatteryManager
import android.widget.RemoteViews
import dev.shiko.batterymonitor.R
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.max

internal val metrics = intArrayOf(R.string.widget_temp, R.string.widget_level, R.string.widget_volt,
    R.string.widget_current, R.string.widget_power)

internal val homeIntervals = listOf(3, 6, 9, 15, 30, 60)
internal fun Context.homeInterval() = getSharedPreferences("widget_refresh", Context.MODE_PRIVATE)
    .getInt("seconds", 15).takeIf { it in homeIntervals } ?: 15

internal fun Context.settings(id: Int) = getSharedPreferences("widget_$id", Context.MODE_PRIVATE)
internal fun Context.image(id: Int, kind: String) = File(noBackupFilesDir, "widget_${id}_$kind.png")

internal data class Style(
    val left: Int = 0, val right: Int = 1, val opacity: Int = 88,
    val card: Int = Color.rgb(21, 35, 52),
    val values: Int = Color.WHITE,
) {
    fun background(photo: Bitmap?): Bitmap {
        val w = 192
        val h = 84
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawColor(card)
        if (photo != null) {
            val scale = max(w.toFloat() / photo.width, h.toFloat() / photo.height)
            val dx = (w - scale * photo.width) / 2
            val dy = (h - scale * photo.height) / 2
            canvas.drawBitmap(photo, null, RectF(dx, dy, w - dx, h - dy), paint)
            canvas.drawColor((card and 0xffffff) or 0x60000000)
        }
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        paint.shader = android.graphics.BitmapShader(bitmap, android.graphics.Shader.TileMode.CLAMP,
            android.graphics.Shader.TileMode.CLAMP)
        paint.alpha = opacity * 255 / 100
        Canvas(result).drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), 23f, 23f, paint)
        return result
    }

    companion object {
        fun load(context: Context, id: Int): Style = with(context.settings(id)) {
            val d = Style()
            fun metric(key: String, fallback: Int) =
                getInt(key, fallback).takeIf { it in metrics.indices } ?: fallback
            Style(metric("left", d.left), metric("right", d.right), getInt("opacity", d.opacity),
                getInt("card", d.card), getInt("values", d.values))
        }
    }
}

// The sticky battery broadcast can lag behind sysfs. Read a bounded tail only,
// ignoring incomplete lines, old samples and timestamps from before a clock correction.
private fun freshTemperature(context: Context): Int? {
    val direct = runCatching {
        File("/sys/class/power_supply/battery/temp").bufferedReader().use { it.readLine()?.trim()?.toIntOrNull() }
    }.getOrNull()
    if (direct != null) return direct
    return runCatching {
        RandomAccessFile(File(context.filesDir, "monitor/samples.log"), "r").use { log ->
            val end = log.length()
            val start = (end - 2048L).coerceAtLeast(0)
            val bytes = ByteArray((end - start).toInt())
            log.seek(start)
            log.readFully(bytes)
            val now = System.currentTimeMillis() / 1000
            bytes.decodeToString().split('\n').dropLast(1).drop(if (start > 0) 1 else 0)
                .asReversed().firstNotNullOfOrNull { line ->
                    val fields = line.split('|')
                    val timestamp = fields.first().toLongOrNull() ?: return@firstNotNullOfOrNull null
                    if (fields.size < 9 || now - timestamp !in 0L..20L) null else fields[5].toIntOrNull()
                }
        }
    }.getOrNull()
}

internal fun readings(context: Context): List<String> {
    val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    fun extra(key: String) = battery?.takeIf { it.hasExtra(key) }?.getIntExtra(key, 0)
    val temp = freshTemperature(context) ?: extra(BatteryManager.EXTRA_TEMPERATURE)
    val level = extra(BatteryManager.EXTRA_LEVEL)
    val scale = extra(BatteryManager.EXTRA_SCALE)
    val mv = extra(BatteryManager.EXTRA_VOLTAGE)?.takeIf { it > 0 }
    val ma = context.getSystemService(BatteryManager::class.java)
        .getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        .takeUnless { it == Int.MIN_VALUE }?.div(1000.0)
    return listOf(
        temp?.let { "%.1f°C".format(it / 10.0) },
        if (level != null && level >= 0 && scale != null && scale > 0) "${level * 100 / scale}%" else null,
        mv?.let { "%.2f V".format(it / 1000.0) },
        ma?.let { "%.0f mA".format(it) },
        if (mv != null && ma != null) "%.2f W".format(abs(ma) * mv / 1e6) else null,
    ).map { it ?: "—" }
}

class BatteryWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != HOME_REFRESH) {
            super.onReceive(context, intent)
            return
        }
        // Keep the card bitmap and click handlers cached in the launcher.
        val manager = AppWidgetManager.getInstance(context)
        val ids = activeIds(context).filter { context.settings(it).getBoolean("auto", false) }
        if (ids.isEmpty()) {
            syncLauncher(context)
            return
        }
        val data = readings(context)
        for (id in ids) {
            val style = Style.load(context, id)
            val views = RemoteViews(context.packageName, R.layout.battery_widget)
            views.setTextViewText(R.id.metric0, data[style.left])
            views.setTextViewText(R.id.metric1, data[style.right])
            manager.partiallyUpdateAppWidget(intArrayOf(id), views)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        syncLauncher(context)
        val values = readings(context)
        for (id in ids) render(context, id, values)
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        for (id in ids) {
            context.deleteSharedPreferences("widget_$id")
            context.image(id, "photo").delete()
            context.image(id, "background").delete()
            context.image(id, "card").delete()
        }
        syncLauncher(context)
    }

    companion object {
        private const val HOME_REFRESH = "dev.shiko.batterymonitor.HOME_REFRESH"

        private fun activeIds(context: Context) = AppWidgetManager.getInstance(context)
            .getAppWidgetIds(ComponentName(context, BatteryWidget::class.java))

        // The existing sampler already knows the foreground package. Publish the launcher
        // package and shared interval, and remove the marker when the last opt-in widget is gone.
        internal fun syncLauncher(context: Context) {
            val marker = File(context.filesDir, "widget-home")
            val enabled = activeIds(context).any { context.settings(it).getBoolean("auto", false) }
            if (!enabled) {
                marker.delete()
                return
            }
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .resolveActivity(context.packageManager)?.packageName
            if (home == null || home == "android") {
                marker.delete()
                return
            }
            runCatching {
                val contents = home + " " + context.homeInterval() + "\n"
                if (!marker.exists() || marker.readText() != contents) marker.writeText(contents)
            }.onFailure { marker.delete() }
        }

        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, BatteryWidget::class.java))
            if (ids.isNotEmpty()) BatteryWidget().onUpdate(context, manager, ids)
        }

        internal fun render(context: Context, id: Int, data: List<String> = readings(context)) {
            val style = Style.load(context, id)
            val views = RemoteViews(context.packageName, R.layout.battery_widget)
            val card = context.image(id, "background").takeIf(File::exists)?.let { BitmapFactory.decodeFile(it.path) }
                ?: style.background(context.image(id, "photo").takeIf(File::exists)?.let { BitmapFactory.decodeFile(it.path) })
            views.setImageViewBitmap(R.id.card, card)
            views.setTextViewText(R.id.metric0, data[style.left])
            views.setTextViewText(R.id.metric1, data[style.right])
            views.setTextColor(R.id.metric0, style.values)
            views.setTextColor(R.id.metric1, style.values)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val edit = Intent(context, WidgetSettings::class.java)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            val refresh = Intent(context, BatteryWidget::class.java)
                .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, intArrayOf(id))
            views.setOnClickPendingIntent(R.id.metric0, PendingIntent.getBroadcast(context, id, refresh, flags))
            views.setOnClickPendingIntent(R.id.metric1, PendingIntent.getActivity(context, id, edit, flags))
            AppWidgetManager.getInstance(context).updateAppWidget(id, views)
        }
    }
}
