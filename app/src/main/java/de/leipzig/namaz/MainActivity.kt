package de.leipzig.namaz

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

data class PrayerTime(val name: String, val time: String)

object PrayerFetcher {
    private const val BASE_URL = "https://leipziger-moschee.de"
    private const val PREFS = "namaz_prefs"
    private const val KEY_CHUNK_URL = "chunk_url"
    private const val KEY_CACHED_DATE = "cached_date"
    private const val KEY_CACHED_DATA = "cached_data"

    private fun getTodayStr(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    private fun httpGet(urlStr: String): String? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseEntry(jsText: String, today: String): List<PrayerTime>? {
        val marker = "date:\"$today\""
        val idx = jsText.indexOf(marker)
        if (idx == -1) return null
        val end = (idx + 280).coerceAtMost(jsText.length)
        val block = jsText.substring(idx, end)

        val keys = listOf(
            "fajr" to "Fajr",
            "dhuhr" to "Dhuhr",
            "asr" to "Asr",
            "maghrib" to "Maghrib",
            "isha" to "Isha"
        )
        val result = mutableListOf<PrayerTime>()
        for ((key, label) in keys) {
            val match = Regex("""$key:"(\d{2}:\d{2})"""").find(block)
            if (match != null) {
                result.add(PrayerTime(label, match.groupValues[1]))
            }
        }
        return if (result.size == 5) result else null
    }

    private fun parseHtmlFallback(html: String): List<PrayerTime> {
        val names = listOf("Fajr", "Dhuhr", "Asr", "Maghrib", "Isha")
        val result = mutableListOf<PrayerTime>()
        for (name in names) {
            val idx = html.indexOf("$name</span>")
            if (idx != -1) {
                val end = (idx + 200).coerceAtMost(html.length)
                val chunk = html.substring(idx, end)
                val match = Regex("""\d{2}:\d{2}""").find(chunk)
                if (match != null) {
                    result.add(PrayerTime(name, match.value))
                }
            }
        }
        return result
    }

    private fun saveCache(context: Context, today: String, list: List<PrayerTime>) {
        val encoded = list.joinToString(";") { "${it.name}=${it.time}" }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_CACHED_DATE, today)
            .putString(KEY_CACHED_DATA, encoded)
            .apply()
    }

    private fun loadCache(context: Context, today: String): List<PrayerTime>? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_CACHED_DATE, null) != today) return null
        val raw = prefs.getString(KEY_CACHED_DATA, null) ?: return null
        val list = raw.split(";").mapNotNull {
            val parts = it.split("=")
            if (parts.size == 2) PrayerTime(parts[0], parts[1]) else null
        }
        return if (list.size == 5) list else null
    }

    fun fetchPrayers(context: Context): List<PrayerTime> {
        val today = getTodayStr()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cachedChunk = prefs.getString(KEY_CHUNK_URL, null)

        if (!cachedChunk.isNullOrEmpty()) {
            val jsText = httpGet(cachedChunk)
            if (jsText != null) {
                val parsed = parseEntry(jsText, today)
                if (parsed != null) {
                    saveCache(context, today, parsed)
                    return parsed
                }
            }
        }

        val html = httpGet("$BASE_URL/")
        if (html != null) {
            val chunkPaths = Regex("""/_next/static/chunks/[^"'\\]+""")
                .findAll(html)
                .map { it.value }
                .filter { it.contains(".js") }
                .distinct()
                .toList()

            for (path in chunkPaths) {
                val fullUrl = "$BASE_URL$path"
                val jsText = httpGet(fullUrl) ?: continue
                if (jsText.contains("getTodaysPrayerTimes")) {
                    prefs.edit().putString(KEY_CHUNK_URL, fullUrl).apply()
                    val parsed = parseEntry(jsText, today)
                    if (parsed != null) {
                        saveCache(context, today, parsed)
                        return parsed
                    }
                }
            }

            val fallback = parseHtmlFallback(html)
            if (fallback.isNotEmpty()) {
                saveCache(context, today, fallback)
                return fallback
            }
        }

        return loadCache(context, today) ?: emptyList()
    }

    fun getNextPrayerIndex(prayers: List<PrayerTime>): Int {
        if (prayers.isEmpty()) return 0
        val cal = Calendar.getInstance()
        val currentMinutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        for (i in prayers.indices) {
            val parts = prayers[i].time.split(":")
            if (parts.size == 2) {
                val m = parts[0].toInt() * 60 + parts[1].toInt()
                if (m > currentMinutes) return i
            }
        }
        return 0
    }

    fun formatRemaining(timeStr: String): String {
        val parts = timeStr.split(":")
        if (parts.size != 2) return ""
        val cal = Calendar.getInstance()
        val current = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val target = parts[0].toInt() * 60 + parts[1].toInt()
        var diff = target - current
        if (diff < 0) diff += 24 * 60
        val hrs = diff / 60
        val mins = diff % 60
        return if (hrs > 0) "$hrs Std $mins Min" else "$mins Min"
    }
}

class PrayerWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        updateAllWidgets(context)
    }

    companion object {
        private val executor = Executors.newSingleThreadExecutor()

        fun updateAllWidgets(context: Context) {
            executor.execute {
                val prayers = PrayerFetcher.fetchPrayers(context)
                val nextIdx = PrayerFetcher.getNextPrayerIndex(prayers)
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, PrayerWidgetProvider::class.java))
                if (ids.isEmpty()) return@execute

                val nameIds = intArrayOf(R.id.name_0, R.id.name_1, R.id.name_2, R.id.name_3, R.id.name_4)
                val timeIds = intArrayOf(R.id.time_0, R.id.time_1, R.id.time_2, R.id.time_3, R.id.time_4)

                for (id in ids) {
                    val views = RemoteViews(context.packageName, R.layout.widget_prayer)
                    val intent = Intent(context, MainActivity::class.java)
                    val pendingIntent = PendingIntent.getActivity(
                        context, 0, intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    views.setOnClickPendingIntent(R.id.widget_root, pendingIntent)

                    if (prayers.isEmpty()) {
                        views.setTextViewText(R.id.widget_countdown, "Нет сети")
                    } else {
                        val next = prayers[nextIdx]
                        val rem = PrayerFetcher.formatRemaining(next.time)
                        views.setTextViewText(R.id.widget_countdown, "${next.name} in $rem")

                        for (i in 0 until minOf(prayers.size, 5)) {
                            val isNext = i == nextIdx
                            views.setTextViewText(nameIds[i], prayers[i].name)
                            views.setTextViewText(timeIds[i], prayers[i].time)
                            views.setTextColor(
                                nameIds[i],
                                Color.parseColor(if (isNext) "#34D399" else "#FFFFFF")
                            )
                            views.setTextColor(
                                timeIds[i],
                                Color.parseColor(if (isNext) "#34D399" else "#D1D5DB")
                            )
                        }
                    }
                    manager.updateAppWidget(id, views)
                }
            }
        }
    }
}

class MainActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var countdownView: TextView
    private lateinit var listContainer: LinearLayout

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#111827"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(48), dp(20), dp(24))
        }

        val title = TextView(this).apply {
            text = "🕌 Al-Rahman-Moschee"
            textSize = 22f
            setTextColor(Color.parseColor("#FBBF24"))
            setTypeface(null, Typeface.BOLD)
        }
        val sub = TextView(this).apply {
            text = "Leipzig · 1 в 1 с сайтом leipziger-moschee.de"
            textSize = 13f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, dp(4), 0, dp(16))
        }

        countdownView = TextView(this).apply {
            text = "Загрузка расписания..."
            textSize = 15f
            setTextColor(Color.parseColor("#34D399"))
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#064E3B"))
                cornerRadius = dp(12).toFloat()
            }
        }

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1F2937"))
                cornerRadius = dp(14).toFloat()
            }
        }

        val listParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(14)
            bottomMargin = dp(18)
        }

        val btnRefresh = Button(this).apply {
            text = "Обновить"
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#374151"))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener { loadData() }
        }

        val btnPin = Button(this).apply {
            text = "Добавить виджет на экран"
            setTextColor(Color.parseColor("#111827"))
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#34D399"))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener { requestWidgetPin() }
        }
        val pinParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }

        root.addView(title)
        root.addView(sub)
        root.addView(countdownView)
        root.addView(listContainer, listParams)
        root.addView(btnRefresh)
        root.addView(btnPin, pinParams)
        scroll.addView(root)
        setContentView(scroll)

        loadData()
    }

    private fun loadData() {
        countdownView.text = "Обновляем..."
        executor.execute {
            val prayers = PrayerFetcher.fetchPrayers(this)
            val nextIdx = PrayerFetcher.getNextPrayerIndex(prayers)
            PrayerWidgetProvider.updateAllWidgets(this)

            handler.post {
                listContainer.removeAllViews()
                if (prayers.isEmpty()) {
                    countdownView.text = "Не удалось загрузить данные. Проверьте интернет."
                    return@post
                }

                val next = prayers[nextIdx]
                val rem = PrayerFetcher.formatRemaining(next.time)
                countdownView.text = "Следующий: ${next.name} um ${next.time} ($rem)"

                for (i in prayers.indices) {
                    val isNext = i == nextIdx
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(10), 0, dp(10))
                    }
                    val nameTv = TextView(this).apply {
                        text = prayers[i].name
                        textSize = 17f
                        setTextColor(Color.parseColor(if (isNext) "#34D399" else "#FFFFFF"))
                        if (isNext) setTypeface(null, Typeface.BOLD)
                    }
                    val timeTv = TextView(this).apply {
                        text = prayers[i].time
                        textSize = 17f
                        gravity = Gravity.END
                        setTextColor(Color.parseColor(if (isNext) "#34D399" else "#D1D5DB"))
                        if (isNext) setTypeface(null, Typeface.BOLD)
                    }
                    val pName = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    val pTime = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    row.addView(nameTv, pName)
                    row.addView(timeTv, pTime)
                    listContainer.addView(row)
                }
            }
        }
    }

    private fun requestWidgetPin() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(AppWidgetManager::class.java)
            val provider = ComponentName(this, PrayerWidgetProvider::class.java)
            if (manager != null && manager.isRequestPinAppWidgetSupported) {
                manager.requestPinAppWidget(provider, null, null)
                return
            }
        }
        Toast.makeText(
            this,
            "Зажмите пустое место на экране → Виджеты → Namaz Leipzig",
            Toast.LENGTH_LONG
        ).show()
    }
}
