package com.hasni.nexus

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat

class MainActivity : Activity() {
    private lateinit var statusText: TextView
    private val permissionRequest = 401

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(8, 8, 8)
        window.navigationBarColor = Color.rgb(8, 8, 8)
        buildScreen()
    }

    override fun onResume() {
        super.onResume()
        if (::statusText.isInitialized) refreshStatus()
    }

    private fun buildScreen() {
        val gold = Color.rgb(216, 180, 90)
        val background = Color.rgb(8, 8, 8)
        val panelColor = Color.rgb(22, 21, 18)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(background)
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(26), dp(22), dp(28))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.TOP
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(TextView(this).apply {
            text = "HASNI NEXUS"
            textSize = 27f
            setTextColor(gold)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
        }, matchWidth())

        root.addView(TextView(this).apply {
            text = "YOUR HANDS. YOUR COMMAND."
            textSize = 11f
            setTextColor(Color.LTGRAY)
            letterSpacing = 0.13f
            gravity = Gravity.CENTER
            setPadding(0, dp(7), 0, dp(24))
        }, matchWidth())

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            this.background = rounded(panelColor, dp(18), Color.rgb(72, 57, 30))
        }
        root.addView(panel, matchWidth())

        panel.addView(TextView(this).apply {
            text = "التحكم بالإشارات"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(gold)
        })
        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(210, 205, 190))
            setPadding(0, dp(12), 0, dp(12))
        }
        panel.addView(statusText, matchWidth())

        panel.addView(actionButton("تفعيل صلاحية التحكم") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }, matchWidth())

        panel.addView(actionButton("تشغيل الكاميرا والتحكم") {
            startControl()
        }, matchWidth().apply { topMargin = dp(10) })

        panel.addView(actionButton("إيقاف التحكم") {
            stopService(Intent(this, CameraGestureService::class.java))
            refreshStatus()
        }, matchWidth().apply { topMargin = dp(10) })

        root.addView(TextView(this).apply {
            text = "طريقة الاستخدام"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(gold)
            setPadding(0, dp(24), 0, dp(10))
        }, matchWidth())

        val guide = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            this.background = rounded(panelColor, dp(16), Color.rgb(55, 46, 30))
        }
        listOf(
            "ارفع يدك أمام الكاميرا الأمامية.",
            "حرّك يدك للأعلى للانتقال إلى الفيديو التالي.",
            "حرّك يدك للأسفل للعودة إلى الفيديو السابق.",
            "تبقى الكاميرا عاملة بإشعار ظاهر أثناء التحكم."
        ).forEachIndexed { index, line ->
            guide.addView(TextView(this).apply {
                text = (index + 1).toString() + ".  " + line
                textSize = 14f
                setTextColor(Color.rgb(230, 224, 210))
                setPadding(0, dp(7), 0, dp(7))
            }, matchWidth())
        }
        root.addView(guide, matchWidth())

        root.addView(TextView(this).apply {
            text = "ملاحظة: يجب تفعيل خدمة إمكانية الوصول يدوياً. يحتاج التعرف الأول إلى تنزيل نموذج اليد مرة واحدة عبر الإنترنت."
            textSize = 12f
            setTextColor(Color.rgb(150, 145, 133))
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(18), dp(8), dp(4))
        }, matchWidth())

        refreshStatus()
    }

    private fun startControl() {
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), permissionRequest)
            return
        }
        ContextCompat.startForegroundService(this, Intent(this, CameraGestureService::class.java))
        if (!GestureAccessibilityService.isEnabled(this)) {
            statusText.text = "فعّل صلاحية التحكم من الزر أعلاه حتى يستطيع الهاتف تنفيذ التمرير."
        }
        refreshStatus()
    }

    @Deprecated("Deprecated in Android API; retained for broad device compatibility")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permissionRequest) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startControl()
            } else {
                statusText.text = "يلزم السماح بالكاميرا لتشغيل التحكم بالإشارات."
            }
        }
    }

    private fun refreshStatus() {
        if (!::statusText.isInitialized) return
        val accessibility = if (GestureAccessibilityService.isEnabled(this)) "مفعّلة" else "غير مفعّلة"
        statusText.text = "صلاحية التحكم: $accessibility\nحالة الكاميرا: تبدأ عند الضغط على تشغيل."
    }

    private fun actionButton(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.rgb(18, 15, 9))
            background = rounded(Color.rgb(216, 180, 90), dp(12))
            setOnClickListener { action() }
        }

    private fun rounded(color: Int, radius: Int, strokeColor: Int? = null) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius.toFloat()
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    private fun matchWidth() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
