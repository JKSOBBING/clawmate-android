package com.clawmate.platform.gui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.IBinder
import android.text.TextUtils
import android.util.Size
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.clawmate.platform.R
import com.clawmate.platform.display.AgentDisplay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** The workflow retains its presentation while the same display moves between steps. */
internal class MikaPreviewState(var zoomed: Boolean = false, var hidden: Boolean = true)

internal class MikaDisplayCard(
    context: Context,
    private val target: String,
    val display: AgentDisplay,
    private val scope: CoroutineScope,
    private val state: MikaPreviewState,
    recordable: Boolean,
    steer: (() -> Unit)?,
    ownerToken: IBinder? = null,
    stop: () -> Unit,
) : DockedPanelWindow(context, "ClawMate 虚拟屏预览", "展开虚拟屏", recordable, ownerToken,
    showLogoWhenExpanded = false) {
    private val touchSize = style.dp(48)
    private var aspect = display.width.toFloat() / display.height
    private var framesJob: Job? = null
    private val image = object : ImageView(context) {
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (!isVisible && state.hidden) setImageDrawable(null)
        }
    }.apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = "$target · 虚拟屏实时画面"
    }
    override val panelView = FrameLayout(context).apply {
        background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = style.dp(10).toFloat()
        }
        clipToOutline = true
    }
    val status = TextView(context).apply {
        text = target
        textSize = 12f
        setTextColor(Color.WHITE)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(style.dp(3).toFloat(), 0f, style.dp(1).toFloat(), Color.BLACK)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val stopButton = action(stop)
    private val hideButton = action { expand(false) }
    private val steerButton = steer?.let(::action)
    private val zoomButton = action {
        state.zoomed = !state.zoomed
        updateControls()
        placePanel()
    }
    init {
        val labelInset = style.dp(8)
        val controlInset = style.dp(2)
        val controlGap = style.dp(2)
        val topControls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = labelInset })
            steerButton?.let {
                addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, touchSize).apply {
                    marginEnd = controlGap
                })
            }
            addView(stopButton, LinearLayout.LayoutParams(WRAP_CONTENT, touchSize))
        }
        val bottomControls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(hideButton, LinearLayout.LayoutParams(WRAP_CONTENT, touchSize))
            addView(zoomButton, LinearLayout.LayoutParams(WRAP_CONTENT, touchSize).apply { marginStart = controlGap })
        }
        panelView.addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        panelView.addView(topControls, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP).apply {
            marginStart = labelInset
            topMargin = controlInset
            marginEnd = controlInset
        })
        panelView.addView(bottomControls, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
            marginEnd = controlInset
            bottomMargin = controlInset
        })
        logo.setOnClickListener { expand(!expanded) }
        dragFrom(image)
        dragFrom(status)
        dragFrom(logo)
        updateControls()
        expand(!state.hidden, animate = false)
    }

    private fun action(click: () -> Unit) = Button(context, null, android.R.attr.borderlessButtonStyle).apply {
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isAllCaps = false
        isSingleLine = true
        includeFontPadding = false
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        minimumWidth = touchSize
        minWidth = touchSize
        minimumHeight = touchSize
        minHeight = touchSize
        stateListAnimator = null
        setOnClickListener { click() }
    }

    private fun Button.renderAction(label: String, icon: Int, description: String = label) {
        val compact = !state.zoomed
        val visibleHeight = style.dp(if (compact) 26 else 32)
        val verticalInset = touchSize - visibleHeight
        val horizontalInset = if (compact) verticalInset else 0
        val pill = GradientDrawable().apply {
            setColor(Color.argb(166, 26, 31, 42))
            cornerRadius = visibleHeight / 2f
        }
        val ripple = RippleDrawable(ColorStateList.valueOf(Color.argb(48, 255, 255, 255)), pill, null)
        // Only the drawable is inset. The button keeps its full touch and accessibility bounds.
        background = InsetDrawable(ripple, horizontalInset / 2, verticalInset / 2,
            horizontalInset - horizontalInset / 2, verticalInset - verticalInset / 2)
        val glyph = requireNotNull(context.getDrawable(icon))
        val padding = if (compact) (touchSize - glyph.intrinsicWidth) / 2 else style.dp(8)
        setPaddingRelative(padding, 0, padding, 0)
        compoundDrawablePadding = if (compact) 0 else style.dp(4)
        setCompoundDrawablesRelativeWithIntrinsicBounds(glyph, null, null, null)
        text = if (compact) "" else label
        contentDescription = description
        layoutParams = layoutParams.apply { width = if (compact) touchSize else WRAP_CONTENT }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateFrames()
    }

    override fun onDetachedFromWindow() {
        framesJob?.cancel()
        framesJob = null
        image.setImageDrawable(null)
        super.onDetachedFromWindow()
    }

    private fun updateFrames() {
        if (state.hidden) {
            framesJob?.cancel()
            framesJob = null
        } else if (isAttachedToWindow && framesJob == null) {
            framesJob = scope.launch {
                display.frames.filterNotNull().previewFrames(same = ::sameFrame).flowOn(Dispatchers.Default).collect { frame ->
                    val next = frame.width.toFloat() / frame.height
                    if (next != aspect) {
                        aspect = next
                        placePanel()
                    }
                    image.setImageBitmap(frame)
                }
            }
        }
    }

    override fun onExpansionChanged() {
        state.hidden = !expanded
        updateFrames()
    }

    private fun updateControls() {
        stopButton.renderAction("停止", R.drawable.mika_display_stop)
        hideButton.renderAction("隐藏", R.drawable.mika_display_hide, "隐藏虚拟屏")
        steerButton?.renderAction("插话", R.drawable.mika_display_steer)
        if (state.zoomed) {
            zoomButton.renderAction("缩小", R.drawable.mika_display_shrink, "缩小虚拟屏")
        } else {
            zoomButton.renderAction("放大", R.drawable.mika_display_expand, "放大虚拟屏")
        }
    }

    override fun panelSize(available: Size): Size {
        val metrics = resources.displayMetrics
        val maxWidth = if (state.zoomed) minOf(style.dp(320), (metrics.widthPixels * .76f).roundToInt())
            else minOf(style.dp(210), (metrics.widthPixels * .60f).roundToInt())
        val preferredHeight = (available.height * if (state.zoomed) .80f else .48f).roundToInt()
        // When the host rotates, allow more height so a portrait preview still has room for the buttons.
        val controlsHeight = (style.dp(160) / aspect).roundToInt()
        val maxHeight = maxOf(preferredHeight, controlsHeight).coerceIn(1, available.height)
        val width = minOf(maxWidth, available.width, (maxHeight * aspect).roundToInt()).coerceAtLeast(1)
        return Size(width, (width / aspect).roundToInt().coerceIn(1, maxHeight))
    }
}
