package ro.lucian.ilauncher

import android.animation.Animator
import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

/** Root layout that detects "swipe down" (Spotlight) and long press on empty space. */
class GestureFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    var swipeDownEnabled: () -> Boolean = { false }
    var onSwipeDown: () -> Unit = {}
    var onEmptyLongPress: () -> Unit = {}

    private var downX = 0f
    private var downY = 0f
    private var swallowing = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onLongPress(e: MotionEvent) {
            onEmptyLongPress()
        }
    })

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            downX = ev.x
            downY = ev.y
            swallowing = false
        }
        if (swallowing) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) swallowing = false
            return true
        }
        detector.onTouchEvent(ev)
        if (action == MotionEvent.ACTION_MOVE && ev.pointerCount == 1 && swipeDownEnabled()) {
            val dy = ev.y - downY
            val dx = ev.x - downX
            if (dy > slop * 2.5f && dy > abs(dx) * 1.6f) {
                swallowing = true
                val cancel = MotionEvent.obtain(ev)
                cancel.action = MotionEvent.ACTION_CANCEL
                detector.onTouchEvent(cancel)
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
                onSwipeDown()
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }
}

class IconHolder(v: View) : RecyclerView.ViewHolder(v) {
    val content: View = v.findViewById(R.id.content)
    val icon: ImageView = v.findViewById(R.id.icon)
    val label: TextView = v.findViewById(R.id.label)
    val badge: View = v.findViewById(R.id.badge)
    var jiggle: Animator? = null

    init {
        // iOS-style dimming while pressed
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> icon.alpha = 0.55f
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> icon.alpha = 1f
            }
            false
        }
    }
}

sealed class GridItem {
    data class Header(val title: String) : GridItem()
    data class App(val app: AppInfo) : GridItem()
}

/** Grid used by the App Library and Spotlight (headers + icons). */
class AppGridAdapter(
    private val ctx: Context,
    private val onClick: (AppInfo, View) -> Unit,
    private val onLongClick: (AppInfo, View) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    var items: List<GridItem> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    fun spanLookup(cols: Int) = object : GridLayoutManager.SpanSizeLookup() {
        override fun getSpanSize(position: Int) =
            if (items.getOrNull(position) is GridItem.Header) cols else 1
    }

    override fun getItemCount() = items.size

    override fun getItemViewType(position: Int) = if (items[position] is GridItem.Header) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(ctx)
        return if (viewType == 0) {
            HeaderHolder(inflater.inflate(R.layout.item_header, parent, false))
        } else {
            IconHolder(inflater.inflate(R.layout.item_icon, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is GridItem.Header -> (holder as HeaderHolder).title.text = item.title
            is GridItem.App -> {
                val h = holder as IconHolder
                h.icon.setImageBitmap(item.app.icon)
                h.label.text = item.app.label
                h.badge.visibility = View.GONE
                h.itemView.setOnClickListener { onClick(item.app, h.icon) }
                h.itemView.setOnLongClickListener {
                    onLongClick(item.app, h.icon)
                    true
                }
            }
        }
    }

    class HeaderHolder(v: View) : RecyclerView.ViewHolder(v) {
        val title: TextView = v as TextView
    }
}
