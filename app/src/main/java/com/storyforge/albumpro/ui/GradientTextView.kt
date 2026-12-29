package com.storyforge.albumpro.ui

import android.content.Context
import android.graphics.LinearGradient
import android.graphics.Shader
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView

/** 深棕 -> 琥珀棕的水平渐变标题文字。 */
class GradientTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private val startColor = 0xFF33231A.toInt()
    private val endColor = 0xFF9A5E2C.toInt()
    private var shaderWidth = -1f
    private var ready = false

    init {
        ready = true
        updateShader()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateShader()
    }

    override fun setText(text: CharSequence?, type: BufferType?) {
        super.setText(text, type)
        if (ready) updateShader()
    }

    private fun updateShader() {
        if (!ready) return
        val tw = paint.measureText(text?.toString() ?: "")
        if (tw <= 0f) {
            paint.shader = null
            shaderWidth = -1f
            return
        }
        if (tw != shaderWidth) {
            shaderWidth = tw
            paint.shader = LinearGradient(0f, 0f, tw, 0f, startColor, endColor, Shader.TileMode.CLAMP)
        }
    }
}
