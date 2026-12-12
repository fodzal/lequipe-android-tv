package io.github.fodzal.equipetv

import android.content.Context
import android.util.AttributeSet
import android.widget.ImageView

/** ImageView au format 16:9, calé sur la largeur de la colonne. */
class AspectImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ImageView(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, w * 9 / 16)
    }
}
