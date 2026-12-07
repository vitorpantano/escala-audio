package com.escala.intercom.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.escala.intercom.R

/**
 * Botão circular grande e de alto contraste, desenhado manualmente (sem layouts)
 * para ser leve e legível sob sol forte e com luvas.
 */
@SuppressLint("ViewConstructor")
class FloatingButtonView(context: Context) : View(context) {

    enum class Visual { DISCONNECTED, CONNECTING, STANDBY, TRANSMITTING }

    private val density = resources.displayMetrics.density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
        color = Color.WHITE
    }
    private val peerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f * density
        color = Color.WHITE
    }
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val slashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 11f * density
        isFakeBoldText = true
    }

    private val micIcon: Drawable = ContextCompat.getDrawable(context, R.drawable.ic_mic)!!.mutate()

    private var visual = Visual.DISCONNECTED
    private var peerTalking = false
    private var pttMode = false
    private var pulse = 0f

    private val pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1100
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            pulse = it.animatedValue as Float
            invalidate()
        }
    }

    fun render(visual: Visual, peerTalking: Boolean, pttMode: Boolean) {
        val changed = visual != this.visual || peerTalking != this.peerTalking || pttMode != this.pttMode
        this.visual = visual
        this.peerTalking = peerTalking
        this.pttMode = pttMode
        val shouldPulse = visual == Visual.TRANSMITTING || visual == Visual.CONNECTING
        if (shouldPulse && !pulseAnimator.isStarted) pulseAnimator.start()
        if (!shouldPulse && pulseAnimator.isStarted) {
            pulseAnimator.cancel()
            pulse = 0f
        }
        contentDescription = when (visual) {
            Visual.DISCONNECTED -> "Intercomunicador desconectado"
            Visual.CONNECTING -> "Conectando ao outro celular"
            Visual.STANDBY -> "Conectado, microfone mudo"
            Visual.TRANSMITTING -> "Transmitindo voz"
        }
        if (changed) invalidate()
    }

    override fun onDetachedFromWindow() {
        pulseAnimator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        // A view tem margem para o "halo" pulsante; o botão ocupa o círculo interno.
        val radius = BUTTON_DP * density / 2f

        val color = when (visual) {
            Visual.DISCONNECTED -> COLOR_GREY
            Visual.CONNECTING -> COLOR_GREY
            Visual.STANDBY -> COLOR_GREEN
            Visual.TRANSMITTING -> COLOR_RED
        }

        if (pulse > 0f) {
            val haloColor = if (visual == Visual.TRANSMITTING) COLOR_ORANGE else COLOR_GREY_LIGHT
            pulsePaint.color = haloColor
            pulsePaint.alpha = ((1f - pulse) * 160).toInt()
            canvas.drawCircle(cx, cy, radius + HALO_DP * density * pulse, pulsePaint)
        }

        fillPaint.color = color
        canvas.drawCircle(cx, cy, radius, fillPaint)
        canvas.drawCircle(cx, cy, radius - borderPaint.strokeWidth / 2f, borderPaint)

        if (peerTalking) {
            // Anel externo: o outro motociclista está falando.
            canvas.drawCircle(cx, cy, radius + 6f * density, peerRingPaint)
        }

        val iconSize = (radius * 0.95f).toInt()
        val left = (cx - iconSize / 2f).toInt()
        val top = (cy - iconSize / 2f - radius * 0.12f).toInt()
        micIcon.setBounds(left, top, left + iconSize, top + iconSize)
        micIcon.draw(canvas)

        if (visual != Visual.TRANSMITTING) {
            // Traço diagonal = microfone mudo/desconectado.
            val d = iconSize * 0.42f
            val iy = top + iconSize / 2f
            canvas.drawLine(cx - d, iy - d, cx + d, iy + d, slashPaint)
        }

        val label = when (visual) {
            Visual.DISCONNECTED -> "OFF"
            Visual.CONNECTING -> "..."
            Visual.STANDBY -> if (pttMode) "PTT" else "MUDO"
            Visual.TRANSMITTING -> "AO VIVO"
        }
        canvas.drawText(label, cx, cy + radius * 0.72f, labelPaint)
    }

    companion object {
        const val BUTTON_DP = 76f
        const val HALO_DP = 14f

        /** Tamanho total da view (botão + halo dos dois lados). */
        const val VIEW_DP = BUTTON_DP + HALO_DP * 2

        private val COLOR_GREY = Color.parseColor("#5F6368")
        private val COLOR_GREY_LIGHT = Color.parseColor("#B0B4B8")
        private val COLOR_GREEN = Color.parseColor("#00A152")
        private val COLOR_RED = Color.parseColor("#E53935")
        private val COLOR_ORANGE = Color.parseColor("#FF6D00")
    }
}
