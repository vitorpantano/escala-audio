package com.escala.intercom.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import com.escala.intercom.data.IntercomSettings
import com.escala.intercom.data.IntercomUiState
import com.escala.intercom.data.LinkState
import com.escala.intercom.data.TalkMode
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Gerencia o botão flutuante (TYPE_APPLICATION_OVERLAY) exibido sobre Maps/Waze.
 * Deve ser usado somente na main thread.
 */
class OverlayController(
    context: Context,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        /** Toque simples no modo Toggle. */
        fun onToggleTalk()

        /** Pressionar (true) / soltar (false) no modo Push-to-Talk. */
        fun onPushToTalk(pressed: Boolean)
    }

    private val appContext = context.applicationContext
    private val windowManager: WindowManager = appContext.getSystemService(WindowManager::class.java)!!
    private val density = appContext.resources.displayMetrics.density
    private val viewSizePx = (FloatingButtonView.VIEW_DP * density).roundToInt()
    private val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop

    private var view: FloatingButtonView? = null
    private var params: WindowManager.LayoutParams? = null
    private var snapAnimator: ValueAnimator? = null

    private var talkMode = TalkMode.TOGGLE
    private var connected = false

    val isShowing: Boolean get() = view != null

    fun canDraw(): Boolean = Settings.canDrawOverlays(appContext)

    // ------------------------------------------------------------------ Exibição

    fun show(): Boolean {
        if (view != null) return true
        if (!canDraw()) {
            Log.w(TAG, "Sem permissão SYSTEM_ALERT_WINDOW")
            return false
        }
        val (screenW, screenH) = screenSize()
        val (savedX, savedY) = IntercomSettings.overlayPosition(screenW - viewSizePx, screenH / 3)

        val lp = WindowManager.LayoutParams(
            viewSizePx,
            viewSizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX.coerceIn(0, (screenW - viewSizePx).coerceAtLeast(0))
            y = savedY.coerceIn(0, (screenH - viewSizePx).coerceAtLeast(0))
        }

        val v = FloatingButtonView(appContext)
        v.setOnTouchListener(TouchHandler())
        return try {
            windowManager.addView(v, lp)
            view = v
            params = lp
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Falha ao adicionar overlay", e)
            false
        }
    }

    fun hide() {
        snapAnimator?.cancel()
        snapAnimator = null
        view?.let { runCatching { windowManager.removeView(it) } }
        view = null
        params = null
    }

    fun render(state: IntercomUiState, mode: TalkMode) {
        talkMode = mode
        connected = state.isConnected
        val visual = when (state.linkState) {
            LinkState.IDLE -> FloatingButtonView.Visual.DISCONNECTED
            LinkState.LISTENING, LinkState.CONNECTING, LinkState.RECONNECTING ->
                FloatingButtonView.Visual.CONNECTING
            LinkState.CONNECTED ->
                if (state.transmitting) FloatingButtonView.Visual.TRANSMITTING
                else FloatingButtonView.Visual.STANDBY
        }
        view?.render(visual, state.peerTransmitting, mode == TalkMode.PUSH_TO_TALK)
    }

    // ------------------------------------------------------------------ Toque / arraste

    private inner class TouchHandler : android.view.View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false
        private var pttHeld = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: android.view.View, event: MotionEvent): Boolean {
            val lp = params ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    dragging = false
                    if (talkMode == TalkMode.PUSH_TO_TALK && connected) {
                        pttHeld = true
                        vibrate(VIBRATE_PRESS_MS)
                        callbacks.onPushToTalk(true)
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    // No PTT a mão tende a se mexer: exige arraste bem maior para não cortar a fala.
                    val slop = if (pttHeld) touchSlop * PTT_SLOP_FACTOR else touchSlop
                    if (!dragging && hypot(dx, dy) > slop) {
                        dragging = true
                        if (pttHeld) {
                            pttHeld = false
                            callbacks.onPushToTalk(false)
                        }
                    }
                    if (dragging) {
                        val (screenW, screenH) = screenSize()
                        lp.x = (startX + dx).roundToInt().coerceIn(0, (screenW - viewSizePx).coerceAtLeast(0))
                        lp.y = (startY + dy).roundToInt().coerceIn(0, (screenH - viewSizePx).coerceAtLeast(0))
                        runCatching { windowManager.updateViewLayout(v, lp) }
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    when {
                        dragging -> snapToEdge()
                        pttHeld -> {
                            pttHeld = false
                            vibrate(VIBRATE_RELEASE_MS)
                            callbacks.onPushToTalk(false)
                        }
                        talkMode == TalkMode.TOGGLE -> {
                            vibrate(VIBRATE_PRESS_MS)
                            callbacks.onToggleTalk()
                        }
                        else -> vibrate(VIBRATE_RELEASE_MS) // PTT sem conexão: só feedback tátil
                    }
                    dragging = false
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (pttHeld) {
                        pttHeld = false
                        callbacks.onPushToTalk(false)
                    }
                    if (dragging) snapToEdge()
                    dragging = false
                    return true
                }
            }
            return false
        }
    }

    /** Encaixa o botão na borda lateral mais próxima com animação. */
    private fun snapToEdge() {
        val v = view ?: return
        val lp = params ?: return
        val (screenW, _) = screenSize()
        val center = lp.x + viewSizePx / 2
        val targetX = if (center < screenW / 2) 0 else (screenW - viewSizePx).coerceAtLeast(0)
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(lp.x, targetX).apply {
            duration = (150 + abs(targetX - lp.x) / 4).toLong().coerceAtMost(350)
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                lp.x = it.animatedValue as Int
                runCatching { windowManager.updateViewLayout(v, lp) }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    IntercomSettings.saveOverlayPosition(lp.x, lp.y)
                }
            })
            start()
        }
    }

    // ------------------------------------------------------------------ Utilitários

    private fun screenSize(): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = appContext.resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }

    private fun vibrate(ms: Long) {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Vibrator::class.java)
        }
        if (vibrator?.hasVibrator() == true) {
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    companion object {
        private const val TAG = "Overlay"
        private const val PTT_SLOP_FACTOR = 4
        private const val VIBRATE_PRESS_MS = 45L
        private const val VIBRATE_RELEASE_MS = 20L
    }
}
