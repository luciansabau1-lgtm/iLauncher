package ro.lucian.ilauncher

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityOptions
import android.app.SearchManager
import android.content.ClipData
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import android.provider.MediaStore
import android.util.TypedValue
import android.view.DragEvent
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

class MainActivity : Activity() {

    companion object {
        const val COLS = 4
        const val ROWS = 6
        const val PER_PAGE = COLS * ROWS
        const val DOCK_MAX = 4
        const val DOCK = -1
    }

    private data class MenuEntry(val title: String, val destructive: Boolean = false, val action: () -> Unit)

    private lateinit var repo: AppRepository
    private lateinit var store: LayoutStore
    private lateinit var usage: SharedPreferences
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var apps: Map<String, AppInfo> = emptyMap()
    private var sortedApps: List<AppInfo> = emptyList()
    private val pages = mutableListOf<MutableList<String>>()
    private val dock = mutableListOf<String>()
    private var known = mutableSetOf<String>()
    private var layoutLoaded = false

    private var editMode = false
    private var dragKey: String? = null
    private var topInset = 0
    private var bottomInset = 0
    private var rowHeight = 0
    private var lastIconLongPress = 0L
    private var edgeRunnable: Runnable? = null

    private lateinit var root: GestureFrameLayout
    private lateinit var pager: ViewPager2
    private lateinit var bottomBar: LinearLayout
    private lateinit var dots: LinearLayout
    private lateinit var dockContainer: FrameLayout
    private lateinit var dockGrid: RecyclerView
    private lateinit var editBar: FrameLayout
    private lateinit var spotlight: FrameLayout
    private lateinit var spotlightContent: LinearLayout
    private lateinit var spotlightInput: EditText
    private lateinit var spotlightTitle: TextView
    private lateinit var spotlightWeb: TextView
    private lateinit var spotlightResults: RecyclerView
    private lateinit var edgeLeft: View
    private lateinit var edgeRight: View

    private lateinit var pagerAdapter: PagerAdapter
    private lateinit var dockAdapter: IconAdapter
    private lateinit var spotlightAdapter: AppGridAdapter

    private val categoryOrder = listOf(
        "Social", "Productivitate", "Foto", "Video", "Muzică și audio",
        "Navigare", "Știri", "Jocuri", "Utilitare și altele",
    )

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupWindow()
        setContentView(R.layout.activity_main)

        repo = AppRepository(this)
        store = LayoutStore(this)
        usage = getSharedPreferences("usage", MODE_PRIVATE)

        root = findViewById(R.id.root)
        pager = findViewById(R.id.pager)
        bottomBar = findViewById(R.id.bottomBar)
        dots = findViewById(R.id.dots)
        dockContainer = findViewById(R.id.dockContainer)
        dockGrid = findViewById(R.id.dockGrid)
        editBar = findViewById(R.id.editBar)
        spotlight = findViewById(R.id.spotlight)
        spotlightContent = findViewById(R.id.spotlightContent)
        spotlightInput = findViewById(R.id.spotlightInput)
        spotlightTitle = findViewById(R.id.spotlightTitle)
        spotlightWeb = findViewById(R.id.spotlightWeb)
        spotlightResults = findViewById(R.id.spotlightResults)
        edgeLeft = findViewById(R.id.edgeLeft)
        edgeRight = findViewById(R.id.edgeRight)

        setupPager()
        setupDock()
        setupSpotlight()
        setupEditBar()
        setupGestures()
        setupDragEdges()
        setupInsets()

        repo.launcherApps.registerCallback(packageCallback, main)
        reloadApps()
    }

    override fun onPause() {
        super.onPause()
        hideKeyboard()
    }

    override fun onStop() {
        super.onStop()
        closeSpotlight(false)
        if (editMode) exitEditMode()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Home pressed while the launcher was already visible -> go to first page (like iOS).
        val alreadyHome = hasWindowFocus() &&
            (intent.flags and Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT) == 0
        if (spotlight.visibility == View.VISIBLE) {
            closeSpotlight(true)
            return
        }
        if (editMode) {
            exitEditMode()
            return
        }
        if (alreadyHome && pager.currentItem != 0) pager.currentItem = 0
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            spotlight.visibility == View.VISIBLE -> closeSpotlight(true)
            editMode -> exitEditMode()
            pager.currentItem != 0 -> pager.currentItem = 0
        }
    }

    override fun onDestroy() {
        repo.launcherApps.unregisterCallback(packageCallback)
        executor.shutdown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- setup

    private fun setupWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            topInset = b.top
            bottomInset = b.bottom
            bottomBar.setPadding(0, 0, 0, bottomInset + dp(6))
            (editBar.layoutParams as FrameLayout.LayoutParams).topMargin = topInset + dp(6)
            editBar.requestLayout()
            spotlightContent.setPadding(dp(16), topInset + dp(10), dp(16), 0)
            pagerAdapter.notifyDataSetChanged()
            insets
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val avail = root.height - topInset - dp(8) - bottomBar.height
            if (avail <= 0) return@addOnLayoutChangeListener
            val r = (avail / ROWS).coerceIn(dp(72), dp(120))
            if (r != rowHeight) {
                rowHeight = r
                main.post {
                    for (edge in listOf(edgeLeft, edgeRight)) {
                        val lp = edge.layoutParams as FrameLayout.LayoutParams
                        lp.topMargin = topInset
                        lp.bottomMargin = bottomBar.height
                        edge.layoutParams = lp
                    }
                    pagerAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun setupPager() {
        pagerAdapter = PagerAdapter()
        pager.adapter = pagerAdapter
        pager.offscreenPageLimit = 3
        (pager.getChildAt(0) as? RecyclerView)?.overScrollMode = View.OVER_SCROLL_NEVER
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                onPageChanged(position)
            }
        })
    }

    private fun setupDock() {
        dockAdapter = IconAdapter(DOCK)
        dockGrid.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        dockGrid.adapter = dockAdapter
        dockGrid.itemAnimator = null
        dockContainer.setOnDragListener { _, e -> handleContainerDrag(e, DOCK) }
    }

    private fun setupSpotlight() {
        spotlightAdapter = AppGridAdapter(
            this,
            onClick = { app, v ->
                launch(app, v)
                closeSpotlight(false)
            },
            onLongClick = { app, v -> showLibraryMenu(app, v) },
        )
        spotlightResults.layoutManager = GridLayoutManager(this, COLS).also {
            it.spanSizeLookup = spotlightAdapter.spanLookup(COLS)
        }
        spotlightResults.adapter = spotlightAdapter
        spotlightResults.itemAnimator = null

        spotlightInput.doAfterTextChanged { updateSpotlight() }
        spotlightInput.setOnEditorActionListener { _, _, _ ->
            val q = spotlightInput.text.toString().trim()
            val first = if (q.isEmpty()) null else search(q).firstOrNull()
            when {
                first != null -> launch(first, spotlightInput)
                q.isNotEmpty() -> webSearch(q)
            }
            closeSpotlight(false)
            true
        }
        findViewById<View>(R.id.spotlightCancel).setOnClickListener { closeSpotlight(true) }
        spotlight.setOnClickListener { closeSpotlight(true) }
        spotlightWeb.setOnClickListener {
            webSearch(spotlightInput.text.toString().trim())
            closeSpotlight(false)
        }
    }

    private fun setupEditBar() {
        findViewById<View>(R.id.doneBtn).setOnClickListener { exitEditMode() }
        findViewById<View>(R.id.wallpaperBtn).setOnClickListener {
            try {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SET_WALLPAPER), "Alege fundalul"))
            } catch (e: Exception) {
                toast("Nu am găsit o aplicație pentru fundal")
            }
        }
    }

    private fun setupGestures() {
        root.swipeDownEnabled = {
            !editMode && dragKey == null &&
                spotlight.visibility != View.VISIBLE &&
                pager.currentItem < pagerAdapter.homeCount()
        }
        root.onSwipeDown = { openSpotlight() }
        root.onEmptyLongPress = {
            main.postDelayed({
                val iconWasPressed = SystemClock.uptimeMillis() - lastIconLongPress < 700
                if (!iconWasPressed && !editMode &&
                    spotlight.visibility != View.VISIBLE &&
                    pager.currentItem < pagerAdapter.homeCount()
                ) enterEditMode()
            }, 150)
        }
        root.setOnDragListener { _, e ->
            if (e.action == DragEvent.ACTION_DRAG_ENDED) {
                cancelEdge()
                if (dragKey != null) {
                    dragKey = null
                    main.post { refresh() }
                }
            }
            true
        }
    }

    /** Invisible strips at the screen edges: hold an icon there to move to the next page. */
    private fun setupDragEdges() {
        for ((edge, dir) in listOf(edgeLeft to -1, edgeRight to 1)) {
            edge.setOnDragListener { _, e ->
                when (e.action) {
                    DragEvent.ACTION_DRAG_ENTERED -> scheduleEdge(dir)
                    DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> cancelEdge()
                    DragEvent.ACTION_DROP -> {
                        cancelEdge()
                        return@setOnDragListener false
                    }
                }
                true
            }
        }
    }

    private fun scheduleEdge(dir: Int) {
        cancelEdge()
        val r = object : Runnable {
            override fun run() {
                val target = pager.currentItem + dir
                if (target in 0 until pagerAdapter.homeCount()) pager.currentItem = target
                main.postDelayed(this, 900)
            }
        }
        edgeRunnable = r
        main.postDelayed(r, 550)
    }

    private fun cancelEdge() {
        edgeRunnable?.let { main.removeCallbacks(it) }
        edgeRunnable = null
    }

    // ---------------------------------------------------------------- apps & layout

    private val packageCallback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String?, user: UserHandle?) = reloadApps()
        override fun onPackageAdded(packageName: String?, user: UserHandle?) = reloadApps()
        override fun onPackageChanged(packageName: String?, user: UserHandle?) = reloadApps()
        override fun onPackagesAvailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) = reloadApps()
        override fun onPackagesUnavailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) = reloadApps()
    }

    private val reloadTask = Runnable {
        val size = dp(58)
        executor.execute {
            val list = try {
                repo.load(size)
            } catch (e: Exception) {
                null
            }
            if (list != null) main.post { onAppsLoaded(list) }
        }
    }

    private fun reloadApps() {
        main.removeCallbacks(reloadTask)
        main.postDelayed(reloadTask, if (apps.isEmpty()) 0L else 400L)
    }

    private fun onAppsLoaded(list: List<AppInfo>) {
        sortedApps = list
        apps = list.associateBy { it.key }

        if (!layoutLoaded) {
            layoutLoaded = true
            if (store.hasLayout()) {
                pages.clear()
                pages.addAll(store.loadPages())
                dock.clear()
                dock.addAll(store.loadDock())
                known = store.loadKnown()
            } else {
                buildDefaultLayout(list)
            }
        }

        // drop uninstalled apps
        pages.forEach { page -> page.retainAll { it in apps } }
        dock.retainAll { it in apps }
        if (!editMode) pages.removeAll { it.isEmpty() }
        if (pages.isEmpty()) pages.add(mutableListOf())

        // newly installed apps go to the last page, like on iPhone
        val placed = HashSet<String>().apply {
            pages.forEach { addAll(it) }
            addAll(dock)
        }
        list.forEach { if (it.key !in known && it.key !in placed) placeOnHome(it.key) }
        known = apps.keys.toMutableSet()

        save()
        if (dragKey == null) refresh()
        if (spotlight.visibility == View.VISIBLE) updateSpotlight()
    }

    private fun buildDefaultLayout(list: List<AppInfo>) {
        val intents = listOf(
            Intent(Intent.ACTION_DIAL),
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")),
            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com")),
            Intent(MediaStore.ACTION_IMAGE_CAPTURE),
        )
        dock.clear()
        for (intent in intents) {
            val pkg = try {
                packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
            } catch (e: Exception) {
                null
            } ?: continue
            val app = list.firstOrNull { it.packageName == pkg && it.key !in dock } ?: continue
            if (dock.size < DOCK_MAX) dock.add(app.key)
        }
        pages.clear()
        list.map { it.key }.filter { it !in dock }.chunked(PER_PAGE).forEach { pages.add(it.toMutableList()) }
        known = list.map { it.key }.toMutableSet()
    }

    private fun placeOnHome(key: String) {
        val last = pages.lastOrNull()
        if (last != null && last.size < PER_PAGE) last.add(key) else pages.add(mutableListOf(key))
    }

    private fun isOnHome(key: String) = key in dock || pages.any { key in it }

    private fun addToHome(app: AppInfo) {
        if (isOnHome(app.key)) return
        placeOnHome(app.key)
        save()
        refresh()
        toast("Adăugată pe ecranul principal")
    }

    private fun removeFromHome(key: String) {
        dock.remove(key)
        pages.forEach { it.remove(key) }
        if (!editMode) {
            pages.removeAll { it.isEmpty() }
            if (pages.isEmpty()) pages.add(mutableListOf())
        }
        save()
        refresh()
    }

    private fun listFor(container: Int): MutableList<String> {
        if (container == DOCK) return dock
        while (container >= pages.size) pages.add(mutableListOf())
        return pages[container]
    }

    private fun capacity(container: Int) = if (container == DOCK) DOCK_MAX else PER_PAGE

    private fun containerOf(key: String): Int? {
        if (key in dock) return DOCK
        val i = pages.indexOfFirst { key in it }
        return if (i >= 0) i else null
    }

    /** Moves an icon to [target] at [index]; if the target is full, the two icons swap. */
    private fun moveApp(key: String, target: Int, index: Int) {
        val srcId = containerOf(key) ?: return
        val src = listFor(srcId)
        val tgt = listFor(target)
        val old = src.indexOf(key)
        when {
            src === tgt -> {
                src.removeAt(old)
                src.add(index.coerceIn(0, src.size), key)
            }
            tgt.size >= capacity(target) -> {
                val i = index.coerceIn(0, tgt.size - 1)
                val displaced = tgt[i]
                tgt[i] = key
                src[old] = displaced
            }
            else -> {
                src.removeAt(old)
                tgt.add(index.coerceIn(0, tgt.size), key)
            }
        }
        save()
        refresh()
    }

    private fun save() = store.save(pages, dock, known)

    private fun refresh() {
        pagerAdapter.notifyDataSetChanged()
        dockAdapter.notifyDataSetChanged()
        updateDots()
    }

    // ---------------------------------------------------------------- edit mode (jiggle)

    private fun enterEditMode() {
        if (editMode) return
        closeSpotlight(false)
        editMode = true
        root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        editBar.visibility = View.VISIBLE
        editBar.alpha = 0f
        editBar.animate().alpha(1f).setDuration(200).start()
        refresh()
    }

    private fun exitEditMode() {
        if (!editMode) return
        val cur = pager.currentItem
        val wasOnHome = cur < pagerAdapter.homeCount()
        editMode = false
        pages.removeAll { it.isEmpty() }
        if (pages.isEmpty()) pages.add(mutableListOf())
        editBar.visibility = View.GONE
        save()
        refresh()
        if (wasOnHome) pager.setCurrentItem(cur.coerceAtMost(pages.size - 1), false)
    }

    private fun startJiggle(h: IconHolder) {
        if (h.jiggle != null) return
        val a = ObjectAnimator.ofFloat(h.content, View.ROTATION, -2.2f, 2.2f)
        a.duration = 120L + Random.nextLong(40)
        a.repeatCount = ValueAnimator.INFINITE
        a.repeatMode = ValueAnimator.REVERSE
        a.startDelay = Random.nextLong(120)
        a.start()
        h.jiggle = a
    }

    private fun stopJiggle(h: IconHolder) {
        h.jiggle?.cancel()
        h.jiggle = null
        h.content.rotation = 0f
    }

    private fun startDrag(h: IconHolder, key: String) {
        dragKey = key
        h.itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val ok = h.itemView.startDragAndDrop(
            ClipData.newPlainText("app", key),
            View.DragShadowBuilder(h.icon),
            null,
            0,
        )
        if (ok) h.itemView.alpha = 0.3f else dragKey = null
    }

    private fun keyFrom(e: DragEvent): String? =
        e.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString() ?: dragKey

    private fun handleContainerDrag(e: DragEvent, container: Int): Boolean {
        if (e.action == DragEvent.ACTION_DROP) {
            keyFrom(e)?.let { moveApp(it, container, Int.MAX_VALUE) }
        }
        return true
    }

    // ---------------------------------------------------------------- pages / dots

    private fun onPageChanged(position: Int) {
        updateDots()
        val library = position >= pagerAdapter.homeCount()
        if (!library) {
            hideKeyboard()
            bottomBar.visibility = View.VISIBLE
        }
        bottomBar.animate()
            .alpha(if (library) 0f else 1f)
            .translationY(if (library) dp(40).toFloat() else 0f)
            .setDuration(200)
            .withEndAction {
                if (pager.currentItem >= pagerAdapter.homeCount()) bottomBar.visibility = View.INVISIBLE
            }
            .start()
    }

    private fun updateDots() {
        val n = pagerAdapter.homeCount()
        val cur = pager.currentItem
        dots.removeAllViews()
        if (n <= 1) return
        for (i in 0 until n) {
            val dot = View(this)
            dot.setBackgroundResource(R.drawable.dot)
            dot.alpha = if (i == cur) 1f else 0.35f
            dots.addView(dot, LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            })
        }
    }

    // ---------------------------------------------------------------- spotlight

    private fun openSpotlight() {
        spotlightInput.setText("")
        updateSpotlight()
        spotlight.animate().cancel()
        spotlight.alpha = 0f
        spotlight.visibility = View.VISIBLE
        spotlightContent.translationY = -dp(40).toFloat()
        spotlight.animate().alpha(1f).setDuration(180).start()
        spotlightContent.animate().translationY(0f).setDuration(240)
            .setInterpolator(DecelerateInterpolator()).start()
        spotlightInput.requestFocus()
        main.postDelayed({
            getSystemService(InputMethodManager::class.java)
                .showSoftInput(spotlightInput, InputMethodManager.SHOW_IMPLICIT)
        }, 120)
    }

    private fun closeSpotlight(animate: Boolean) {
        if (spotlight.visibility != View.VISIBLE) return
        hideKeyboard()
        spotlightInput.clearFocus()
        if (animate) {
            spotlight.animate().alpha(0f).setDuration(150)
                .withEndAction { spotlight.visibility = View.GONE }.start()
        } else {
            spotlight.animate().cancel()
            spotlight.visibility = View.GONE
        }
    }

    private fun updateSpotlight() {
        val q = spotlightInput.text.toString().trim()
        if (q.isEmpty()) {
            spotlightTitle.text = "SUGESTII"
            spotlightAdapter.items = suggestions(8).map { GridItem.App(it) }
            spotlightWeb.visibility = View.GONE
        } else {
            val results = search(q)
            spotlightTitle.text = if (results.isEmpty()) "NICIO APLICAȚIE GĂSITĂ" else "APLICAȚII"
            spotlightAdapter.items = results.take(16).map { GridItem.App(it) }
            spotlightWeb.text = "Caută „$q” pe web"
            spotlightWeb.visibility = View.VISIBLE
        }
    }

    private fun suggestions(count: Int): List<AppInfo> {
        val used = sortedApps.filter { usage.getInt(it.key, 0) > 0 }
            .sortedByDescending { usage.getInt(it.key, 0) }
        return (used + sortedApps).distinct().take(count)
    }

    private fun search(q: String): List<AppInfo> {
        val n = normalize(q)
        return sortedApps.filter { it.searchKey.contains(n) }
            .sortedBy { if (it.searchKey.startsWith(n)) 0 else 1 }
    }

    private fun webSearch(q: String) {
        if (q.isEmpty()) return
        try {
            startActivity(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, q))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))))
            } catch (ignored: Exception) {
                toast("Nu am găsit un browser")
            }
        }
    }

    // ---------------------------------------------------------------- app library

    private fun categoryOf(a: AppInfo) = when (a.category) {
        ApplicationInfo.CATEGORY_SOCIAL -> "Social"
        ApplicationInfo.CATEGORY_PRODUCTIVITY -> "Productivitate"
        ApplicationInfo.CATEGORY_IMAGE -> "Foto"
        ApplicationInfo.CATEGORY_VIDEO -> "Video"
        ApplicationInfo.CATEGORY_AUDIO -> "Muzică și audio"
        ApplicationInfo.CATEGORY_MAPS -> "Navigare"
        ApplicationInfo.CATEGORY_NEWS -> "Știri"
        ApplicationInfo.CATEGORY_GAME -> "Jocuri"
        else -> "Utilitare și altele"
    }

    private fun libraryItems(query: String): List<GridItem> {
        val q = query.trim()
        if (q.isNotEmpty()) return search(q).map { GridItem.App(it) }
        val out = mutableListOf<GridItem>()
        val recent = sortedApps.filter { usage.getInt(it.key, 0) > 0 }
            .sortedByDescending { usage.getInt(it.key, 0) }
            .take(COLS)
        if (recent.isNotEmpty()) {
            out.add(GridItem.Header("Sugestii"))
            recent.forEach { out.add(GridItem.App(it)) }
        }
        val groups = sortedApps.groupBy { categoryOf(it) }
        for (c in categoryOrder) {
            val g = groups[c] ?: continue
            out.add(GridItem.Header(c))
            g.forEach { out.add(GridItem.App(it)) }
        }
        return out
    }

    // ---------------------------------------------------------------- actions

    private fun launch(app: AppInfo, v: View) {
        usage.edit().putInt(app.key, usage.getInt(app.key, 0) + 1).apply()
        try {
            val r = Rect()
            v.getGlobalVisibleRect(r)
            val opts = ActivityOptions.makeClipRevealAnimation(v, 0, 0, v.width, v.height).toBundle()
            repo.launcherApps.startMainActivity(app.component, repo.user, r, opts)
        } catch (e: Exception) {
            toast("Nu pot deschide ${app.label}")
        }
    }

    private fun openAppInfo(app: AppInfo) {
        try {
            repo.launcherApps.startAppDetailsActivity(app.component, repo.user, null, null)
        } catch (e: Exception) {
            toast("Nu pot deschide informațiile")
        }
    }

    private fun uninstall(app: AppInfo) {
        try {
            startActivity(Intent(Intent.ACTION_DELETE, Uri.fromParts("package", app.packageName, null)))
        } catch (e: Exception) {
            toast("Nu pot dezinstala ${app.label}")
        }
    }

    private fun showHomeMenu(app: AppInfo, anchor: View) {
        val entries = mutableListOf(
            MenuEntry("Editează ecranul principal") { enterEditMode() },
            MenuEntry("Informații aplicație") { openAppInfo(app) },
            MenuEntry("Elimină de pe ecran") { removeFromHome(app.key) },
        )
        if (!app.isSystem) entries.add(MenuEntry("Dezinstalează", destructive = true) { uninstall(app) })
        showMenu(anchor, entries)
    }

    private fun showLibraryMenu(app: AppInfo, anchor: View) {
        val entries = mutableListOf<MenuEntry>()
        if (!isOnHome(app.key)) entries.add(MenuEntry("Adaugă pe ecranul principal") { addToHome(app) })
        entries.add(MenuEntry("Informații aplicație") { openAppInfo(app) })
        if (!app.isSystem) entries.add(MenuEntry("Dezinstalează", destructive = true) { uninstall(app) })
        showMenu(anchor, entries)
    }

    /** iOS-like context menu. */
    private fun showMenu(anchor: View, entries: List<MenuEntry>) {
        anchor.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        val popup = PopupWindow(box, dp(250), ViewGroup.LayoutParams.WRAP_CONTENT, true)
        val ripple = TypedValue().also {
            theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
        }.resourceId
        entries.forEachIndexed { i, entry ->
            if (i > 0) {
                val divider = View(this)
                divider.setBackgroundColor(0x26000000)
                box.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, max(1, dp(1) / 2)))
            }
            val row = TextView(this)
            row.text = entry.title
            row.textSize = 16f
            row.setTextColor(if (entry.destructive) 0xFFFF3B30.toInt() else 0xFF000000.toInt())
            row.setPadding(dp(16), dp(13), dp(16), dp(13))
            row.setBackgroundResource(ripple)
            row.setOnClickListener {
                popup.dismiss()
                entry.action()
            }
            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        popup.setBackgroundDrawable(getDrawable(R.drawable.menu_bg))
        popup.elevation = dp(16).toFloat()
        popup.animationStyle = android.R.style.Animation_Dialog
        box.clipToOutline = true
        popup.showAsDropDown(anchor, 0, dp(6))
    }

    // ---------------------------------------------------------------- utils

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun dockCellWidth() = (resources.displayMetrics.widthPixels - dp(12) * 2 - dp(8) * 2) / DOCK_MAX

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(root.windowToken, 0)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- adapters

    /** Icons of one home page, or of the dock (container == DOCK). */
    private inner class IconAdapter(var container: Int) : RecyclerView.Adapter<IconHolder>() {

        private fun items(): List<String> =
            if (container == DOCK) dock else pages.getOrNull(container) ?: emptyList()

        override fun getItemCount() = items().size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): IconHolder {
            val v = layoutInflater.inflate(R.layout.item_icon, parent, false)
            val h = IconHolder(v)
            v.setOnDragListener { _, e ->
                if (e.action == DragEvent.ACTION_DROP) {
                    val key = keyFrom(e)
                    val pos = h.bindingAdapterPosition
                    if (key != null && pos != RecyclerView.NO_POSITION) moveApp(key, container, pos)
                }
                true
            }
            return h
        }

        override fun onBindViewHolder(h: IconHolder, position: Int) {
            val key = items()[position]
            val app = apps[key]
            val lp = h.itemView.layoutParams
            if (container == DOCK) {
                lp.width = dockCellWidth()
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            } else {
                lp.height = if (rowHeight > 0) rowHeight else dp(96)
            }
            h.itemView.layoutParams = lp

            h.icon.setImageBitmap(app?.icon)
            h.label.text = app?.label ?: ""
            h.label.visibility = if (container == DOCK) View.GONE else View.VISIBLE
            h.badge.visibility = if (editMode) View.VISIBLE else View.GONE
            h.itemView.alpha = if (key == dragKey) 0.3f else 1f
            if (editMode) startJiggle(h) else stopJiggle(h)

            h.itemView.setOnClickListener {
                if (!editMode && app != null) launch(app, h.icon)
            }
            h.itemView.setOnLongClickListener {
                lastIconLongPress = SystemClock.uptimeMillis()
                if (editMode) startDrag(h, key) else if (app != null) showHomeMenu(app, h.icon)
                true
            }
            h.badge.setOnClickListener { removeFromHome(key) }
        }

        override fun onViewRecycled(holder: IconHolder) = stopJiggle(holder)
    }

    private inner class PageHolder(val rv: RecyclerView, val adapter: IconAdapter) : RecyclerView.ViewHolder(rv)

    private inner class LibraryHolder(v: View) : RecyclerView.ViewHolder(v) {
        val search: EditText = v.findViewById(R.id.librarySearch)
        val list: RecyclerView = v.findViewById(R.id.libraryList)
        val adapter = AppGridAdapter(
            this@MainActivity,
            onClick = { app, view -> launch(app, view) },
            onLongClick = { app, view -> showLibraryMenu(app, view) },
        )

        init {
            list.layoutManager = GridLayoutManager(v.context, COLS).also {
                it.spanSizeLookup = adapter.spanLookup(COLS)
            }
            list.adapter = adapter
            list.itemAnimator = null
            search.doAfterTextChanged { adapter.items = libraryItems(it?.toString().orEmpty()) }
            search.setOnEditorActionListener { _, _, _ ->
                hideKeyboard()
                true
            }
        }

        fun bind() {
            itemView.setPadding(dp(16), topInset + dp(10), dp(16), 0)
            list.setPadding(0, dp(4), 0, bottomInset + dp(16))
            adapter.items = libraryItems(search.text.toString())
        }
    }

    /** Home pages, plus the App Library as the last page (and an empty page while editing). */
    private inner class PagerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        fun homeCount() = pages.size + if (editMode) 1 else 0

        override fun getItemCount() = homeCount() + 1

        override fun getItemViewType(position: Int) = if (position < homeCount()) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == 1) {
                return LibraryHolder(layoutInflater.inflate(R.layout.page_library, parent, false))
            }
            val rv = RecyclerView(parent.context)
            rv.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            rv.layoutManager = object : GridLayoutManager(parent.context, COLS) {
                override fun canScrollVertically() = false
            }
            rv.itemAnimator = null
            rv.overScrollMode = View.OVER_SCROLL_NEVER
            rv.clipToPadding = false
            val adapter = IconAdapter(0)
            rv.adapter = adapter
            val holder = PageHolder(rv, adapter)
            rv.setOnDragListener { _, e -> handleContainerDrag(e, holder.adapter.container) }
            return holder
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is PageHolder -> {
                    holder.rv.setPadding(dp(4), topInset + dp(8), dp(4), bottomBar.height)
                    holder.adapter.container = position
                    holder.adapter.notifyDataSetChanged()
                }
                is LibraryHolder -> holder.bind()
            }
        }
    }
}
