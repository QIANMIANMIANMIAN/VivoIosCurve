// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import android.app.Activity
import android.content.ContentValues
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import java.io.File
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

/** Simple config activity: pick a preset curve, strength and response scale. */
class MainActivity : Activity(), XposedServiceHelper.OnServiceListener {

    private var service: XposedService? = null
    private lateinit var prefs: SharedPreferences
    private lateinit var statusText: TextView
    private lateinit var enabledSwitch: Switch
    private lateinit var customSwitch: Switch
    private lateinit var strengthSeek: SeekBar
    private lateinit var scaleSeek: SeekBar
    private lateinit var dampingSeek: SeekBar
    private lateinit var responseSeek: SeekBar
    private lateinit var strengthLabel: TextView
    private lateinit var scaleLabel: TextView
    private lateinit var dampingLabel: TextView
    private lateinit var responseLabel: TextView
    private lateinit var presetGroup: RadioGroup
    private lateinit var tiltSwitch: Switch
    private lateinit var tiltJavaSwitch: Switch
    private lateinit var tiltAngleSeek: SeekBar
    private lateinit var tiltDepthSeek: SeekBar
    private lateinit var tiltAngleLabel: TextView
    private lateinit var tiltDepthLabel: TextView
    private lateinit var diagSwitch: Switch
    private lateinit var diagText: TextView
    private lateinit var diagStatus: TextView
    private val customRow = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("vios_curve", MODE_PRIVATE)
        title = "iOS 动画曲线"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }

        statusText = TextView(this).apply {
            text = "框架：未连接"
            textSize = 13f
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(statusText)

        enabledSwitch = Switch(this).apply {
            text = "启用 iOS 曲线"
            isChecked = prefs.getBoolean(Prefs.KEY_ENABLED, true)
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean(Prefs.KEY_ENABLED, v).apply(); push()
            }
        }
        root.addView(enabledSwitch)

        root.addView(section("预设曲线"))
        presetGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val currentPreset = prefs.getString(Prefs.KEY_PRESET, "ios26")
        CurvePresets.builtIns.forEachIndexed { idx, p ->
            val rb = RadioButton(this).apply {
                id = 1000 + idx
                text = "${p.title}  (阻尼 ${"%.2f".format(p.spec.dampingRatio)} · 响应 ${(p.spec.response * 1000).toInt()}ms)"
                textSize = 14f
                isChecked = p.id == currentPreset
                setOnCheckedChangeListener { _, checked ->
                    if (checked) { prefs.edit().putString(Prefs.KEY_PRESET, p.id).putBoolean("use_custom", false).apply(); customSwitch.isChecked = false; push() }
                }
            }
            presetGroup.addView(rb)
        }
        root.addView(presetGroup)

        customSwitch = Switch(this).apply {
            text = "使用自定义参数"
            isChecked = prefs.getBoolean("use_custom", false)
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean("use_custom", v).apply(); push()
            }
        }
        root.addView(customSwitch)

        root.addView(section("自定义参数"))
        dampingLabel = label(); root.addView(dampingLabel)
        dampingSeek = seek(40, 140, prefs.getInt(Prefs.KEY_DAMPING, 82)) { v ->
            prefs.edit().putInt(Prefs.KEY_DAMPING, v).apply(); updateLabels(); push()
        }
        root.addView(dampingSeek)
        responseLabel = label(); root.addView(responseLabel)
        responseSeek = seek(140, 800, prefs.getInt(Prefs.KEY_RESPONSE, 260)) { v ->
            prefs.edit().putInt(Prefs.KEY_RESPONSE, v).apply(); updateLabels(); push()
        }
        root.addView(responseSeek)

        root.addView(section("调节"))
        strengthLabel = label(); root.addView(strengthLabel)
        strengthSeek = seek(0, 100, prefs.getInt(Prefs.KEY_STRENGTH, 100)) { v ->
            prefs.edit().putInt(Prefs.KEY_STRENGTH, v).apply(); updateLabels(); push()
        }
        root.addView(strengthSeek)
        scaleLabel = label(); root.addView(scaleLabel)
        scaleSeek = seek(50, 200, prefs.getInt(Prefs.KEY_SCALE, 100)) { v ->
            prefs.edit().putInt(Prefs.KEY_SCALE, v).apply(); updateLabels(); push()
        }
        root.addView(scaleSeek)

        root.addView(section("倾斜透视动画"))
        tiltSwitch = Switch(this).apply {
            text = "启用倾斜透视（回桌面时窗口 3D 倾斜）"
            isChecked = prefs.getBoolean(Prefs.KEY_TILT_ENABLED, true)
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean(Prefs.KEY_TILT_ENABLED, v).apply(); push()
            }
        }
        root.addView(tiltSwitch)
        tiltJavaSwitch = Switch(this).apply {
            text = "使用 Java 动画通道（关闭系统 SF 通道）"
            isChecked = prefs.getBoolean(Prefs.KEY_TILT_FORCE_JAVA, true)
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean(Prefs.KEY_TILT_FORCE_JAVA, v).apply(); push()
            }
        }
        root.addView(tiltJavaSwitch)
        tiltAngleLabel = label(); root.addView(tiltAngleLabel)
        tiltAngleSeek = seek(0, 25, prefs.getInt(Prefs.KEY_TILT_ANGLE, 12)) { v ->
            prefs.edit().putInt(Prefs.KEY_TILT_ANGLE, v).apply(); updateLabels(); push()
        }
        root.addView(tiltAngleSeek)
        tiltDepthLabel = label(); root.addView(tiltDepthLabel)
        tiltDepthSeek = seek(20, 150, prefs.getInt(Prefs.KEY_TILT_DEPTH, 90)) { v ->
            prefs.edit().putInt(Prefs.KEY_TILT_DEPTH, v).apply(); updateLabels(); push()
        }
        root.addView(tiltDepthSeek)

        root.addView(section("诊断日志"))
        diagSwitch = Switch(this).apply {
            text = "记录诊断日志（launcher 进程）"
            isChecked = prefs.getBoolean(Prefs.KEY_DIAG_ENABLED, true)
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean(Prefs.KEY_DIAG_ENABLED, v).apply(); push()
            }
        }
        root.addView(diagSwitch)
        diagStatus = TextView(this).apply {
            textSize = 12f
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(diagStatus)

        val diagRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        diagRow.addView(Button(this).apply {
            text = "清空日志"
            setOnClickListener {
                File(filesDir, "diag.log").delete()
                prefs.edit().putInt(Prefs.KEY_DIAG_CLEAR, prefs.getInt(Prefs.KEY_DIAG_CLEAR, 0) + 1).apply()
                push()
                refreshDiag()
            }
        })
        diagRow.addView(Button(this).apply {
            text = "导出日志"
            setOnClickListener { exportDiag() }
        })
        root.addView(diagRow)

        diagText = TextView(this).apply {
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, dp(4))
            text = "（暂无日志，回桌面滑动几次后点刷新）"
        }
        root.addView(diagText)
        root.addView(Button(this).apply {
            text = "刷新日志"
            setOnClickListener { refreshDiag() }
        })

        root.addView(Button(this).apply {
            text = "恢复默认"
            setOnClickListener {
                prefs.edit()
                    .putBoolean(Prefs.KEY_ENABLED, true)
                    .putString(Prefs.KEY_PRESET, "ios26")
                    .putBoolean("use_custom", false)
                    .putInt(Prefs.KEY_DAMPING, 82)
                    .putInt(Prefs.KEY_RESPONSE, 260)
                    .putInt(Prefs.KEY_STRENGTH, 100)
                    .putInt(Prefs.KEY_SCALE, 100)
                    .putBoolean(Prefs.KEY_TILT_ENABLED, true)
                    .putInt(Prefs.KEY_TILT_ANGLE, 12)
                    .putInt(Prefs.KEY_TILT_DEPTH, 90)
                    .putBoolean(Prefs.KEY_TILT_FORCE_JAVA, true)
                    .apply()
                reloadUi(); push()
            }
        })

        val tv = TextView(this).apply {
            text = "提示：修改后需重启桌面进程（或重启设备）让新曲线立即生效；曲线由桌面内的弹簧参数实时读取。"
            textSize = 12f
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(tv)

        setContentView(ScrollView(this).apply { addView(root) })

        runCatching { XposedServiceHelper.registerListener(this) }
        reloadUi()
        push()
    }

    override fun onResume() {
        super.onResume()
        if (::diagText.isInitialized) refreshDiag()
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    private fun diagFile() = File(filesDir, "diag.log")

    private fun buildStamp() = "构建版本：${Diag.BUILD}"

    private fun refreshDiag() {
        val f = diagFile()
        if (!f.exists()) {
            diagStatus.text = "日志文件：空"
            diagText.text = "（暂无日志）"
            return
        }
        val lines = runCatching { f.readLines() }.getOrDefault(emptyList())
        diagStatus.text = "日志文件：${f.length()} 字节 / ${lines.size} 行（仅显示最后 60 行）"
        diagText.text = if (lines.isEmpty()) "（暂无日志）" else lines.takeLast(60).joinToString("\n")
    }

    private fun exportDiag() {
        val f = diagFile()
        if (!f.exists()) {
            diagStatus.text = "没有可导出的日志"
            return
        }
        val name = "VivoIosCurve-log-${System.currentTimeMillis() / 1000}.txt"
        val content = f.readText()
        var where = ""
        runCatching {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DSH-Go")
            if (!dir.exists()) dir.mkdirs()
            val out = File(dir, name)
            out.writeText(content)
            where = out.absolutePath
        }.onFailure {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download/DSH-Go")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
                    where = "Download/DSH-Go/$name"
                }
            }.onFailure { where = "" }
        }
        if (where.isEmpty()) {
            where = File(getExternalFilesDir(null), name).also { it.writeText(content) }.absolutePath
        }
        diagStatus.text = "已导出到：$where"
        Toast.makeText(this, "日志已导出：$where", Toast.LENGTH_LONG).show()
    }

    private fun reloadUi() {
        enabledSwitch.isChecked = prefs.getBoolean(Prefs.KEY_ENABLED, true)
        customSwitch.isChecked = prefs.getBoolean("use_custom", false)
        dampingSeek.progress = (prefs.getInt(Prefs.KEY_DAMPING, 82) - 40).coerceIn(0, 100)
        responseSeek.progress = (prefs.getInt(Prefs.KEY_RESPONSE, 260) - 140).coerceIn(0, 660)
        strengthSeek.progress = prefs.getInt(Prefs.KEY_STRENGTH, 100).coerceIn(0, 100)
        scaleSeek.progress = (prefs.getInt(Prefs.KEY_SCALE, 100) - 50).coerceIn(0, 150)
        val preset = prefs.getString(Prefs.KEY_PRESET, "ios26")
        CurvePresets.builtIns.indexOfFirst { it.id == preset }.takeIf { it >= 0 }?.let {
            presetGroup.check(1000 + it)
        }
        tiltSwitch.isChecked = prefs.getBoolean(Prefs.KEY_TILT_ENABLED, true)
        tiltJavaSwitch.isChecked = prefs.getBoolean(Prefs.KEY_TILT_FORCE_JAVA, true)
        tiltAngleSeek.progress = prefs.getInt(Prefs.KEY_TILT_ANGLE, 12).coerceIn(0, 25)
        tiltDepthSeek.progress = (prefs.getInt(Prefs.KEY_TILT_DEPTH, 90) - 20).coerceIn(0, 130)
        diagSwitch.isChecked = prefs.getBoolean(Prefs.KEY_DIAG_ENABLED, true)
        updateLabels()
        refreshDiag()
    }

    private fun updateLabels() {
        dampingLabel.text = "阻尼比  ${dampingSeek.progress + 40}%  (${"%.2f".format((dampingSeek.progress + 40) / 100f)})"
        responseLabel.text = "响应时长  ${responseSeek.progress + 140} ms"
        strengthLabel.text = "曲线强度  ${strengthSeek.progress}%"
        scaleLabel.text = "速度倍率  ${scaleSeek.progress + 50}%"
        tiltAngleLabel.text = "倾斜角度  ${tiltAngleSeek.progress}°"
        tiltDepthLabel.text = "透视距离  ${"%.2f".format((tiltDepthSeek.progress + 20) / 100f)} 倍窗口高（越大越弱）"
    }

    private fun push() {
        val s = service ?: return
        runCatching {
            val r = s.getRemotePreferences(Prefs.REMOTE_GROUP)
            r.edit()
                .putBoolean(Prefs.KEY_ENABLED, prefs.getBoolean(Prefs.KEY_ENABLED, true))
                .putString(Prefs.KEY_PRESET, prefs.getString(Prefs.KEY_PRESET, "ios26"))
                .putBoolean("use_custom", prefs.getBoolean("use_custom", false))
                .putInt(Prefs.KEY_DAMPING, prefs.getInt(Prefs.KEY_DAMPING, 82))
                .putInt(Prefs.KEY_RESPONSE, prefs.getInt(Prefs.KEY_RESPONSE, 260))
                .putInt(Prefs.KEY_STRENGTH, prefs.getInt(Prefs.KEY_STRENGTH, 100))
                .putInt(Prefs.KEY_SCALE, prefs.getInt(Prefs.KEY_SCALE, 100))
                .putBoolean(Prefs.KEY_TILT_ENABLED, prefs.getBoolean(Prefs.KEY_TILT_ENABLED, true))
                .putInt(Prefs.KEY_TILT_ANGLE, prefs.getInt(Prefs.KEY_TILT_ANGLE, 12))
                .putInt(Prefs.KEY_TILT_DEPTH, prefs.getInt(Prefs.KEY_TILT_DEPTH, 90))
                .putBoolean(Prefs.KEY_TILT_FORCE_JAVA, prefs.getBoolean(Prefs.KEY_TILT_FORCE_JAVA, true))
                .putBoolean(Prefs.KEY_DIAG_ENABLED, prefs.getBoolean(Prefs.KEY_DIAG_ENABLED, true))
                .putInt(Prefs.KEY_DIAG_CLEAR, prefs.getInt(Prefs.KEY_DIAG_CLEAR, 0))
                .apply()
        }
    }

    override fun onServiceBind(service: XposedService) {
        this.service = service
        statusText.text = "框架：${service.frameworkName} ${service.frameworkVersion} (API ${service.apiVersion})"
        push()
    }

    override fun onServiceDied(service: XposedService) {
        if (this.service === service) this.service = null
        statusText.text = "框架：已断开"
    }

    private fun label() = TextView(this).apply { textSize = 13f; setPadding(0, dp(4), 0, 0) }

    private fun seek(min: Int, max: Int, value: Int, onChange: (Int) -> Unit): SeekBar =
        SeekBar(this).apply {
            this.max = max - min
            progress = (value - min).coerceIn(0, this.max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) onChange(p + min)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

    private fun section(text: String) = TextView(this).apply {
        this.text = text
        textSize = 16f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(18), 0, dp(6))
        gravity = Gravity.START
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
