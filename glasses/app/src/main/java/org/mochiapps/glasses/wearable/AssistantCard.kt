package org.mochiapps.glasses.wearable

import org.mochiapps.glasses.shared.HudCardView

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.roundToInt

/** Companion HUD for the monochrome panel. A state change updates the same window in place. */
internal class AssistantCard(private val context: Context, private val voiceTap: () -> Boolean) {
    private val display = context.getSystemService(WindowManager::class.java)
    /** The window manager the card was added with: ours for an overlay, the gestures service's otherwise. */
    private var windows = display
    private val main = Handler(Looper.getMainLooper())
    private val expire = Runnable { hide() }
    private var card: HudCardView? = null
    private val back = HudBackInput()
    private var focusable = false
    private val power = context.getSystemService(android.os.PowerManager::class.java)
    val visible: Boolean get() = card?.isShown == true && !leaving && power.isInteractive
    /** Transparent copy of our HUD in display coordinates, including its current page and gestures. */
    fun snapshot():android.graphics.Bitmap? {
        val view=card?.takeIf { it.isShown && it.width>0 && it.height>0 && power.isInteractive } ?: return null
        val bounds=display.maximumWindowMetrics.bounds
        val scale=minOf(1f,720f/bounds.width())
        val bitmap=android.graphics.Bitmap.createBitmap((bounds.width()*scale).roundToInt(),(bounds.height()*scale).roundToInt().coerceAtLeast(1),android.graphics.Bitmap.Config.ARGB_8888)
        val position=IntArray(2)
        view.getLocationOnScreen(position)
        android.graphics.Canvas(bitmap).apply {
            scale(scale,scale)
            translate((position[0]-bounds.left).toFloat(),(position[1]-bounds.top).toFloat())
            view.drawForCapture(this)
        }
        return bitmap
    }
    private var wantsSwipes = false
    private val restore = Runnable {
        HudKeyService.passingBack = false
        if (!leaving) card?.let {
            it.visibility = View.VISIBLE
            updateFocus(it)
        }
        android.util.Log.i("MoCHI-GlassesGestures", "Native Back complete; HUD visibility restored")
    }
    fun routeKey(event: KeyEvent): Boolean {
        val view = card ?: return false
        if (leaving || !view.isAttachedToWindow || !power.isInteractive || (!view.isShown && !HudKeyService.passingBack)) return false
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                HudVoiceTap.cancel()
                HudKeyService.passingBack = true
                view.visibility = View.INVISIBLE
                updateFocus(view)
                if (event.repeatCount == 0) android.util.Log.i("MoCHI-GlassesGestures", "HUD hidden for native Back")
            }
            main.removeCallbacks(restore)
            main.postDelayed(restore, if (event.action == KeyEvent.ACTION_UP) 220 else 1600)
            return false // Both original edges proceed to the focused system window.
        }
        if (!wantsSwipes || HudKeyService.passingBack) return false
        if (HudVoiceTap.handle(event) {
                if (card===view && visible && wantsSwipes) voiceTap()
            }) return true
        return back.handle(event, { page(-1) }, { page(1) })
    }
    fun page(direction: Int) { card?.pageBy(direction) }
    fun level(value: Float) { card?.level(value) }
    private var leaving = false
    private fun dp(n: Int) = (context.resources.displayMetrics.density * n).roundToInt()

    fun show(label: String, text: String = "", expireWhenIdle: Boolean = true, takesKeys: Boolean = expireWhenIdle, checked: Boolean = false, tip: String = "",
             gestures: List<HudCardView.GestureHint> = emptyList(), icon: String = "", listening: Boolean = false) {
        val host = HudWindows.host(context) ?: return
        // When its accessibility service stops, the system drops the card's window without detaching the view: start a new one.
        card?.takeIf { windows !== host.manager }?.let { stale ->
            card = null; leaving = false; focusable = false; back.reset()
            runCatching { windows.removeViewImmediate(stale) }
        }
        val existing = card
        val current = existing ?: HudCardView(context)
        current.display(label, text, if (checked) HudCardView.Symbol.CHECK else HudCardView.Symbol.named(icon) ?: when (label) {
            "", "Listening", "Opening microphone…" -> HudCardView.Symbol.MICROPHONE
            "Live camera" -> HudCardView.Symbol.CAMERA
            "Confirm plan", "Continue conversation", "Confirm", "Retry capture", "Resume observation", "Use saved photo", "Align photo" -> HudCardView.Symbol.QUESTION
            "Reading", "Reading poster", "Reading slide", "Taking a photo", "Reading name badge", "Reading scene", "Read poster", "Describe slide", "Describe scene", "People in view" -> HudCardView.Symbol.SCAN
            else -> HudCardView.Symbol.GUIDE
        }, tip, gestures, listening)
        wantsSwipes = takesKeys
        val focus = shouldFocus()
        val flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or (if (focus) WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        current.isFocusableInTouchMode = focus
        if (existing == null || focus != focusable) back.reset()
        current.setOnKeyListener { _, _, event -> focusable && routeKey(event) }
        val width = minOf(dp(300), context.resources.displayMetrics.widthPixels - dp(20))
        if (existing == null) {
            current.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
            current.translationY = -(current.measuredHeight + dp(16)).toFloat()
            val params = WindowManager.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
                host.type, flags,
                PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(16); windowAnimations = 0 }
            try { host.manager.addView(current, params); windows = host.manager; forgetWhenRemoved(current) }
            catch (_: WindowManager.BadTokenException) { return }
            catch (_: SecurityException) { return }
            card = current
        } else {
            val params = current.layoutParams as WindowManager.LayoutParams
            if (params.flags != flags || params.width != width) {
                params.flags = flags; params.width = width
                windows.updateViewLayout(current, params)
            }
        }
        if (focus && (existing == null || !focusable)) current.requestFocus()
        focusable = focus
        if (existing == null || leaving) {
            leaving = false
            current.animate().withEndAction(null).cancel()
            current.animate().translationY(0f).alpha(1f).setDuration(220).start()
        }
        main.removeCallbacks(expire)
        if (expireWhenIdle) main.postDelayed(expire, 75000)
    }

    private fun shouldFocus() = wantsSwipes && !GuideInputActivity.ownsKeys && !HudKeyService.connected && !HudKeyService.passingBack

    private fun updateFocus(view: View) {
        if (!view.isAttachedToWindow) return
        val focus = shouldFocus()
        if (focus == focusable) return
        val params = view.layoutParams as WindowManager.LayoutParams
        val mask = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        params.flags = (params.flags and mask.inv()) or (if (focus) WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        focusable = focus
        view.isFocusableInTouchMode = focus
        back.reset()
        windows.updateViewLayout(view, params)
        if (focus) view.requestFocus()
    }

    /** Forgets a card whose window was removed. */
    private fun forgetWhenRemoved(view: HudCardView) = view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) {
            v.removeOnAttachStateChangeListener(this)
            if (card === v) { card = null; leaving = false; focusable = false; back.reset(); main.removeCallbacks(expire) }
        }
    })

    fun hide() {
        val current = card ?: return
        if (leaving) return
        leaving = true
        HudVoiceTap.cancel()
        main.removeCallbacks(expire)
        current.animate().translationY(-(current.height + dp(16)).toFloat()).alpha(0f).setDuration(270)
            .withEndAction { if (card === current && leaving) clear() }.start()
    }

    fun clear() {
        main.removeCallbacks(expire)
        main.removeCallbacks(restore); HudKeyService.passingBack = false
        HudVoiceTap.cancel()
        leaving = false
        val current = card ?: return
        card = null
        back.reset(); focusable = false
        current.animate().withEndAction(null).cancel()
        runCatching { windows.removeViewImmediate(current) }
    }
}
