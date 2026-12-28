package com.livetranslate.pro

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.*
import android.widget.TextView

class Overlay(private val c: Context, private val cfg: Cfg) {
    private val wm = c.getSystemService(WindowManager::class.java)
    private var view: TextView? = null

    fun show() {
        if (!Settings.canDrawOverlays(c)) return
        val locked = cfg.b("lock", false)
        val lp = WindowManager.LayoutParams(
            -1, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                if (locked) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.BOTTOM
        lp.y = 150
        if (locked) lp.alpha = 0.8f // Android blocks touch-through above 0.8
        val v = TextView(c).apply {
            textSize = cfg.f("size", 18f)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb((cfg.f("alpha", 0.7f) * 255).toInt(), 0, 0, 0))
            setPadding(24, 16, 24, 16)
        }
        var start = 0f
        var y = 0
        v.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) { start = e.rawY; y = lp.y }
            if (e.action == MotionEvent.ACTION_MOVE) {
                lp.y = y + (start - e.rawY).toInt(); wm.updateViewLayout(v, lp)
            }
            true
        }
        wm.addView(v, lp)
        view = v
    }

    fun update(lines: List<Line>) {
        val show = cfg.s("show", "2")
        view?.text = lines.takeLast(cfg.f("lines", 2f).toInt()).joinToString("\n") {
            when (show) { "0" -> "${it.original}\n${it.translated}"; "1" -> it.original; else -> it.translated }
        }
    }

    fun hide() { view?.let { wm.removeView(it) }; view = null }
}
