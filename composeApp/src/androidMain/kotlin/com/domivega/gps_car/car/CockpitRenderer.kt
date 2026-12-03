package com.domivega.gps_car.car

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import com.domivega.gps_car.fuel.FuelClass
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Draws the A+C cockpit (gauge · energy flow · speed and trip) on the car Surface.
 * Laid out on a 1208×600 logical board (a 1280×600 head unit minus the host's rail)
 * and scaled uniformly to whatever surface the host hands us.
 */
class CockpitRenderer {
    private val bg = Color.parseColor("#070c16")
    private val panel = Color.parseColor("#0b1220")
    private val border = Color.parseColor("#16213a")
    private val track = Color.parseColor("#1a2740")
    private val label = Color.parseColor("#8a97ab")
    private val text = Color.parseColor("#e8eef7")
    private val accent = Color.parseColor("#3fb6ff")
    private val amber = Color.parseColor("#f5a524")
    private val green = Color.parseColor("#3fd39a")
    private val red = Color.parseColor("#e5484d")

    private val condensed = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    private val bold = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dash = DashPathEffect(floatArrayOf(10f, 8f), 0f)
    private val rect = RectF()
    private val path = Path()

    fun draw(canvas: Canvas, width: Int, height: Int, m: CockpitModel) {
        canvas.drawColor(bg)
        val s = min(width / W, height / H)
        canvas.save()
        canvas.translate((width - W * s) / 2f, (height - H * s) / 2f)
        canvas.scale(s, s)
        drawLeft(canvas, m)
        drawCenter(canvas, m)
        drawRight(canvas, m)
        canvas.restore()
    }

    // ---- left: gauge + bar ------------------------------------------------------------

    private fun drawLeft(c: Canvas, m: CockpitModel) {
        val x = PAD; val w = LEFT_W
        panel(c, x, PAD, w, PANEL_H)
        val electric = m.fuelClass == FuelClass.FULL_ELECTRIC
        label(c, if (electric) "PACK POWER" else "TACHOMETER", x + 20f, PAD + 34f)

        val cx = x + w / 2f; val cy = PAD + 210f; val r = 110f
        rect.set(cx - r, cy - r, cx + r, cy + r)
        arc(c, 0f, 1f, track, 16f)
        m.gaugeRedFrom?.let { arc(c, it, 1f, red, 16f) }
        val color = when {
            m.gaugeNote != null && electric -> green
            electric -> accent
            m.gaugeRedFrom != null && m.gaugeFraction >= m.gaugeRedFrom -> red
            else -> accent
        }
        val from = min(m.gaugeZeroAt, m.gaugeFraction)
        val to = maxOf(m.gaugeZeroAt, m.gaugeFraction)
        if (to > from) arc(c, from, to, color, 16f)
        // Needle
        val a = Math.toRadians((START + SWEEP * m.gaugeFraction).toDouble())
        stroke.color = text; stroke.strokeWidth = 4f; stroke.pathEffect = null
        c.drawLine(
            cx + (r - 36f) * cos(a).toFloat(), cy + (r - 36f) * sin(a).toFloat(),
            cx + (r + 4f) * cos(a).toFloat(), cy + (r + 4f) * sin(a).toFloat(), stroke,
        )
        centered(c, m.gaugeValue, cx, cy + 18f, 64f, text, bold)
        centered(c, m.gaugeUnit, cx, cy + 50f, 20f, label, condensed)
        m.gaugeNote?.let { centered(c, it, cx, cy + r + 52f, 22f, green, condensed) }

        label(c, m.barLabel, x + 20f, PAD + 430f)
        bar(c, x + 20f, PAD + 446f, w - 40f, 12f, m.barFraction, if (electric) green else amber)
    }

    private fun arc(c: Canvas, from: Float, to: Float, color: Int, width: Float) {
        stroke.color = color; stroke.strokeWidth = width; stroke.pathEffect = null
        c.drawArc(rect, START + SWEEP * from, SWEEP * (to - from), false, stroke)
    }

    // ---- center: chips, energy flow, eco bar ------------------------------------------

    private fun drawCenter(c: Canvas, m: CockpitModel) {
        val x = PAD + LEFT_W + GAP
        val w = W - 2 * PAD - LEFT_W - RIGHT_W - 2 * GAP
        panel(c, x, PAD, w, PANEL_H)

        // Chips on the left half; the host's action strip owns the top-right corner.
        var cxp = x + 20f
        for ((name, ok) in m.chips) {
            txt.textSize = 20f; txt.typeface = condensed
            val tw = txt.measureText(name) + 40f
            fill.color = track
            rect.set(cxp, PAD + 16f, cxp + tw, PAD + 50f)
            c.drawRoundRect(rect, 17f, 17f, fill)
            fill.color = if (ok) green else amber
            c.drawCircle(cxp + 16f, PAD + 33f, 5f, fill)
            txt.color = text
            c.drawText(name, cxp + 28f, PAD + 40f, txt)
            cxp += tw + 8f
        }

        label(c, "ENERGY FLOW", x + 20f, PAD + 92f)
        val badgeColor = when (m.mode) {
            FlowMode.ENGINE -> amber
            FlowMode.EV, FlowMode.REGEN -> green
            FlowMode.OFF -> label
        }
        txt.textSize = 18f; txt.typeface = bold
        val bw = txt.measureText(m.mode.badge) + 24f
        stroke.color = badgeColor; stroke.strokeWidth = 2f; stroke.pathEffect = null
        rect.set(x + w - 20f - bw, PAD + 72f, x + w - 20f, PAD + 100f)
        c.drawRoundRect(rect, 6f, 6f, stroke)
        txt.color = badgeColor
        c.drawText(m.mode.badge, rect.left + 12f, PAD + 93f, txt)

        val bx = x + (w - BOX_W) / 2f
        val by = PAD + 116f
        drawFlow(c, m, bx, by)
        centered(c, m.flowCaption, x + w / 2f, by + BOX_H + 34f, 22f, text, condensed)

        val ex = x + 20f; val ew = w - 40f; val ey = PAD + PANEL_H - 56f
        val zones = if (m.fuelClass.usesBattery) {
            listOf(Triple("CHARGE", 0.22f, green), Triple("ECO", 0.56f, accent), Triple("POWER", 0.22f, amber))
        } else {
            listOf(Triple("ECO", 0.6f, accent), Triple("POWER", 0.4f, amber))
        }
        var zx = ex
        for ((name, share, color) in zones) {
            val zw = ew * share
            fill.color = color; fill.alpha = 90
            c.drawRect(zx + 1f, ey, zx + zw - 1f, ey + 12f, fill)
            fill.alpha = 255
            label(c, name, zx, ey + 36f)
            zx += zw
        }
        val nx = ex + ew * m.ecoNeedle
        fill.color = Color.WHITE
        c.drawRect(nx - 2f, ey - 8f, nx + 2f, ey + 20f, fill)
    }

    private fun drawFlow(c: Canvas, m: CockpitModel, bx: Float, by: Float) {
        val rightX = bx + BOX_W - NODE_W
        val midY = by + (BOX_H - NODE_H) / 2f
        val wheelsIn = rightX
        when (m.fuelClass) {
            FuelClass.FULL_ELECTRIC -> {
                node(c, "Battery", bx, midY, green, true)
                node(c, "Wheels", rightX, midY, text, true)
                val y = midY + NODE_H / 2f
                if (m.mode == FlowMode.REGEN) arrow(c, wheelsIn, y, bx + NODE_W, y, green, false)
                else arrow(c, bx + NODE_W, y, wheelsIn, y, green, false)
            }
            FuelClass.HYBRID -> {
                val engineOn = m.mode == FlowMode.ENGINE
                val topY = by; val botY = by + BOX_H - NODE_H
                node(c, "Engine", bx, topY, amber, engineOn)
                node(c, "Battery", bx, botY, green, !engineOn)
                node(c, "Wheels", rightX, midY, text, true)
                val wy = midY + NODE_H / 2f
                // Engine ↔ battery link is informational only.
                line(c, bx + NODE_W / 2f, topY + NODE_H, bx + NODE_W / 2f, botY, label, true)
                if (engineOn) arrow(c, bx + NODE_W, topY + NODE_H / 2f, wheelsIn, wy - 10f, amber, false)
                else line(c, bx + NODE_W, topY + NODE_H / 2f, wheelsIn, wy - 10f, label, true)
                val sx = bx + NODE_W; val sy = botY + NODE_H / 2f
                when (m.mode) {
                    FlowMode.EV -> curve(c, sx, sy, wheelsIn, wy + 10f, green)
                    FlowMode.REGEN -> curve(c, wheelsIn, wy + 10f, sx, sy, green)
                    else -> line(c, sx, sy, wheelsIn, wy + 10f, label, true)
                }
            }
            else -> {
                val on = m.mode == FlowMode.ENGINE
                node(c, "Engine", bx, midY, amber, on)
                node(c, "Wheels", rightX, midY, text, true)
                val y = midY + NODE_H / 2f
                if (on) arrow(c, bx + NODE_W, y, wheelsIn, y, amber, false)
                else line(c, bx + NODE_W, y, wheelsIn, y, label, true)
            }
        }
    }

    private fun node(c: Canvas, name: String, x: Float, y: Float, color: Int, active: Boolean) {
        rect.set(x, y, x + NODE_W, y + NODE_H)
        fill.color = track
        c.drawRoundRect(rect, 12f, 12f, fill)
        stroke.color = if (active) color else border
        stroke.strokeWidth = 2.5f; stroke.pathEffect = null
        c.drawRoundRect(rect, 12f, 12f, stroke)
        centered(c, name, x + NODE_W / 2f, y + NODE_H / 2f + 9f, 24f, if (active) text else label, bold)
    }

    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, dashed: Boolean) {
        stroke.color = color; stroke.strokeWidth = 3f
        stroke.pathEffect = if (dashed) dash else null
        c.drawLine(x1, y1, x2, y2, stroke)
        stroke.pathEffect = null
    }

    private fun arrow(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, dashed: Boolean) {
        line(c, x1, y1, x2 - 6f * sign(x2 - x1), y2, color, dashed)
        head(c, x2, y2, atan2(y2 - y1, x2 - x1), color)
    }

    private fun curve(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int) {
        path.reset()
        path.moveTo(x1, y1)
        val ctrlX = (x1 + x2) / 2f
        val ctrlY = maxOf(y1, y2) + 10f
        path.quadTo(ctrlX, ctrlY, x2, y2)
        stroke.color = color; stroke.strokeWidth = 4f; stroke.pathEffect = null
        c.drawPath(path, stroke)
        head(c, x2, y2, atan2(y2 - ctrlY, x2 - ctrlX), color)
    }

    private fun head(c: Canvas, x: Float, y: Float, angle: Float, color: Int) {
        val l = 16f; val spread = 0.45
        path.reset()
        path.moveTo(x, y)
        path.lineTo(x - l * cos(angle - spread).toFloat(), y - l * sin(angle - spread).toFloat())
        path.lineTo(x - l * cos(angle + spread).toFloat(), y - l * sin(angle + spread).toFloat())
        path.close()
        fill.color = color
        c.drawPath(path, fill)
    }

    // ---- right: speed, metrics, level -------------------------------------------------

    private fun drawRight(c: Canvas, m: CockpitModel) {
        val x = W - PAD - RIGHT_W; val w = RIGHT_W
        panel(c, x, PAD, w, PANEL_H)
        val cx = x + w / 2f

        txt.textSize = 20f; txt.typeface = condensed
        val cw = txt.measureText(m.fuelChip) + 28f
        fill.color = track
        rect.set(cx - cw / 2f, PAD + 18f, cx + cw / 2f, PAD + 50f)
        c.drawRoundRect(rect, 16f, 16f, fill)
        centered(c, m.fuelChip, cx, PAD + 41f, 20f, if (m.fuelClass.usesBattery) green else amber, condensed)

        centered(c, m.speed, cx, PAD + 160f, 104f, text, bold)
        centered(c, "km/h", cx, PAD + 192f, 22f, label, condensed)

        val cellW = (w - 40f) / 2f
        m.metrics.forEachIndexed { i, metric ->
            val mx = x + 20f + (i % 2) * cellW
            val my = PAD + 236f + (i / 2) * 92f
            label(c, metric.label.uppercase(), mx, my)
            txt.textSize = 36f; txt.typeface = bold; txt.color = text
            c.drawText(metric.value, mx, my + 40f, txt)
            val vw = txt.measureText(metric.value)
            txt.textSize = 16f; txt.typeface = condensed; txt.color = label
            c.drawText(metric.unit, mx + vw + 6f, my + 40f, txt)
        }

        val ly = PAD + 448f
        label(c, m.levelLabel.uppercase(), x + 20f, ly)
        txt.textSize = 18f; txt.typeface = bold; txt.color = text
        txt.textAlign = Paint.Align.RIGHT
        c.drawText(m.levelText, x + w - 20f, ly, txt)
        txt.textAlign = Paint.Align.LEFT
        val electric = m.fuelClass == FuelClass.FULL_ELECTRIC
        bar(c, x + 20f, ly + 14f, w - 40f, 12f, m.levelFraction ?: 0f, if (electric) green else amber)
        label(c, m.odometer, x + 20f, ly + 64f)
    }

    // ---- primitives -------------------------------------------------------------------

    private fun panel(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        rect.set(x, y, x + w, y + h)
        fill.color = panel
        c.drawRoundRect(rect, 18f, 18f, fill)
        stroke.color = border; stroke.strokeWidth = 2f; stroke.pathEffect = null
        c.drawRoundRect(rect, 18f, 18f, stroke)
    }

    private fun bar(c: Canvas, x: Float, y: Float, w: Float, h: Float, f: Float, color: Int) {
        rect.set(x, y, x + w, y + h)
        fill.color = track
        c.drawRoundRect(rect, h / 2f, h / 2f, fill)
        if (f > 0f) {
            rect.set(x, y, x + w * f.coerceIn(0f, 1f), y + h)
            fill.color = color
            c.drawRoundRect(rect, h / 2f, h / 2f, fill)
        }
    }

    private fun label(c: Canvas, s: String, x: Float, y: Float) {
        txt.textSize = 18f; txt.typeface = condensed; txt.color = label
        c.drawText(s, x, y, txt)
    }

    private fun centered(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, face: Typeface) {
        txt.textSize = size; txt.typeface = face; txt.color = color
        txt.textAlign = Paint.Align.CENTER
        c.drawText(s, x, y, txt)
        txt.textAlign = Paint.Align.LEFT
    }

    private fun sign(v: Float) = if (v < 0) -1f else 1f

    private companion object {
        const val W = 1208f
        const val H = 600f
        const val PAD = 16f
        const val GAP = 12f
        const val LEFT_W = 330f
        const val RIGHT_W = 290f
        const val PANEL_H = H - 2 * PAD
        const val BOX_W = 372f
        const val BOX_H = 250f
        const val NODE_W = 124f
        const val NODE_H = 82f
        const val START = 135f
        const val SWEEP = 270f
    }
}
