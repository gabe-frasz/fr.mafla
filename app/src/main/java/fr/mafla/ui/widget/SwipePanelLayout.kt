package fr.mafla.ui.widget

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AnimationUtils
import android.widget.FrameLayout
import fr.mafla.R
import fr.mafla.helper.isMotionEnabled
import kotlin.math.abs
import kotlin.math.min

/**
 * Holds a screen (first child) and a panel (second child) that a drag brings in over it. The
 * panel comes in from the right edge (`app:panelEdge="end"`, the default: a sideways drag) or
 * from the bottom edge (`app:panelEdge="bottom"`: an upwards drag), under the finger, while the
 * screen fades out. By default the screen also drifts a quarter of the way the other way
 * (`app:panelScreenShift`); it can zoom out a little instead (`app:panelScreenScale`). Letting
 * go settles it open or closed (`app:panelSettleDuration`): the way a fast swipe was going, or
 * else whichever side is nearer. A scrim behind both deepens as the panel opens, so the panel
 * reads over any wallpaper.
 *
 * A panel from the bottom edge can also hide the screen where it covers it
 * (`app:panelScreenMask`): the screen dissolves across a soft edge just inside the panel's top,
 * so the two never show through each other.
 */
class SwipePanelLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Listener {
        /** The panel is now headed open or closed, after a drag or from code. */
        fun onPanelTarget(open: Boolean)

        /** The finger took hold of the panel: a drag is about to move it. */
        fun onDragStart() = Unit

        /** The panel came to rest, open or closed. */
        fun onPanelSettled(open: Boolean) = Unit
    }

    var listener: Listener? = null

    /** When false, a drag that would open the panel is left alone (it may mean something else). */
    var canOpen = true

    /**
     * Asked before a drag that would close the panel. False leaves the drag to the panel's
     * content: a list that can still scroll back, say.
     */
    var canClose: () -> Boolean = { true }

    /** 0 is the screen alone, 1 the panel fully open. */
    var progress = 0f
        private set

    /** Where the panel rests, or is headed. */
    var isOpen = false
        private set

    /** The panel moves up and down (from the bottom edge) rather than sideways. */
    private val vertical: Boolean

    /** How far the screen drifts away as the panel opens, as a share of the panel's length. */
    private val screenShift: Float

    /** The screen's scale once it has faded out. */
    private val screenScale: Float

    /** Settling the whole way, in ms. */
    private val settleDuration: Int

    /** The soft edge, inside the panel's top, across which the screen dissolves. 0: no mask. */
    private val screenMask: Float

    /** Erases the screen under the soft edge: keeps it at the edge's top, none at its bottom. */
    private val maskPaint = Paint()

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val flingVelocity = FLING_DP_PER_SECOND * resources.displayMetrics.density
    private var velocityTracker: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var dragStart = 0f
    private var dragStartProgress = 0f
    private var dragSize = 1
    private var settleAnimator: ValueAnimator? = null
    private var motionEnabled = true
    private val scrim = ColorDrawable(0)

    /** The panel's length along the drag: what a drag covers from closed to open. */
    private val size get() = if (vertical) height else width

    init {
        val a = context.obtainStyledAttributes(attrs, R.styleable.SwipePanelLayout, defStyleAttr, 0)
        vertical = a.getInt(R.styleable.SwipePanelLayout_panelEdge, EDGE_END) == EDGE_BOTTOM
        screenShift = a.getFloat(R.styleable.SwipePanelLayout_panelScreenShift, DEFAULT_SCREEN_SHIFT)
        screenScale = a.getFloat(R.styleable.SwipePanelLayout_panelScreenScale, 1f)
        settleDuration = a.getInteger(
            R.styleable.SwipePanelLayout_panelSettleDuration,
            resources.getInteger(R.integer.motion_panel),
        )
        screenMask =
            if (vertical) a.getDimension(R.styleable.SwipePanelLayout_panelScreenMask, 0f) else 0f
        a.recycle()
        if (screenMask > 0f) {
            maskPaint.shader = LinearGradient(
                0f, 0f, 0f, screenMask, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP,
            )
            maskPaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        }
        background = scrim
        applyProgress()
    }

    fun setScrimColor(color: Int) {
        scrim.color = color
        applyProgress()
    }

    fun open(animate: Boolean = true) = settle(open = true, velocity = 0f, animate = animate)

    fun close(animate: Boolean = true) = settle(open = false, velocity = 0f, animate = animate)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Reads settings: once per attach, not on every frame
        motionEnabled = context.isMotionEnabled()
    }

    override fun onDetachedFromWindow() {
        settleAnimator?.cancel()
        stopTracking()
        super.onDetachedFromWindow()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // The panel's offset depends on the size
        applyProgress()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startTracking(ev)
                // Caught while settling: carry on from wherever it is
                if (settleAnimator?.isRunning == true) {
                    beginDrag(ev)
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                if (shouldDrag(ev)) {
                    beginDrag(ev)
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stopTracking()
        }
        return false
    }

    // Reached when no child took the touch, or once a drag began
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            // onInterceptTouchEvent already started tracking it
            MotionEvent.ACTION_DOWN -> Unit

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                if (!dragging) {
                    if (!shouldDrag(ev)) return true
                    beginDrag(ev)
                }
                setProgress(dragStartProgress - (along(ev) - dragStart) / dragSize)
            }

            MotionEvent.ACTION_UP -> if (dragging) release() else stopTracking()

            MotionEvent.ACTION_CANCEL -> {
                if (dragging) settle(open = progress > 0.5f, velocity = 0f, animate = true)
                stopTracking()
            }
        }
        return true
    }

    /** Where the touch is along the drag axis. */
    private fun along(ev: MotionEvent) = if (vertical) ev.y else ev.x

    private fun shouldDrag(ev: MotionEvent): Boolean {
        val dx = ev.x - downX
        val dy = ev.y - downY
        val main = if (vertical) dy else dx
        val cross = if (vertical) dx else dy
        if (abs(main) <= touchSlop || abs(main) <= abs(cross)) return false
        // Towards the panel's edge (left or up) opens, when allowed; away from it closes
        return if (main < 0) progress < 1f && (canOpen || progress > 0f)
        else progress > 0f && canClose()
    }

    private fun beginDrag(ev: MotionEvent) {
        settleAnimator?.cancel()
        listener?.onDragStart()
        dragging = true
        dragStart = along(ev)
        dragStartProgress = progress
        // Fixed for the whole drag, so the keyboard coming or going doesn't make it jump
        dragSize = size.coerceAtLeast(1)
        parent?.requestDisallowInterceptTouchEvent(true)
        setLayers(true)
        applyProgress()
    }

    private fun release() {
        val tracker = velocityTracker
        tracker?.computeCurrentVelocity(1000)
        val velocity = (if (vertical) tracker?.yVelocity else tracker?.xVelocity) ?: 0f
        stopTracking()
        val open = when {
            velocity < -flingVelocity -> true
            velocity > flingVelocity -> false
            else -> progress > 0.5f
        }
        settle(open, velocity, animate = true)
    }

    private fun settle(open: Boolean, velocity: Float, animate: Boolean) {
        // Already on its way there: let it finish rather than start over
        if (animate && !dragging && open == isOpen && settleAnimator?.isRunning == true) return
        dragging = false
        settleAnimator?.cancel()
        if (open != isOpen) {
            isOpen = open
            listener?.onPanelTarget(open)
        }
        val target = if (open) 1f else 0f
        if (!animate || !motionEnabled || size == 0 || progress == target) {
            setProgress(target)
            setLayers(false)
            listener?.onPanelSettled(open)
            return
        }

        val distance = abs(target - progress)
        var duration = (settleDuration * distance).toLong()
        // A fast swipe finishes about as fast as the finger was going. The curve starts at
        // roughly twice its average speed, hence the 2.
        val towardsTarget = if (open) -velocity else velocity
        if (towardsTarget > 0f)
            duration = min(duration, (distance * size / towardsTarget * 1000f * 2f).toLong())

        setLayers(true)
        settleAnimator = ValueAnimator.ofFloat(progress, target).apply {
            this.duration = duration.coerceAtLeast(MIN_SETTLE_MS)
            interpolator = AnimationUtils.loadInterpolator(context, R.interpolator.standard_decelerate)
            addUpdateListener { setProgress(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    setLayers(false)
                    listener?.onPanelSettled(open)
                }
            })
            start()
        }
    }

    private fun setProgress(value: Float) {
        progress = value.coerceIn(0f, 1f)
        applyProgress()
        // The mask follows the panel's edge
        if (screenMask > 0f) invalidate()
    }

    // The screen is drawn only above the panel, dissolving across the soft edge
    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        val panel = getChildAt(1)
        if (screenMask <= 0f || child !== getChildAt(0) || panel == null || progress <= 0f)
            return super.drawChild(canvas, child, drawingTime)
        val edge = panel.top + panel.translationY
        val w = width.toFloat()

        canvas.save()
        canvas.clipRect(0f, 0f, w, edge)
        var more = super.drawChild(canvas, child, drawingTime)
        canvas.restore()

        val bottom = min(edge + screenMask, height.toFloat())
        if (bottom > edge) {
            // An offscreen layer only as big as the soft edge: cheap
            val layer = canvas.saveLayer(0f, edge, w, bottom, null)
            more = super.drawChild(canvas, child, drawingTime) || more
            canvas.translate(0f, edge)
            canvas.drawRect(0f, 0f, w, screenMask, maskPaint)
            canvas.restoreToCount(layer)
        }
        return more
    }

    private fun applyProgress() {
        val screen = getChildAt(0) ?: return
        val panel = getChildAt(1) ?: return
        val p = progress
        val length = size.toFloat()

        val shift = -screenShift * length * p
        val panelShift = length * (1f - p)
        if (vertical) {
            screen.translationY = shift
            panel.translationY = panelShift
        } else {
            screen.translationX = shift
            panel.translationX = panelShift
        }
        // The zoom keeps pace with the fade, so all of it happens while the screen can be seen
        val fade = (p * SCREEN_FADE).coerceAtMost(1f)
        screen.alpha = 1f - fade
        val scale = 1f - (1f - screenScale) * fade
        screen.scaleX = scale
        screen.scaleY = scale

        // Whatever is fully off screen leaves touch and accessibility alone
        val screenVisibility = if (p >= 1f) View.INVISIBLE else View.VISIBLE
        if (screen.visibility != screenVisibility) screen.visibility = screenVisibility
        val panelVisibility = if (p <= 0f && !dragging) View.INVISIBLE else View.VISIBLE
        if (panel.visibility != panelVisibility) panel.visibility = panelVisibility

        scrim.alpha = (255 * p).toInt()
    }

    // While moving, both screens are drawn from GPU layers: moving and fading a layer is cheap
    private fun setLayers(on: Boolean) {
        val type = if (on) View.LAYER_TYPE_HARDWARE else View.LAYER_TYPE_NONE
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.layerType != type) child.setLayerType(type, null)
        }
    }

    private fun startTracking(ev: MotionEvent) {
        downX = ev.x
        downY = ev.y
        dragging = false
        val tracker = velocityTracker ?: VelocityTracker.obtain().also { velocityTracker = it }
        tracker.clear()
        tracker.addMovement(ev)
    }

    private fun stopTracking() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private companion object {
        const val EDGE_END = 0
        const val EDGE_BOTTOM = 1

        const val DEFAULT_SCREEN_SHIFT = 0.25f

        /** The screen is gone by the time the panel is 1 / SCREEN_FADE open. */
        const val SCREEN_FADE = 1.6f
        const val FLING_DP_PER_SECOND = 400f
        const val MIN_SETTLE_MS = 120L
    }
}
