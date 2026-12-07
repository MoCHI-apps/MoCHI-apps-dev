package org.mochiapps.glasses.wearable

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.min

/**
 * Camera-space overlay for the monochrome display. The upright camera frame is scaled to the
 * panel's width and centered vertically (the same composition as the glasses' own POV recordings),
 * so normalized camera boxes land where the camera saw the subject. This is not eye-registered
 * optical AR: the camera and the wearer's eye see the scene from slightly different places.
 */
internal class ArOverlay(private val context: Context) {
    private var windows: WindowManager? = null
    private var view: Canvas2? = null

    fun scan(on: Boolean) {
        if (!on) { view?.scanning = false; release(); return }
        attach()?.apply { scanning = true; scanStarted = SystemClock.uptimeMillis(); invalidate() }
    }

    /** {people:[[l,t,r,b]], badges:[[l,t,r,b]], target:{box,badge,name,detail}} in 0..1 camera coordinates. */
    fun track(j: JSONObject) {
        val v = attach() ?: return
        fun box(a: JSONArray?) = a?.takeIf { it.length() == 4 }?.let { RectF(it.getDouble(0).toFloat(), it.getDouble(1).toFloat(), it.getDouble(2).toFloat(), it.getDouble(3).toFloat()) }
        fun boxes(a: JSONArray?) = (0 until (a?.length() ?: 0)).mapNotNull { box(a!!.optJSONArray(it)) }
        v.aspect = j.optDouble("aspect", 4.0 / 3).toFloat().coerceIn(.5f, 3f)
        v.people = boxes(j.optJSONArray("people"))
        v.badges = boxes(j.optJSONArray("badges"))
        val t = j.optJSONObject("target")
        v.setTarget(box(t?.optJSONArray("box")), box(t?.optJSONArray("badge")), t?.optString("name").orEmpty(), t?.optString("detail").orEmpty())
        v.updatedAt = SystemClock.uptimeMillis()
        v.invalidate()
    }

    fun clear() { view?.let { it.people = emptyList(); it.badges = emptyList(); it.setTarget(null, null, "", ""); it.scanning = false }; release() }

    private fun release() {
        val v = view ?: return
        if (v.scanning || v.people.isNotEmpty() || v.target != null) return
        view = null
        runCatching { windows?.removeViewImmediate(v) }
    }

    private fun attach(): Canvas2? {
        val host = HudWindows.host(context) ?: return null
        // When its accessibility service stops, the system drops the window without detaching the view: start a new one.
        view?.let { if (windows === host.manager) return it; view = null; runCatching { windows?.removeViewImmediate(it) } }
        val v = Canvas2(context)
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            host.type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply { windowAnimations = 0 }
        return try {
            host.manager.addView(v, params); windows = host.manager; view = v
            v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(w: View) = Unit
                override fun onViewDetachedFromWindow(w: View) { w.removeOnAttachStateChangeListener(this); if (view === w) view = null }
            })
            v
        } catch (_: RuntimeException) { null }
    }

    private class Canvas2(context: Context) : View(context) {
        var scanning = false
        var scanStarted = 0L
        var people = emptyList<RectF>()
        var badges = emptyList<RectF>()
        var target: RectF? = null; private set
        private var shown: RectF? = null
        private var badge: RectF? = null
        private var name = ""
        private var detail = ""
        var updatedAt = 0L
        /** Camera frame height / width. */
        var aspect = 4f / 3
        private val ink = 0xff50ff50.toInt()
        private val density = resources.displayMetrics.density
        private val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; style = Paint.Style.STROKE; strokeWidth = density * .8f; alpha = 110 }
        private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; style = Paint.Style.STROKE; strokeWidth = density * 1.4f }
        private val bracket = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; style = Paint.Style.STROKE; strokeWidth = density * 2.4f; strokeCap = Paint.Cap.SQUARE }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xe6000000.toInt() }
        private val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = density * 15; typeface = Typeface.DEFAULT_BOLD }
        private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = density * 11 }

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        fun setTarget(box: RectF?, badgeBox: RectF?, label: String, info: String) {
            if (box == null) { target = null; shown = null; badge = null; name = ""; detail = ""; return }
            if (shown == null) shown = RectF(box)
            target = box; badge = badgeBox; name = label; detail = info
        }

        private fun map(r: RectF): RectF {
            val h = width * aspect
            val top = (height - h) / 2
            return RectF(r.left * width, top + r.top * h, r.right * width, top + r.bottom * h)
        }

        private fun corners(c: Canvas, r: RectF) {
            val k = min(r.width(), r.height()) * .18f
            c.drawLine(r.left, r.top, r.left + k, r.top, bracket); c.drawLine(r.left, r.top, r.left, r.top + k, bracket)
            c.drawLine(r.right, r.top, r.right - k, r.top, bracket); c.drawLine(r.right, r.top, r.right, r.top + k, bracket)
            c.drawLine(r.left, r.bottom, r.left + k, r.bottom, bracket); c.drawLine(r.left, r.bottom, r.left, r.bottom - k, bracket)
            c.drawLine(r.right, r.bottom, r.right - k, r.bottom, bracket); c.drawLine(r.right, r.bottom, r.right, r.bottom - k, bracket)
        }

        override fun onDraw(c: Canvas) {
            val now = SystemClock.uptimeMillis()
            var animating = false
            if (scanning) {
                val frame = RectF(width * .08f, height * .22f, width * .92f, height * .86f)
                corners(c, frame)
                val phase = ((now - scanStarted) % 1600L) / 1600f
                val y = frame.top + frame.height() * phase
                solid.alpha = 170
                c.drawLine(frame.left + 6, y, frame.right - 6, y, solid)
                solid.alpha = 255
                animating = true
            }
            // Detections older than four seconds no longer describe the view.
            val fresh = now - updatedAt < 4000
            if (fresh) {
                for (p in people) c.drawRect(map(p), thin)
                for (b in badges) c.drawRect(map(b), thin)
                val goal = target
                val current = shown
                if (goal != null && current != null) {
                    // Glide toward the newest detection between the one-per-second updates.
                    val k = .18f
                    current.set(current.left + (goal.left - current.left) * k, current.top + (goal.top - current.top) * k,
                        current.right + (goal.right - current.right) * k, current.bottom + (goal.bottom - current.bottom) * k)
                    animating = animating || kotlin.math.abs(current.left - goal.left) + kotlin.math.abs(current.top - goal.top) > .002f
                    val r = map(current)
                    corners(c, r)
                    badge?.let { c.drawRect(map(it), solid) }
                    if (name.isNotBlank()) {
                        val pad = density * 6
                        val w = maxOf(title.measureText(name), small.measureText(detail)) + pad * 2
                        val h = title.textSize + small.textSize + pad * 2.4f
                        var x = r.right + pad
                        if (x + w > width) x = (r.left - pad - w).coerceAtLeast(0f)
                        val y = r.top.coerceIn(density * 70, height - h)
                        val box = RectF(x, y, x + w, y + h)
                        c.drawRoundRect(box, density * 6, density * 6, fill)
                        c.drawRoundRect(box, density * 6, density * 6, thin)
                        c.drawText(name, x + pad, y + pad + title.textSize * .9f, title)
                        c.drawText(detail, x + pad, y + pad * 1.4f + title.textSize + small.textSize * .9f, small)
                    }
                }
                animating = animating || people.isNotEmpty()
            }
            if (animating) postInvalidateOnAnimation()
        }
    }
}
