package dev.shiko.batterymonitor.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.os.Bundle
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import dev.shiko.batterymonitor.R
import kotlinx.coroutines.*
import java.io.File

class WidgetSettings : ComponentActivity() {
    private val widgetId by lazy { intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0) }
    private lateinit var style: Style
    private lateinit var preview: View
    private lateinit var data: List<String>
    private var photo: Bitmap? = null
    private var drawing: Job? = null
    private val colors = mutableListOf<EditText>()
    private val pick = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri?.scheme != "content") return@registerForActivityResult
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                        val size = maxOf(info.size.width, info.size.height)
                        d.setTargetSampleSize((size / 512).coerceAtLeast(1))
                        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }.getOrNull()
            }
            if (result != null) {
                photo = result
                redraw()
            } else Toast.makeText(this@WidgetSettings, R.string.widget_error, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val manager = AppWidgetManager.getInstance(this)
        if (widgetId <= 0 || manager.getAppWidgetInfo(widgetId)?.provider !=
            ComponentName(this, BatteryWidget::class.java)) {
            finish()
            return
        }
        style = Style.load(this, widgetId)
        data = readings(this)
        photo = image(widgetId, "photo").takeIf(File::exists)?.let { BitmapFactory.decodeFile(it.path) }
        val root = column()
        root.setPadding(dp(16), dp(12), dp(16), dp(10))
        preview = layoutInflater.inflate(R.layout.battery_widget, root, false)
        root.addView(preview, LinearLayout.LayoutParams(dp(192), dp(84)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        val form = column()
        val scroll = ScrollView(this).apply { addView(form) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        form.addView(TextView(this).apply {
            setText(R.string.widget_hint)
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
        })
        val choices = row()
        for (side in 0..1) {
            val group = column()
            group.addView(TextView(this).apply {
                setText(if (side == 0) R.string.widget_left else R.string.widget_right)
            })
            group.addView(Spinner(this).apply {
                adapter = ArrayAdapter(this@WidgetSettings, android.R.layout.simple_spinner_dropdown_item,
                    metrics.map { getString(it) })
                setSelection(if (side == 0) style.left else style.right)
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                    override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                        style = if (side == 0) style.copy(left = pos) else style.copy(right = pos)
                        redraw()
                    }
                }
            }, -1, dp(46))
            choices.addView(group, cell())
        }
        form.addView(choices)
        val auto = CheckBox(this).apply {
            setText(R.string.widget_auto)
            isChecked = settings(widgetId).getBoolean("auto", false)
        }
        form.addView(auto)
        val interval = Spinner(this).apply {
            adapter = ArrayAdapter(this@WidgetSettings, android.R.layout.simple_spinner_dropdown_item,
                homeIntervals.map { getString(R.string.widget_seconds, it) })
            setSelection(homeIntervals.indexOf(homeInterval()))
        }
        val timing = row().apply {
            addView(TextView(context).apply { setText(R.string.widget_interval) }, cell())
            addView(interval, cell())
            visibility = if (auto.isChecked) View.VISIBLE else View.GONE
        }
        form.addView(timing)
        auto.setOnCheckedChangeListener { _, enabled ->
            timing.visibility = if (enabled) View.VISIBLE else View.GONE
        }
        fun slider(title: Int, initial: Int, maxValue: Int, change: (Int) -> Unit) {
            val label = TextView(this)
            fun update(n: Int) {
                label.text = getString(title) + "  " + n + "%"
            }
            update(initial)
            form.addView(label)
            form.addView(SeekBar(this).apply {
                max = maxValue
                progress = initial
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onStartTrackingTouch(bar: SeekBar) {}
                    override fun onStopTrackingTouch(bar: SeekBar) {}
                    override fun onProgressChanged(bar: SeekBar, n: Int, user: Boolean) {
                        update(n)
                        change(n)
                        redraw()
                    }
                })
            }, -1, dp(38))
        }
        slider(R.string.widget_opacity, style.opacity, 100) { style = style.copy(opacity = it) }
        form.addView(row().apply {
            addView(Button(context).apply {
                setText(R.string.widget_photo)
                setOnClickListener { pick.launch("image/*") }
            }, cell())
            addView(Button(context).apply {
                setText(R.string.widget_reset)
                setOnClickListener { photo = null; redraw() }
            }, cell())
        })
        fun colorField(label: Int, rgb: Int, change: (Int) -> Unit) {
            val line = row()
            val caption = TextView(this).apply { setText(label) }
            line.addView(caption, cell())
            val edit = EditText(this).apply {
                setSingleLine()
                textSize = 16f
                filters = arrayOf(InputFilter.LengthFilter(7))
                setText("#%06X".format(rgb and 0xffffff))
                doAfterTextChanged {
                    if (it.toString().matches(Regex("#[a-fA-F0-9]{6}"))) {
                        error = null
                        change(Color.parseColor(it.toString()))
                        redraw()
                    } else error = getString(R.string.widget_invalid)
                }
            }
            colors.add(edit)
            line.addView(edit, cell())
            form.addView(line)
            val palette = row()
            for (hex in listOf("#FFFFFF", "#152334", "#A0EDE0", "#66B5FF", "#FFCA83", "#FF91AA")) {
                val swatch = View(this).apply {
                    contentDescription = hex
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(Color.parseColor(hex))
                        setStroke(dp(1), 0x66ffffff)
                    }
                    setOnClickListener { edit.setText(hex) }
                }
                palette.addView(FrameLayout(this).apply {
                    addView(swatch, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
                    setOnClickListener { edit.setText(hex) }
                }, LinearLayout.LayoutParams(0, dp(36), 1f))
            }
            form.addView(palette)
        }
        colorField(R.string.widget_card, style.card) { style = style.copy(card = it) }
        colorField(R.string.widget_values, style.values) { style = style.copy(values = it) }
        root.addView(Button(this).apply {
            setText(R.string.widget_save)
            setOnClickListener {
                if (colors.any { it.error != null }) return@setOnClickListener
                isEnabled = false
                save(this, auto.isChecked, homeIntervals[interval.selectedItemPosition])
            }
        })
        setContentView(root)
        window.setLayout(minOf(dp(370), resources.displayMetrics.widthPixels),
            minOf(dp(690), (resources.displayMetrics.heightPixels * 0.9).toInt()))
        redraw()
    }

    private fun redraw() {
        val s = style
        val picture = photo
        preview.findViewById<TextView>(R.id.metric0).apply { text = data[s.left]; setTextColor(s.values) }
        preview.findViewById<TextView>(R.id.metric1).apply { text = data[s.right]; setTextColor(s.values) }
        drawing?.cancel()
        drawing = lifecycleScope.launch {
            delay(60)
            val bg = withContext(Dispatchers.Default) { s.background(picture) }
            preview.findViewById<ImageView>(R.id.card).setImageBitmap(bg)
        }
    }

    private fun save(button: Button, autoRefresh: Boolean, seconds: Int) {
        val s = style
        val picture = photo
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    fun store(kind: String, bitmap: Bitmap?) {
                        val target = image(widgetId, kind)
                        if (bitmap == null) target.delete() else target.outputStream().use {
                            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                        }
                    }
                    store("photo", picture)
                    store("background", s.background(picture))
                    if (autoRefresh) {
                        check(getSharedPreferences("widget_refresh", MODE_PRIVATE).edit()
                            .putInt("seconds", seconds).commit())
                    }
                    settings(widgetId).edit().putInt("left", s.left).putInt("right", s.right)
                        .putInt("opacity", s.opacity).putInt("card", s.card)
                        .putInt("values", s.values).putBoolean("auto", autoRefresh).commit()
                }.getOrDefault(false)
            }
            if (ok) {
                BatteryWidget.syncLauncher(this@WidgetSettings)
                BatteryWidget.render(this@WidgetSettings, widgetId)
                setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
                finish()
            } else {
                button.isEnabled = true
                Toast.makeText(this@WidgetSettings, R.string.widget_error, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun cell() = LinearLayout.LayoutParams(0, -2, 1f)
}
