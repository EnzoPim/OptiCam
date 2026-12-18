package com.opticam.x9pro

import android.content.Context
import android.util.AttributeSet
import android.view.TextureView

/**
 * AutoFitTextureView
 *
 * TextureView que mantem o aspect ratio configurado via [setAspectRatio]
 * — evita esticamento do preview quando a resolucao do sensor nao bate
 * com o tamanho do container na tela.
 *
 * Reconstruido a partir do APK app-debug (classe `Lcom/opticam/x9pro/AutoFitTextureView;`).
 */
class AutoFitTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : TextureView(context, attrs, defStyle) {

    private var ratioWidth: Int = 0
    private var ratioHeight: Int = 0

    fun setAspectRatio(width: Int, height: Int) {
        require(width >= 0 && height >= 0) { "Size cannot be negative." }
        ratioWidth = width
        ratioHeight = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        if (ratioWidth == 0 || ratioHeight == 0) {
            setMeasuredDimension(width, height)
        } else if (width < (ratioWidth * height) / ratioHeight) {
            setMeasuredDimension(width, (ratioHeight * width) / ratioWidth)
        } else {
            setMeasuredDimension((ratioWidth * height) / ratioHeight, height)
        }
    }
}
