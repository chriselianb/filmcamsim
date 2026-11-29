package com.jastasma.filmcam

import android.content.Context
import android.opengl.GLSurfaceView
import android.util.AttributeSet

/** GLSurfaceView locked to a 3:4 portrait aspect (matches the 4:3 sensor output). */
class AspectGLSurfaceView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = w * 4 / 3
        setMeasuredDimension(w, h)
    }
}
