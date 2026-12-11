package com.jigin.tvremote.tv

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.absoluteValue

class AppCardAdapter(
    private val onOpen: (LaunchableApp) -> Unit,
    private val onContextMenu: (LaunchableApp) -> Unit,
) : RecyclerView.Adapter<AppCardAdapter.Holder>() {

    private val items = mutableListOf<LaunchableApp>()

    fun submit(list: List<LaunchableApp>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun packageAt(index: Int): String? = items.getOrNull(index)?.packageName

    fun indexOfPackage(packageName: String): Int = items.indexOfFirst { it.packageName == packageName }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val density = parent.resources.displayMetrics.density
        val cardW = (180 * density).toInt()
        val cardH = (102 * density).toInt()
        val pad = (8 * density).toInt()

        val card = FrameLayout(parent.context).apply {
            layoutParams = ViewGroup.MarginLayoutParams(cardW, cardH).also {
                it.rightMargin = (16 * density).toInt()
            }
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            foreground = highlightDrawable(density, focused = false)
            clipToPadding = false
            clipChildren = false
        }

        val image = ImageView(parent.context).apply {
            id = VIEW_BANNER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        card.addView(image)

        val fallback = LinearLayout(parent.context).apply {
            id = VIEW_FALLBACK
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val icon = ImageView(parent.context).apply {
            id = VIEW_ICON
            layoutParams = LinearLayout.LayoutParams(
                (48 * density).toInt(),
                (48 * density).toInt(),
            )
        }
        val label = TextView(parent.context).apply {
            id = VIEW_LABEL
            setTextColor(Color.WHITE)
            textSize = 12f
            maxLines = 2
            gravity = Gravity.CENTER
            setPadding(0, (6 * density).toInt(), 0, 0)
        }
        fallback.addView(icon)
        fallback.addView(label)
        card.addView(fallback)

        return Holder(card, density)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(
        private val card: FrameLayout,
        private val density: Float,
    ) : RecyclerView.ViewHolder(card) {
        private val banner: ImageView = card.findViewById(VIEW_BANNER)
        private val fallback: LinearLayout = card.findViewById(VIEW_FALLBACK)
        private val icon: ImageView = card.findViewById(VIEW_ICON)
        private val label: TextView = card.findViewById(VIEW_LABEL)
        private var app: LaunchableApp? = null

        init {
            card.setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.1f else 1f).scaleY(if (hasFocus) 1.1f else 1f)
                    .setDuration(120).start()
                v.foreground = highlightDrawable(density, focused = hasFocus)
                v.elevation = if (hasFocus) 12f * density else 0f
            }
            card.setOnClickListener { app?.let(onOpen) }
            card.setOnLongClickListener {
                app?.let(onContextMenu)
                true
            }
            card.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_UP) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_MENU,
                    KeyEvent.KEYCODE_INFO,
                    -> {
                        app?.let(onContextMenu)
                        true
                    }
                    else -> false
                }
            }
        }

        fun bind(item: LaunchableApp) {
            app = item
            if (item.banner != null) {
                banner.setImageDrawable(item.banner)
                banner.visibility = View.VISIBLE
                fallback.visibility = View.GONE
            } else {
                banner.visibility = View.GONE
                fallback.visibility = View.VISIBLE
                fallback.background = GradientDrawable().apply {
                    cornerRadius = 8 * density
                    setColor(colorFor(item.packageName))
                }
                icon.setImageDrawable(item.icon)
                label.text = item.label
            }
            card.contentDescription = item.label
            card.tag = item.packageName
        }
    }

    companion object {
        private const val VIEW_BANNER = 0x71A10001
        private const val VIEW_FALLBACK = 0x71A10002
        private const val VIEW_ICON = 0x71A10003
        private const val VIEW_LABEL = 0x71A10004

        private fun highlightDrawable(density: Float, focused: Boolean): GradientDrawable {
            return GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = 6 * density
                setStroke(
                    TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_DIP,
                        if (focused) 3f else 0f,
                        android.content.res.Resources.getSystem().displayMetrics,
                    ).toInt().coerceAtLeast(if (focused) 2 else 0),
                    Color.parseColor("#FFE082"),
                )
            }
        }

        private fun colorFor(pkg: String): Int {
            val h = pkg.hashCode().absoluteValue
            val palette = intArrayOf(
                0xFF1E3A5F.toInt(),
                0xFF2E5A3C.toInt(),
                0xFF5A2E3C.toInt(),
                0xFF3C2E5A.toInt(),
                0xFF5A4A2E.toInt(),
                0xFF2E4A5A.toInt(),
            )
            return palette[h % palette.size]
        }
    }
}
