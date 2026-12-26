package com.raven.app

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlin.math.abs

/**
 * SwipeRefreshLayout adaptado para WebView:
 * - Nunca intercepta deslizamientos horizontales (carruseles de películas/series).
 * - Nunca interfiere al hacer scroll normal hacia abajo en la página.
 * - Exige un gesto vertical intencional hacia abajo en el tope para recargar.
 */
class RavenSwipeRefreshLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SwipeRefreshLayout(context, attrs) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f
    private var declined = false

    init {
        val density = context.resources.displayMetrics.density
        setDistanceToTriggerSync((150 * density).toInt())
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = ev.x
                startY = ev.y
                declined = false
            }

            MotionEvent.ACTION_MOVE -> {
                if (declined) return false
                val dx = ev.x - startX
                val dy = ev.y - startY
                val absDx = abs(dx)
                val absDy = abs(dy)

                // Si el usuario desliza en horizontal (carrusel) o scrollea hacia abajo, cede el control al WebView.
                if (absDx > touchSlop && absDx > absDy * 0.8f) {
                    declined = true
                    return false
                }
                if (dy < -touchSlop) {
                    declined = true
                    return false
                }
                // Exige un arrastre vertical claro hacia abajo antes de activar el indicador de recarga.
                if (dy < touchSlop * 2.2f || absDy < absDx * 1.5f) {
                    return false
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                declined = false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }
}
