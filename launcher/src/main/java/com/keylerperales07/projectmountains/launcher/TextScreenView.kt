package com.keylerperales07.projectmountains.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.keylerperales07.projectmountains.resimdos.runtime.Cp437
import com.keylerperales07.projectmountains.resimdos.runtime.KeyboardBuffer
import com.keylerperales07.projectmountains.resimdos.runtime.TextScreen

// monitor de 320x200: cada celda mide 4x8 antes de escalar
class TextScreenView @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null
) : View(ctx, attrs) {
    var screen: TextScreen? = null
    var onKey: ((ascii: Int, scan: Int) -> Unit)? = null

    var endHint = false

    private val pBg = Paint()
    private val pFg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pHint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glyph = CharArray(1)
    private val pPix = Paint()
    private val pix = IntArray(320 * 200)
    private val dst = Rect()
    private var bmp: Bitmap? = null
    private var blink = true
    private var fitW = 0f

    private val tick = object : Runnable {
        override fun run() {
            blink = !blink
            if (screen != null && isShown && screen?.isGraphics != true) invalidate()
            postDelayed(this, BLINK_MS)
        }
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        pHint.color = Color.YELLOW
        pPix.isFilterBitmap = false
    }

    fun setFont(tf: Typeface) {
        pFg.typeface = tf
        pHint.typeface = tf
        fitW = 0f
    }

    fun refresh() = postInvalidateOnAnimation()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        postDelayed(tick, BLINK_MS)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    private fun fit(cw: Float) {
        if (cw == fitW) return
        pFg.textSize = 100f
        val adv = pFg.measureText("M")
        pFg.textSize = 100f * cw / adv
        pHint.textSize = pFg.textSize
        fitW = cw
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val s = screen ?: return
        if (s.isGraphics) {
            drawGraphics(canvas, s)
            return
        }
        val cw = width / s.columns.toFloat()
        val chh = height / s.rows.toFloat()
        fit(cw)

        val fm = pFg.fontMetrics
        val base = (chh - (fm.descent - fm.ascent)) / 2f - fm.ascent

        for (r in 0 until s.rows) {
            for (c in 0 until s.columns) cell(canvas, s, r, c, c * cw, r * chh, cw, chh, base)
        }

        if (blink) {
            val a = s.attrAt(s.cursorRow, s.cursorCol)
            pBg.color = PALETA[a and 0x0F]
            val x = s.cursorCol * cw
            val y = s.cursorRow * chh
            canvas.drawRect(x, y + chh * 0.8f, x + cw, y + chh, pBg)
        }

        if (endHint) hint(canvas)
    }

    private fun drawGraphics(canvas: Canvas, s: TextScreen) {
        val b = bmp ?: Bitmap.createBitmap(320, 200, Bitmap.Config.ARGB_8888).also { bmp = it }
        val col = IntArray(4) { s.rgb(it) }
        for (y in 0 until 200) {
            for (x in 0 until 320) pix[y * 320 + x] = col[s.pixel(x, y)]
        }
        b.setPixels(pix, 0, 320, 0, 0, 320, 200)
        dst.set(0, 0, width, height)
        canvas.drawBitmap(b, null, dst, pPix)
        if (endHint) hint(canvas)
    }

    private fun hint(canvas: Canvas) {
        fit(width / 80f)
        val chh = height / 25f
        val fm = pFg.fontMetrics
        val base = (chh - (fm.descent - fm.ascent)) / 2f - fm.ascent
        val msg = "[ fin del programa - toca o pulsa una tecla ]"
        pBg.color = Color.BLACK
        canvas.drawRect(0f, height - chh, width.toFloat(), height.toFloat(), pBg)
        canvas.drawText(msg, (width - pHint.measureText(msg)) / 2f, height - chh + base, pHint)
    }

    private fun cell(canvas: Canvas, s: TextScreen, r: Int, c: Int, x: Float, y: Float, cw: Float, chh: Float, base: Float) {
        val code = s.charAt(r, c)
        val a = s.attrAt(r, c)

        val bg = (a shr 4) and 7
        if (bg != 0) {
            pBg.color = PALETA[bg]
            canvas.drawRect(x, y, x + cw + 0.5f, y + chh + 0.5f, pBg)
        }
        if (code == 0x20 || code == 0) return
        if ((a and 0x80) != 0 && !blink) return

        pFg.color = PALETA[a and 0x0F]
        glyph[0] = Cp437.glyph(code)
        canvas.drawText(glyph, 0, 1, x, y + base, pFg)
    }

    private fun emit(ascii: Int, scan: Int) {
        onKey?.invoke(ascii, scan)
    }

    private fun sendChar(ch: Char) {
        if (ch == '\n') {
            emit(KeyboardBuffer.ENTER, 0x1C)
            return
        }
        val code = Cp437.encode(ch) ?: return
        emit(code, KeyboardBuffer.scanFor(code))
    }

    private fun mapKey(keyCode: Int, ev: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> emit(0, 0x48)
            KeyEvent.KEYCODE_DPAD_DOWN -> emit(0, 0x50)
            KeyEvent.KEYCODE_DPAD_LEFT -> emit(0, 0x4B)
            KeyEvent.KEYCODE_DPAD_RIGHT -> emit(0, 0x4D)
            KeyEvent.KEYCODE_PAGE_UP -> emit(0, 0x49)
            KeyEvent.KEYCODE_PAGE_DOWN -> emit(0, 0x51)
            KeyEvent.KEYCODE_MOVE_HOME -> emit(0, 0x47)
            KeyEvent.KEYCODE_MOVE_END -> emit(0, 0x4F)
            KeyEvent.KEYCODE_FORWARD_DEL -> emit(0, 0x53)
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> emit(KeyboardBuffer.ENTER, 0x1C)
            KeyEvent.KEYCODE_DEL -> emit(0x08, 0x0E)
            KeyEvent.KEYCODE_ESCAPE -> emit(0x1B, 0x01)
            KeyEvent.KEYCODE_TAB -> emit(0x09, 0x0F)
            else -> return otherKey(keyCode, ev)
        }
        return true
    }

    private fun otherKey(keyCode: Int, ev: KeyEvent): Boolean {
        if (keyCode in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F10) {
            emit(0, 0x3B + (keyCode - KeyEvent.KEYCODE_F1))
            return true
        }
        if (ev.isCtrlPressed && keyCode == KeyEvent.KEYCODE_C) {
            emit(0x03, 0x2E)
            return true
        }
        val u = ev.unicodeChar
        if (u <= 0 || u > 0xFFFF) return false
        sendChar(u.toChar())
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (mapKey(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // visible-password y sin sugerencias: cada letra llega sin corregir
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN

        return object : BaseInputConnection(this@TextScreenView, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                text?.forEach { sendChar(it) }
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(maxOf(beforeLength, 1)) { emit(0x08, 0x0E) }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) mapKey(event.keyCode, event)
                return true
            }
        }
    }

    companion object {
        private const val BLINK_MS = 530L

        private val PALETA = intArrayOf(
            0xFF000000.toInt(), 0xFF0000AA.toInt(), 0xFF00AA00.toInt(), 0xFF00AAAA.toInt(),
            0xFFAA0000.toInt(), 0xFFAA00AA.toInt(), 0xFFAA5500.toInt(), 0xFFAAAAAA.toInt(),
            0xFF555555.toInt(), 0xFF5555FF.toInt(), 0xFF55FF55.toInt(), 0xFF55FFFF.toInt(),
            0xFFFF5555.toInt(), 0xFFFF55FF.toInt(), 0xFFFFFF55.toInt(), 0xFFFFFFFF.toInt()
        )
    }
}
