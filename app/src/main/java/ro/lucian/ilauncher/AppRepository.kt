package ro.lucian.ilauncher

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Process
import android.os.UserHandle
import org.json.JSONArray
import java.text.Collator
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin

data class AppInfo(
    val key: String,
    val label: String,
    val searchKey: String,
    val component: ComponentName,
    val packageName: String,
    val category: Int,
    val isSystem: Boolean,
    val icon: Bitmap,
)

private val MARKS = Regex("\\p{M}+")

/** Lowercase, no diacritics: "Știri" -> "stiri". */
fun normalize(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFD).replace(MARKS, "").lowercase(Locale.ROOT)

class AppRepository(private val ctx: Context) {
    val launcherApps: LauncherApps = ctx.getSystemService(LauncherApps::class.java)
    val user: UserHandle = Process.myUserHandle()

    fun load(iconSize: Int): List<AppInfo> {
        val density = ctx.resources.displayMetrics.densityDpi
        val collator = Collator.getInstance()
        return launcherApps.getActivityList(null, user)
            .filter { it.componentName.packageName != ctx.packageName }
            .mapNotNull { info ->
                try {
                    val label = info.label?.toString() ?: info.componentName.packageName
                    val drawable = info.getIcon(density) ?: ctx.packageManager.defaultActivityIcon
                    val ai = info.applicationInfo
                    AppInfo(
                        key = info.componentName.flattenToShortString(),
                        label = label,
                        searchKey = normalize(label),
                        component = info.componentName,
                        packageName = info.componentName.packageName,
                        category = ai.category,
                        isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                        icon = IconFactory.render(drawable, iconSize),
                    )
                } catch (e: Exception) {
                    null
                }
            }
            .sortedWith { a, b -> collator.compare(a.label, b.label) }
    }
}

/** Draws every app icon as an iOS-style "squircle". */
object IconFactory {
    private val shapes = HashMap<Int, Path>()

    private fun squircle(size: Int): Path = shapes.getOrPut(size) {
        val path = Path()
        val r = size / 2.0
        val n = 5.0
        for (i in 0 until 360) {
            val t = Math.toRadians(i.toDouble())
            val c = cos(t)
            val s = sin(t)
            val x = r + r * sign(c) * abs(c).pow(2.0 / n)
            val y = r + r * sign(s) * abs(s).pow(2.0 / n)
            if (i == 0) path.moveTo(x.toFloat(), y.toFloat()) else path.lineTo(x.toFloat(), y.toFloat())
        }
        path.close()
        path
    }

    fun render(d: Drawable, size: Int): Bitmap {
        val content = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(content)
        if (d is AdaptiveIconDrawable) {
            // Adaptive layers are 108dp with a 72dp visible area -> extend 25% on every side.
            val inset = size / 4
            val bounds = Rect(-inset, -inset, size + inset, size + inset)
            val bg = d.background
            if (bg != null) {
                bg.bounds = bounds
                bg.draw(c)
            } else {
                c.drawColor(Color.WHITE)
            }
            d.foreground?.let {
                it.bounds = bounds
                it.draw(c)
            }
        } else {
            c.drawColor(Color.WHITE)
            val pad = (size * 0.14f).toInt()
            d.setBounds(pad, pad, size - pad, size - pad)
            d.draw(c)
        }

        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val oc = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        oc.drawPath(squircle(size), paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        oc.drawBitmap(content, 0f, 0f, paint)
        content.recycle()
        return out
    }
}

/** Saves the home screen layout (pages + dock). */
class LayoutStore(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("layout", Context.MODE_PRIVATE)

    fun hasLayout() = prefs.contains("pages")

    fun loadPages(): MutableList<MutableList<String>> {
        val arr = JSONArray(prefs.getString("pages", "[]"))
        return MutableList(arr.length()) { i ->
            val page = arr.getJSONArray(i)
            MutableList(page.length()) { page.getString(it) }
        }
    }

    fun loadDock(): MutableList<String> {
        val arr = JSONArray(prefs.getString("dock", "[]"))
        return MutableList(arr.length()) { arr.getString(it) }
    }

    fun loadKnown(): MutableSet<String> = HashSet(prefs.getStringSet("known", emptySet()) ?: emptySet())

    fun save(pages: List<List<String>>, dock: List<String>, known: Set<String>) {
        val p = JSONArray()
        pages.forEach { page -> p.put(JSONArray().apply { page.forEach { put(it) } }) }
        val d = JSONArray().apply { dock.forEach { put(it) } }
        prefs.edit()
            .putString("pages", p.toString())
            .putString("dock", d.toString())
            .putStringSet("known", HashSet(known))
            .apply()
    }
}
