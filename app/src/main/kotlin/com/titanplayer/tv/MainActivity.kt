package com.titanplayer.tv

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.titanplayer.R
import com.titanplayer.core.CatalogService
import com.titanplayer.core.Channel
import com.titanplayer.core.CloudSyncClient
import com.titanplayer.core.EpisodeItem
import com.titanplayer.core.Library
import com.titanplayer.core.SeriesItem
import com.titanplayer.core.SourceAccount
import com.titanplayer.core.SourceKind
import com.titanplayer.core.StalkerClient
import com.titanplayer.core.VodItem
import com.titanplayer.core.XtreamClient
import com.titanplayer.data.TitanDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var db: TitanDatabase
    private var library: Library = Library().apply { ready() }
    private var sourceMap: Map<String, SourceAccount> = emptyMap()
    private var favoriteSet: HashSet<String> = HashSet()

    private lateinit var rootFrame: FrameLayout
    private lateinit var guideOverlay: ViewGroup
    private lateinit var navRail: View
    private lateinit var railBackdrop: View
    private lateinit var railWelcomeSub: TextView
    private lateinit var browserPane: View
    private lateinit var groupsPane: View
    private lateinit var groupsDivider: View
    private lateinit var groupsHeader: TextView
    private lateinit var searchInput: EditText
    private lateinit var status: TextView
    private lateinit var previewSlot: View
    private lateinit var previewPlaceholder: View
    private lateinit var playerContainer: FrameLayout
    private lateinit var infoTitle: TextView
    private lateinit var infoProgram: TextView
    private lateinit var infoHint: TextView
    private lateinit var osdBanner: View
    private lateinit var osdTitle: TextView
    private lateinit var osdSubtitle: TextView
    private lateinit var groupsList: ListView
    private lateinit var itemsList: ListView
    private lateinit var playerView: PlayerView
    private lateinit var liveBtn: Button
    private lateinit var moviesBtn: Button
    private lateinit var seriesBtn: Button
    private lateinit var settingsBtn: Button
    private lateinit var refreshBtn: Button
    private lateinit var addBtn: Button

    private lateinit var settingsController: SettingsOverlayController
    private lateinit var groupAdapter: GroupAdapter
    private lateinit var itemAdapter: ItemAdapter

    private var engine: PlayerEngine? = null
    private var engineBufferMs = -1
    private var engineHwDecode: Boolean? = null

    private var channelGroups = listOf<TitanDatabase.GroupCount>()
    private var movieGroups = listOf<TitanDatabase.GroupCount>()
    private var seriesGroups = listOf<TitanDatabase.GroupCount>()

    private var activeGroups = listOf<TitanDatabase.GroupCount>()
    private var selectedGroupName: String = TitanDatabase.GROUP_ALL
    private var searchQuery: String = ""
    private val channels = ArrayList<Channel>()
    private val movies = ArrayList<VodItem>()
    private val series = ArrayList<SeriesItem>()
    private var episodes = listOf<Pair<Int, EpisodeItem>>()
    private var openSeries: SeriesItem? = null

    private var browse = Browse.Live
    private var stage = Stage.Rail
    private var playerControlsActive = false

    private var playToken = 0
    private var playingKey: String? = null
    private var playingTitle: String = ""
    private var playingSubtitle: String = ""
    private var lastSelectedIndex = 0
    private val stalkers = HashMap<String, StalkerClient>()
    private val epgCache = EpgCache()
    private val groupItemCache = LruCache<String, QueryResult>(12)
    private var reloadJob: Job? = null
    private var queryJob: Job? = null
    private var pageJob: Job? = null
    private var playJob: Job? = null
    private var cloudSseJob: Job? = null
    private var cloudSyncJob: Job? = null
    private var cloudConfig = CloudSyncClient.CloudConfig(TitanDatabase.DEFAULT_CLOUD_URL, "", 0L)
    private var hasMoreItems = false
    private var loadingNextPage = false

    private val hideOsdRunnable = Runnable {
        osdBanner.visibility = View.GONE
    }

    private var uiInitialized = false
    private var setupLaunched = false

    private val addSourceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        setupLaunched = false
        if (result.resultCode == RESULT_OK) {
            if (!uiInitialized) initUi()
            reload(force = false)
        } else if (!uiInitialized || library.sourceList().isEmpty()) {
            finish()
        } else {
            ensureValidFocus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = TitanDatabase.get(this)
        val legacyDir = File(filesDir, "TitanPlayer")
        // Open/migrate SQLite off the main thread so large DB upgrades never stall the UI thread.
        scope.launch {
            val hasSources = withContext(Dispatchers.IO) {
                db.migrateLegacyJsonIfNeeded(legacyDir)
                db.hasSources()
            }
            if (isFinishing || isDestroyed) return@launch
            if (!hasSources) {
                setupLaunched = true
                val intent = Intent(this@MainActivity, SourceActivity::class.java)
                    .putExtra(SourceActivity.EXTRA_REQUIRED, true)
                addSourceLauncher.launch(intent)
                return@launch
            }
            initUi()
            reload(force = false)
        }
    }

    private fun initUi() {
        if (uiInitialized) return
        uiInitialized = true
        setContentView(R.layout.activity_main)

        rootFrame = findViewById(R.id.rootFrame)
        guideOverlay = findViewById(R.id.guideOverlay)
        navRail = findViewById(R.id.navRail)
        railBackdrop = findViewById(R.id.railBackdrop)
        railWelcomeSub = findViewById(R.id.railWelcomeSub)
        browserPane = findViewById(R.id.browserPane)
        groupsPane = findViewById(R.id.groupsPane)
        groupsDivider = findViewById(R.id.groupsDivider)
        groupsHeader = findViewById(R.id.groupsHeader)
        searchInput = findViewById(R.id.searchInput)
        status = findViewById(R.id.status)
        previewSlot = findViewById(R.id.previewSlot)
        previewPlaceholder = findViewById(R.id.previewPlaceholder)
        playerContainer = findViewById(R.id.playerContainer)
        infoTitle = findViewById(R.id.infoTitle)
        infoProgram = findViewById(R.id.infoProgram)
        infoHint = findViewById(R.id.infoHint)
        osdBanner = findViewById(R.id.osdBanner)
        osdTitle = findViewById(R.id.osdTitle)
        osdSubtitle = findViewById(R.id.osdSubtitle)
        groupsList = findViewById(R.id.groups)
        itemsList = findViewById(R.id.channels)
        playerView = findViewById(R.id.player)
        liveBtn = findViewById(R.id.live)
        moviesBtn = findViewById(R.id.movies)
        seriesBtn = findViewById(R.id.series)
        settingsBtn = findViewById(R.id.settings)
        refreshBtn = findViewById(R.id.refresh)
        addBtn = findViewById(R.id.add)

        settingsController = SettingsOverlayController(
            root = rootFrame,
            guideOverlay = guideOverlay,
            returnFocusView = settingsBtn,
            libraryProvider = { library },
            cloudConfigProvider = { cloudConfig },
            onSettingsChanged = { rebuildEngine ->
                saveSettingsAsync()
                if (rebuildEngine) ensureEngine(library.networkCachingMs, library.hardwareDecoding)
            },
            onCloudLinkRequested = { apiUrl, email -> linkAndSyncCloud(apiUrl, email) },
            onAddPlaylist = { addSourceLauncher.launch(Intent(this, SourceActivity::class.java)) },
            onSignOut = { signOutAndRelogin() }
        )

        previewSlot.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (stage == Stage.Browse) syncPlayerBounds()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val next = s?.toString()?.trim().orEmpty()
                if (next != searchQuery) {
                    searchQuery = next
                    loadItemsFromDb(debounceMs = 80L, error = null)
                }
            }
        })
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                if (itemAdapter.count > 0 && itemsList.isFocusable) {
                    itemsList.requestFocus()
                }
                true
            } else {
                false
            }
        }

        groupAdapter = GroupAdapter(this) { activeGroups }
        groupsList.adapter = groupAdapter
        groupsList.itemsCanFocus = false
        groupsList.setOnItemClickListener { _, _, position, _ ->
            selectGroup(position, focusFirstItem = true)
        }
        groupsList.setOnItemSelectedListener(object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position in activeGroups.indices) {
                    selectGroup(position, focusFirstItem = false)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        })

        itemAdapter = ItemAdapter(
            context = this,
            browseProvider = { browse },
            channelsProvider = { channels },
            moviesProvider = { movies },
            seriesProvider = { series },
            episodesProvider = { episodes },
            isFavorite = { key -> key != null && key in favoriteSet }
        )
        itemsList.adapter = itemAdapter
        itemsList.itemsCanFocus = false
        itemsList.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && stage == Stage.Browse && itemAdapter.count > 0) {
                val pos = if (itemsList.selectedItemPosition in 0 until itemAdapter.count) {
                    itemsList.selectedItemPosition
                } else {
                    lastSelectedIndex.coerceIn(0, itemAdapter.count - 1).also { itemsList.setSelection(it) }
                }
                lastSelectedIndex = pos
                if (browse == Browse.Live) {
                    schedulePreviewPlay(pos)
                } else {
                    updatePreviewInfoForSelection(pos)
                }
            }
        }
        itemsList.setOnItemClickListener { _, _, position, _ ->
            lastSelectedIndex = position
            onItemClicked(position)
        }
        itemsList.setOnItemLongClickListener { _, _, position, _ ->
            if (browse == Browse.Live) {
                val ch = channels.getOrNull(position)
                if (ch != null) {
                    toggleFavoriteChannel(ch)
                    return@setOnItemLongClickListener true
                }
            }
            false
        }
        itemsList.setOnItemSelectedListener(object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position >= 0) {
                    lastSelectedIndex = position
                    if (hasMoreItems && !loadingNextPage && position >= itemAdapter.count - 30) {
                        loadNextPageFromDb()
                    }
                    if (browse == Browse.Live && stage == Stage.Browse && itemsList.hasFocus()) {
                        schedulePreviewPlay(position)
                    } else {
                        updatePreviewInfoForSelection(position)
                    }
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        })
        itemsList.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) = Unit
            override fun onScroll(view: AbsListView?, firstVisible: Int, visibleCount: Int, totalCount: Int) {
                if (hasMoreItems && !loadingNextPage && totalCount > 0 && firstVisible + visibleCount >= totalCount - 25) {
                    loadNextPageFromDb()
                }
            }
        })

        liveBtn.setOnClickListener { openSection(Browse.Live) }
        moviesBtn.setOnClickListener { openSection(Browse.Movies) }
        seriesBtn.setOnClickListener { openSection(Browse.Series) }
        settingsBtn.setOnClickListener { settingsController.open() }
        refreshBtn.setOnClickListener { reload(force = true) }
        addBtn.setOnClickListener {
            addSourceLauncher.launch(Intent(this, SourceActivity::class.java))
        }

        playerView.useController = true
        playerView.controllerAutoShow = false
        playerView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                if (visibility != View.VISIBLE && playerControlsActive) {
                    exitPlayerControls()
                }
            }
        )

        setStage(Stage.Rail)
        liveBtn.requestFocus()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!handleBackAction()) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        if (!uiInitialized) return
        playerView.player = engine?.player
        playerView.onResume()
        ensureValidFocus()
        if (cloudConfig.isLinked) startCloudPushListener()
    }

    override fun onStop() {
        if (uiInitialized) {
            itemsList.removeCallbacks(pending)
            osdBanner.removeCallbacks(hideOsdRunnable)
            playJob?.cancel()
            cloudSseJob?.cancel()
            if (playerControlsActive) exitPlayerControls()
            engine?.pause()
            playerView.onPause()
            playerView.player = null
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (uiInitialized) {
            itemsList.removeCallbacks(pending)
            osdBanner.removeCallbacks(hideOsdRunnable)
        }
        scope.cancel()
        engine?.release()
        engine = null
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!uiInitialized) return super.dispatchKeyEvent(event)
        if (settingsController.isVisible) {
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                settingsController.close()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        val typingInSearch = currentFocus === searchInput

        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_SLASH -> {
                    if (stage == Stage.Browse && !playerControlsActive && !typingInSearch && browse != Browse.Episodes) {
                        searchInput.requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (typingInSearch) return super.dispatchKeyEvent(event)
                    if (playerControlsActive) {
                        val next = currentFocus?.focusSearch(View.FOCUS_RIGHT)
                        if (next == null || !isDescendantOf(next, playerView)) return true
                    } else if (stage == Stage.Rail) {
                        when (currentFocus) {
                            liveBtn -> { openSection(Browse.Live); return true }
                            moviesBtn -> { openSection(Browse.Movies); return true }
                            seriesBtn -> { openSection(Browse.Series); return true }
                        }
                    } else if (stage == Stage.Browse && currentFocus === groupsList) {
                        if (itemAdapter.count > 0 && itemsList.isFocusable) {
                            lastSelectedIndex = 0
                            itemsList.setSelection(0)
                            itemsList.requestFocus()
                            if (browse == Browse.Live) schedulePreviewPlay(0) else updatePreviewInfoForSelection(0)
                        }
                        return true
                    } else if (stage == Stage.Browse && currentFocus === itemsList && playingKey != null) {
                        setStage(Stage.Fullscreen)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (typingInSearch) return super.dispatchKeyEvent(event)
                    if (playerControlsActive) {
                        val next = currentFocus?.focusSearch(View.FOCUS_LEFT)
                        if (next == null || !isDescendantOf(next, playerView)) {
                            exitPlayerControls()
                            return true
                        }
                    } else if (stage == Stage.Fullscreen) {
                        setStage(Stage.Browse)
                        return true
                    } else if (stage == Stage.Browse) {
                        if (currentFocus === groupsList || (browse == Browse.Episodes && currentFocus === itemsList)) {
                            setStage(Stage.Rail)
                            return true
                        }
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (playerControlsActive) {
                        val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) View.FOCUS_UP else View.FOCUS_DOWN
                        val next = currentFocus?.focusSearch(dir)
                        if (next == null || !isDescendantOf(next, playerView)) return true
                    } else if (stage == Stage.Fullscreen) {
                        zapChannel(if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (stage == Stage.Fullscreen && !playerControlsActive) {
                        if (browse == Browse.Live) {
                            setStage(Stage.Browse)
                        } else {
                            enterPlayerControls()
                        }
                        return true
                    }
                }
                KeyEvent.KEYCODE_ESCAPE -> {
                    if (!handleBackAction()) finish()
                    return true
                }
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN,
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN -> {
                    val up = event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP || event.keyCode == KeyEvent.KEYCODE_PAGE_UP
                    zapChannel(if (up) -1 else 1)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    togglePlayPause()
                    return true
                }
                KeyEvent.KEYCODE_SPACE -> {
                    if (!typingInSearch) {
                        togglePlayPause()
                        return true
                    }
                }
                KeyEvent.KEYCODE_F -> {
                    if (!typingInSearch && playingKey != null) {
                        setStage(if (stage == Stage.Fullscreen) Stage.Browse else Stage.Fullscreen)
                        return true
                    }
                }
                KeyEvent.KEYCODE_R -> {
                    if (!typingInSearch && stage != Stage.Fullscreen && !playerControlsActive) {
                        reload(force = true)
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    engine?.player?.takeIf { playingKey != null }?.play()
                    if (stage == Stage.Fullscreen) flashOsd()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    engine?.player?.takeIf { playingKey != null }?.pause()
                    if (stage == Stage.Fullscreen) flashOsd()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    val player = engine?.player
                    if (player != null && playingKey != null && player.isCurrentMediaItemSeekable) {
                        player.seekTo((player.currentPosition + 10_000L).coerceAtMost(player.duration.coerceAtLeast(0L)))
                        if (stage == Stage.Fullscreen) flashOsd()
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    val player = engine?.player
                    if (player != null && playingKey != null && player.isCurrentMediaItemSeekable) {
                        player.seekTo((player.currentPosition - 10_000L).coerceAtLeast(0L))
                        if (stage == Stage.Fullscreen) flashOsd()
                        return true
                    }
                }
                KeyEvent.KEYCODE_BOOKMARK, KeyEvent.KEYCODE_STAR, KeyEvent.KEYCODE_MENU -> {
                    if (!typingInSearch && browse == Browse.Live && stage == Stage.Browse) {
                        val pos = if (itemsList.selectedItemPosition >= 0) itemsList.selectedItemPosition else lastSelectedIndex
                        val ch = channels.getOrNull(pos)
                        if (ch != null) {
                            toggleFavoriteChannel(ch)
                            return true
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleBackAction(): Boolean {
        if (settingsController.isVisible) {
            settingsController.close()
            return true
        }
        if (playerControlsActive) {
            exitPlayerControls()
            return true
        }
        return when (stage) {
            Stage.Fullscreen -> {
                setStage(Stage.Browse)
                true
            }
            Stage.Browse -> {
                if (searchQuery.isNotEmpty()) {
                    searchInput.setText("")
                    if (itemAdapter.count > 0 && itemsList.isFocusable) itemsList.requestFocus()
                    return true
                }
                if (browse == Browse.Episodes) {
                    openSection(Browse.Series)
                    return true
                }
                if (currentFocus === itemsList && groupsPane.visibility == View.VISIBLE && groupsList.isFocusable) {
                    groupsList.requestFocus()
                    return true
                }
                setStage(Stage.Rail)
                true
            }
            Stage.Rail -> {
                if (playingKey != null) {
                    setStage(Stage.Fullscreen)
                    true
                } else {
                    false
                }
            }
        }
    }

    private fun togglePlayPause() {
        val player = engine?.player ?: return
        if (playingKey == null) return
        if (player.isPlaying) player.pause() else player.play()
        if (stage == Stage.Fullscreen) flashOsd()
    }

    private fun setStage(next: Stage) {
        if (playerControlsActive) exitPlayerControls()
        stage = next
        osdBanner.removeCallbacks(hideOsdRunnable)
        osdBanner.visibility = View.GONE

        when (next) {
            Stage.Rail -> {
                guideOverlay.visibility = View.VISIBLE
                navRail.visibility = View.VISIBLE
                railBackdrop.visibility = View.VISIBLE
                browserPane.visibility = View.GONE
                itemsList.removeCallbacks(pending)
                updateTabStates()
                syncPlayerBounds()
                activeNavButton().requestFocus()
            }
            Stage.Browse -> {
                guideOverlay.visibility = View.VISIBLE
                navRail.visibility = View.GONE
                railBackdrop.visibility = View.GONE
                browserPane.visibility = View.VISIBLE
                updateTabStates()
                syncPlayerBounds()
                previewSlot.post { syncPlayerBounds() }
                if (itemAdapter.count > 0 && itemsList.isFocusable && playingKey != null) {
                    itemsList.requestFocus()
                    if (lastSelectedIndex in 0 until itemAdapter.count) {
                        itemsList.setSelection(lastSelectedIndex)
                    }
                } else if (activeGroups.isNotEmpty() && groupsList.isFocusable && groupsPane.visibility == View.VISIBLE) {
                    groupsList.requestFocus()
                } else {
                    ensureValidFocus()
                }
            }
            Stage.Fullscreen -> {
                if (playingKey == null) {
                    setStage(Stage.Browse)
                    return
                }
                guideOverlay.visibility = View.GONE
                syncPlayerBounds()
                flashOsd()
            }
        }
    }

    /**
     * Positions the single PlayerView cleanly:
     * - Fullscreen: 100% MATCH_PARENT (zero surface recreation)
     * - Browse: snapped inside the dedicated smaller top-right previewSlot (never behind grids!)
     * - Rail: hidden
     */
    private fun syncPlayerBounds() {
        val hasVideo = playingKey != null
        when (stage) {
            Stage.Fullscreen -> {
                playerContainer.visibility = if (hasVideo) View.VISIBLE else View.GONE
                playerContainer.layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            Stage.Browse -> {
                previewPlaceholder.visibility = if (hasVideo) View.GONE else View.VISIBLE
                if (!hasVideo) {
                    playerContainer.visibility = View.GONE
                    return
                }
                val slotWidth = previewSlot.width
                val slotHeight = previewSlot.height
                if (slotWidth <= 0 || slotHeight <= 0) {
                    playerContainer.visibility = View.GONE
                    return
                }
                val rootLoc = IntArray(2)
                val slotLoc = IntArray(2)
                rootFrame.getLocationInWindow(rootLoc)
                previewSlot.getLocationInWindow(slotLoc)
                val lp = FrameLayout.LayoutParams(slotWidth, slotHeight, Gravity.TOP or Gravity.START)
                lp.leftMargin = slotLoc[0] - rootLoc[0]
                lp.topMargin = slotLoc[1] - rootLoc[1]
                playerContainer.layoutParams = lp
                playerContainer.visibility = View.VISIBLE
            }
            Stage.Rail -> {
                playerContainer.visibility = View.GONE
            }
        }
    }

    private fun openSection(next: Browse) {
        browse = next
        openSeries = null
        selectedGroupName = TitanDatabase.GROUP_ALL
        if (searchQuery.isNotEmpty()) {
            searchQuery = ""
            searchInput.setText("")
        }
        bindGroupsAndLoadItems(error = null, autoOpenLast = false)
        setStage(Stage.Browse)
        if (activeGroups.isNotEmpty() && groupsList.isFocusable && groupsPane.visibility == View.VISIBLE) {
            groupsList.requestFocus()
        } else if (itemAdapter.count > 0 && itemsList.isFocusable) {
            itemsList.requestFocus()
        }
    }

    private fun zapChannel(delta: Int) {
        if (itemAdapter.count <= 0) return
        if (playerControlsActive) exitPlayerControls()
        val current = if (itemsList.selectedItemPosition >= 0) itemsList.selectedItemPosition else lastSelectedIndex
        val next = (current + delta).coerceIn(0, itemAdapter.count - 1)
        lastSelectedIndex = next
        if (stage == Stage.Browse) {
            itemsList.requestFocus()
            itemsList.setSelection(next)
            if (browse == Browse.Live) schedulePreviewPlay(next)
        } else if (stage == Stage.Fullscreen) {
            itemsList.setSelection(next)
            playNow(next)
            flashOsd()
        }
    }

    private fun flashOsd() {
        osdTitle.text = playingTitle.ifEmpty { "Titan Player" }
        osdSubtitle.text = playingSubtitle.ifEmpty { "Live" }
        osdBanner.visibility = View.VISIBLE
        osdBanner.removeCallbacks(hideOsdRunnable)
        osdBanner.postDelayed(hideOsdRunnable, 4_000L)
    }

    private fun enterPlayerControls() {
        if (playingKey == null) return
        playerControlsActive = true
        osdBanner.removeCallbacks(hideOsdRunnable)
        osdBanner.visibility = View.GONE
        playerView.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        playerView.showController()
        playerView.post {
            if (!playerControlsActive) return@post
            val focused = playerView.requestFocus()
            if (!focused || currentFocus == null || !isDescendantOf(currentFocus!!, playerView)) {
                exitPlayerControls()
            }
        }
    }

    private fun exitPlayerControls() {
        playerControlsActive = false
        playerView.hideController()
        playerView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        if (stage == Stage.Browse) {
            if (itemAdapter.count > 0 && itemsList.isFocusable) itemsList.requestFocus() else ensureValidFocus()
        }
    }

    private fun saveSettingsAsync() {
        val snapshot = library.snapshot()
        scope.launch(Dispatchers.IO) { db.saveLibrarySettings(snapshot) }
    }

    private fun deviceCode(): String =
        android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() } ?: "tv-device"

    private fun deviceName(): String =
        listOfNotNull(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
            .joinToString(" ")
            .trim()
            .ifEmpty { "Android TV" }

    private fun linkAndSyncCloud(apiUrl: String, email: String) {
        if (!email.contains("@")) {
            settingsController.setCloudStatus("Enter a valid email address registered on the web dashboard.")
            return
        }
        cloudSyncJob?.cancel()
        cloudSyncJob = scope.launch {
            settingsController.setCloudBusy(true, "Linking $email…")
            val linkRes = CloudSyncClient.linkEmail(apiUrl, email, deviceCode(), deviceName())
            if (linkRes.isFailure) {
                settingsController.setCloudBusy(false, linkRes.exceptionOrNull()?.message ?: "Could not reach Cloud API.")
                return@launch
            }
            settingsController.setCloudBusy(true, "Streaming playlists & settings from PostgreSQL…")
            val pullRes = CloudSyncClient.pullSyncToDb(apiUrl, email, deviceCode(), sinceRevision = 0L, db = db)
            if (pullRes.isFailure) {
                settingsController.setCloudBusy(false, pullRes.exceptionOrNull()?.message ?: "Sync failed.")
                return@launch
            }
            val summary = pullRes.getOrThrow()
            withContext(Dispatchers.IO) {
                db.saveCloudConfig(apiUrl, email, summary.revision)
            }
            cloudConfig = CloudSyncClient.CloudConfig(apiUrl, email.trim().lowercase(), summary.revision)
            groupItemCache.evictAll()
            settingsController.setCloudBusy(
                false,
                "Synced Rev #${summary.revision} (${summary.liveCount} Live, ${summary.movieCount} Movies, ${summary.seriesCount} Series)  •  Auto-push active"
            )
            startCloudPushListener()
            reload(force = false)
        }
    }

    private fun startCloudPushListener() {
        val cfg = cloudConfig
        if (!cfg.isLinked) return
        cloudSseJob?.cancel()
        cloudSseJob = scope.launch {
            // Check for any missed updates first, then stay connected to PostgreSQL LISTEN/NOTIFY SSE stream
            pullCloudChangesIfNewer(cfg)
            CloudSyncClient.listenEvents(cfg.apiUrl, cfg.email) { remoteRev ->
                if (remoteRev == 0L || remoteRev > cloudConfig.revision) {
                    pullCloudChangesIfNewer(cloudConfig)
                }
            }
        }
    }

    private suspend fun pullCloudChangesIfNewer(cfg: CloudSyncClient.CloudConfig) {
        if (!cfg.isLinked) return
        val res = CloudSyncClient.pullSyncToDb(cfg.apiUrl, cfg.email, deviceCode(), cfg.revision, db)
        val summary = res.getOrNull() ?: return
        if (summary.unchanged) return
        cloudConfig = cfg.copy(revision = summary.revision)
        groupItemCache.evictAll()
        if (uiInitialized) {
            if (settingsController.isVisible) {
                settingsController.setCloudStatus("Auto-synced Rev #${summary.revision} from web dashboard")
            }
            reload(force = false)
        }
    }

    private fun signOutAndRelogin() {
        reloadJob?.cancel()
        queryJob?.cancel()
        pageJob?.cancel()
        playJob?.cancel()
        engine?.pause()
        playingKey = null
        playingTitle = ""
        playingSubtitle = ""
        groupItemCache.evictAll()
        epgCache.clear()
        scope.launch {
            withContext(Dispatchers.IO) { db.clearAllSources() }
            library = Library().apply { ready() }
            sourceMap = emptyMap()
            favoriteSet.clear()
            channelGroups = emptyList()
            movieGroups = emptyList()
            seriesGroups = emptyList()
            channels.clear()
            movies.clear()
            series.clear()
            episodes = emptyList()
            groupAdapter.notifyDataSetChanged()
            itemAdapter.notifyDataSetChanged()
            syncPlayerBounds()
            setupLaunched = true
            val intent = Intent(this@MainActivity, SourceActivity::class.java)
                .putExtra(SourceActivity.EXTRA_REQUIRED, true)
            addSourceLauncher.launch(intent)
        }
    }

    private fun isDescendantOf(view: View, ancestor: ViewGroup): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    private fun ensureValidFocus() {
        if (stage == Stage.Fullscreen || playerControlsActive || settingsController.isVisible) return
        val focused = currentFocus
        val focusValid = focused != null &&
            focused.visibility == View.VISIBLE &&
            focused.isEnabled &&
            focused.isFocusable &&
            !isDescendantOf(focused, playerView)
        if (focusValid) return
        if (stage == Stage.Rail) {
            activeNavButton().requestFocus()
            return
        }
        when {
            itemAdapter.count > 0 && itemsList.isFocusable -> itemsList.requestFocus()
            activeGroups.isNotEmpty() && groupsList.isFocusable && groupsPane.visibility == View.VISIBLE -> groupsList.requestFocus()
            else -> setStage(Stage.Rail)
        }
    }

    private fun activeNavButton(): Button = when (browse) {
        Browse.Live -> liveBtn
        Browse.Movies -> moviesBtn
        Browse.Series, Browse.Episodes -> seriesBtn
    }

    private fun updateTabStates() {
        liveBtn.isSelected = browse == Browse.Live
        moviesBtn.isSelected = browse == Browse.Movies
        seriesBtn.isSelected = browse == Browse.Series || browse == Browse.Episodes

        val showSearch = browse != Browse.Episodes
        searchInput.visibility = if (showSearch) View.VISIBLE else View.GONE

        val showGroups = browse != Browse.Episodes && activeGroups.isNotEmpty()
        groupsPane.visibility = if (showGroups) View.VISIBLE else View.GONE
        groupsDivider.visibility = if (showGroups) View.VISIBLE else View.GONE
        groupsList.isFocusable = showGroups
        groupsList.isFocusableInTouchMode = false

        val hasItems = itemAdapter.count > 0
        itemsList.isFocusable = hasItems
        itemsList.isFocusableInTouchMode = false

        groupsList.nextFocusLeftId = R.id.groups
        groupsList.nextFocusRightId = when {
            hasItems -> R.id.channels
            showSearch -> R.id.searchInput
            else -> R.id.groups
        }

        searchInput.nextFocusLeftId = if (showGroups) R.id.groups else R.id.searchInput
        searchInput.nextFocusDownId = if (hasItems) R.id.channels else R.id.searchInput

        itemsList.nextFocusLeftId = if (showGroups) R.id.groups else R.id.channels
        itemsList.nextFocusUpId = if (showSearch) R.id.searchInput else R.id.channels
    }

    private fun ensureEngine(bufferMs: Int, hardwareDecoding: Boolean): PlayerEngine {
        val current = engine
        if (current != null && engineBufferMs == bufferMs && engineHwDecode == hardwareDecoding) return current
        current?.release()
        val created = PlayerEngine(this, bufferMs, hardwareDecoding) { errorMsg, _ ->
            if (!uiInitialized) return@PlayerEngine
            infoProgram.text = errorMsg
            playingSubtitle = errorMsg
            if (stage == Stage.Fullscreen) flashOsd()
        }
        engine = created
        engineBufferMs = bufferMs
        engineHwDecode = hardwareDecoding
        playerView.player = created.player
        return created
    }

    private fun reload(force: Boolean) {
        reloadJob?.cancel()
        if (force) groupItemCache.evictAll()
        reloadJob = scope.launch {
            railWelcomeSub.text = if (force) "Refreshing playlists…" else "Loading playlists…"
            status.text = if (force) "Refreshing playlists…" else "Loading playlists…"
            val loaded = withContext(Dispatchers.IO) {
                val data = db.loadLibrary()
                val sources = data.sourceList()
                var error: String? = null
                if (sources.isNotEmpty()) {
                    val errors = coroutineScope {
                        sources.map { source ->
                            async(Dispatchers.IO) {
                                if (!force && db.hasCachedMedia(source.id)) {
                                    null
                                } else if (source.kind == SourceKind.Xtream) {
                                    db.streamXtreamCatalog(source, data.userAgent.orEmpty(), saveSource = false).error
                                } else {
                                    val fresh = CatalogService.load(source, data.userAgent.orEmpty())
                                    if (fresh.hasMedia()) db.saveCatalog(fresh)
                                    fresh.error
                                }
                            }
                        }.awaitAll()
                    }
                    error = errors.lastOrNull { !it.isNullOrBlank() }
                }
                LoadedMeta(
                    library = data,
                    cloudConfig = db.loadCloudConfig(),
                    error = error,
                    channelGroups = db.getChannelGroups(),
                    movieGroups = db.getMovieGroups(),
                    seriesGroups = db.getSeriesGroups()
                )
            }
            library = loaded.library
            cloudConfig = loaded.cloudConfig
            if (cloudConfig.isLinked && cloudSseJob?.isActive != true) {
                startCloudPushListener()
            }
            sourceMap = library.sourceList().associateBy { it.id }
            favoriteSet = HashSet(library.favoriteList())
            ensureEngine(library.networkCachingMs, library.hardwareDecoding)
            channelGroups = loaded.channelGroups
            movieGroups = loaded.movieGroups
            seriesGroups = loaded.seriesGroups

            if (library.sourceList().isEmpty()) {
                if (!setupLaunched) {
                    setupLaunched = true
                    val intent = Intent(this@MainActivity, SourceActivity::class.java)
                        .putExtra(SourceActivity.EXTRA_REQUIRED, true)
                    addSourceLauncher.launch(intent)
                }
                return@launch
            }

            val liveTotal = channelGroups.firstOrNull { it.name == TitanDatabase.GROUP_ALL }?.count ?: 0
            val vodTotal = movieGroups.firstOrNull { it.name == TitanDatabase.GROUP_ALL }?.count ?: 0
            val seriesTotal = seriesGroups.firstOrNull { it.name == TitanDatabase.GROUP_ALL }?.count ?: 0
            railWelcomeSub.text = if (!loaded.error.isNullOrBlank()) {
                loaded.error
            } else {
                "$liveTotal Live  •  $vodTotal Movies  •  $seriesTotal Series"
            }

            if (browse == Browse.Episodes) browse = Browse.Series
            selectedGroupName = TitanDatabase.GROUP_ALL
            bindGroupsAndLoadItems(loaded.error, autoOpenLast = true)
        }
    }

    private fun selectGroup(position: Int, focusFirstItem: Boolean = false) {
        val group = activeGroups.getOrNull(position) ?: return
        val groupChanged = group.name != selectedGroupName || itemAdapter.count == 0
        selectedGroupName = group.name
        if (groupChanged) {
            lastSelectedIndex = 0
            loadItemsFromDb(debounceMs = 0L, error = null, focusFirstItem = focusFirstItem)
        } else if (focusFirstItem && itemAdapter.count > 0 && itemsList.isFocusable) {
            lastSelectedIndex = 0
            itemsList.setSelection(0)
            itemsList.requestFocus()
            if (browse == Browse.Live) schedulePreviewPlay(0)
        }
    }

    private fun bindGroupsAndLoadItems(error: String?, autoOpenLast: Boolean) {
        activeGroups = when (browse) {
            Browse.Live -> channelGroups
            Browse.Movies -> movieGroups
            Browse.Series -> seriesGroups
            Browse.Episodes -> emptyList()
        }
        groupsHeader.text = when (browse) {
            Browse.Live -> "GROUPS"
            Browse.Movies, Browse.Series -> "CATEGORIES"
            Browse.Episodes -> "EPISODES"
        }
        groupAdapter.notifyDataSetChanged()
        if (activeGroups.isNotEmpty()) {
            val idx = activeGroups.indexOfFirst { it.name == selectedGroupName }.let {
                if (it >= 0) it else activeGroups.indexOfFirst { g -> g.name == TitanDatabase.GROUP_ALL }.coerceAtLeast(0)
            }
            selectedGroupName = activeGroups[idx].name
            if (idx == 1 && activeGroups[0].name == TitanDatabase.GROUP_FAVORITES) {
                groupsList.setSelectionFromTop(1, 64)
            } else {
                groupsList.setSelection(idx)
            }
        }
        loadItemsFromDb(debounceMs = 0L, error = error, autoOpenLast = autoOpenLast)
    }

    private suspend fun queryPage(
        currentBrowse: Browse,
        currentGroup: String,
        isFavGroup: Boolean,
        currentSearch: String,
        offset: Int
    ): QueryResult = withContext(Dispatchers.IO) {
        when (currentBrowse) {
            Browse.Live -> {
                val list = db.getChannels(
                    group = if (isFavGroup) null else currentGroup,
                    favoritesOnly = isFavGroup,
                    search = currentSearch,
                    limit = PAGE_SIZE,
                    offset = offset
                )
                QueryResult(channels = list, hasMore = list.size >= PAGE_SIZE)
            }
            Browse.Movies -> {
                val list = db.getMovies(currentGroup, currentSearch, limit = PAGE_SIZE, offset = offset)
                QueryResult(movies = list, hasMore = list.size >= PAGE_SIZE)
            }
            Browse.Series -> {
                val list = db.getSeries(currentGroup, currentSearch, limit = PAGE_SIZE, offset = offset)
                QueryResult(series = list, hasMore = list.size >= PAGE_SIZE)
            }
            Browse.Episodes -> QueryResult()
        }
    }

    private fun loadItemsFromDb(
        debounceMs: Long,
        error: String?,
        autoOpenLast: Boolean = false,
        focusFirstItem: Boolean = false
    ) {
        queryJob?.cancel()
        pageJob?.cancel()
        loadingNextPage = false
        val currentBrowse = browse
        val currentGroup = selectedGroupName
        val isFavGroup = currentBrowse == Browse.Live && currentGroup == TitanDatabase.GROUP_FAVORITES
        val currentSearch = searchQuery
        val cacheKey = "${currentBrowse.name}|$currentGroup"

        if (currentSearch.isEmpty() && debounceMs == 0L && currentBrowse != Browse.Episodes) {
            groupItemCache.get(cacheKey)?.let { cached ->
                hasMoreItems = cached.hasMore
                applyQueryResult(currentBrowse, currentGroup, isFavGroup, currentSearch, cached, error, focusFirstItem)
                if (autoOpenLast) maybeAutoOpenLastChannel()
                return
            }
        }

        queryJob = scope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val result = queryPage(currentBrowse, currentGroup, isFavGroup, currentSearch, offset = 0)
            hasMoreItems = result.hasMore
            if (currentSearch.isEmpty() && currentBrowse != Browse.Episodes) {
                groupItemCache.put(cacheKey, result)
            }
            applyQueryResult(currentBrowse, currentGroup, isFavGroup, currentSearch, result, error, focusFirstItem)
            if (autoOpenLast) maybeAutoOpenLastChannel()
        }
    }

    private fun loadNextPageFromDb() {
        if (loadingNextPage || !hasMoreItems || browse == Browse.Episodes) return
        loadingNextPage = true
        val currentBrowse = browse
        val currentGroup = selectedGroupName
        val isFavGroup = currentBrowse == Browse.Live && currentGroup == TitanDatabase.GROUP_FAVORITES
        val currentSearch = searchQuery
        val offset = itemAdapter.count
        pageJob?.cancel()
        pageJob = scope.launch {
            val next = queryPage(currentBrowse, currentGroup, isFavGroup, currentSearch, offset)
            loadingNextPage = false
            if (browse != currentBrowse || selectedGroupName != currentGroup || searchQuery != currentSearch) return@launch
            hasMoreItems = next.hasMore
            when (currentBrowse) {
                Browse.Live -> if (next.channels.isNotEmpty()) channels.addAll(next.channels)
                Browse.Movies -> if (next.movies.isNotEmpty()) movies.addAll(next.movies)
                Browse.Series -> if (next.series.isNotEmpty()) series.addAll(next.series)
                Browse.Episodes -> Unit
            }
            itemAdapter.notifyDataSetChanged()
        }
    }

    private fun applyQueryResult(
        currentBrowse: Browse,
        currentGroup: String,
        isFavGroup: Boolean,
        currentSearch: String,
        result: QueryResult,
        error: String?,
        focusFirstItem: Boolean = false
    ) {
        when (currentBrowse) {
            Browse.Live -> { channels.clear(); channels.addAll(result.channels) }
            Browse.Movies -> { movies.clear(); movies.addAll(result.movies) }
            Browse.Series -> { series.clear(); series.addAll(result.series) }
            Browse.Episodes -> Unit
        }
        itemAdapter.notifyDataSetChanged()
        if (itemAdapter.count > 0) {
            if (focusFirstItem || lastSelectedIndex >= itemAdapter.count) {
                lastSelectedIndex = 0
            }
            itemsList.setSelection(lastSelectedIndex)
        } else {
            lastSelectedIndex = 0
        }
        updateTabStates()
        val count = itemAdapter.count
        status.text = when {
            !error.isNullOrBlank() -> error
            browse == Browse.Episodes -> openSeries?.label() ?: "Episodes"
            currentSearch.isNotEmpty() && count == 0 -> "No matches for \"$currentSearch\""
            currentSearch.isNotEmpty() -> "Search \"$currentSearch\"  ($count)"
            count == 0 && isFavGroup -> "No favorites yet (Long-press OK on a channel)"
            count == 0 -> "Nothing in this category."
            else -> "$currentGroup  ($count)"
        }
        infoHint.text = when (browse) {
            Browse.Live -> "OK: Fullscreen  •  Long OK: ★ Favorite  •  / : Search"
            Browse.Movies -> "OK: Play Fullscreen  •  / : Search  •  Left: Categories"
            Browse.Series -> "OK: Open Episodes  •  / : Search  •  Left: Categories"
            Browse.Episodes -> "OK: Play Episode  •  Back: Series List"
        }
        if (focusFirstItem && count > 0 && itemsList.isFocusable && stage == Stage.Browse) {
            itemsList.setSelection(0)
            itemsList.requestFocus()
            if (currentBrowse == Browse.Live) {
                schedulePreviewPlay(0)
            } else {
                updatePreviewInfoForSelection(0)
            }
        } else {
            ensureValidFocus()
        }
    }

    private fun maybeAutoOpenLastChannel() {
        if (!library.openLastChannel || playingKey != null) return
        val lastKey = library.lastChannelKey?.takeIf { it.isNotBlank() } ?: return
        scope.launch {
            val savedChannel = withContext(Dispatchers.IO) { db.getChannelByKey(lastKey) } ?: return@launch
            playJob?.cancel()
            playJob = scope.launch {
                playChannel(savedChannel)
                setStage(Stage.Fullscreen)
            }
        }
    }

    private fun toggleFavoriteChannel(channel: Channel) {
        val key = channel.key.orEmpty()
        if (key.isEmpty()) return
        val added = if (favoriteSet.remove(key)) {
            library.favoriteList().remove(key)
            false
        } else {
            favoriteSet.add(key)
            library.favoriteList().add(key)
            true
        }
        groupItemCache.remove("${Browse.Live.name}|${TitanDatabase.GROUP_FAVORITES}")
        if (channelGroups.isNotEmpty() && channelGroups[0].name == TitanDatabase.GROUP_FAVORITES) {
            val updated = channelGroups.toMutableList()
            updated[0] = TitanDatabase.GroupCount(TitanDatabase.GROUP_FAVORITES, favoriteSet.size)
            channelGroups = updated
            if (browse == Browse.Live) {
                activeGroups = channelGroups
                groupAdapter.notifyDataSetChanged()
            }
        }
        scope.launch(Dispatchers.IO) {
            db.setFavorite(key, added)
            val cfg = cloudConfig
            if (cfg.isLinked) {
                CloudSyncClient.pushFavorite(cfg.apiUrl, cfg.email, key, added)
            }
        }
        if (browse == Browse.Live && selectedGroupName == TitanDatabase.GROUP_FAVORITES) {
            loadItemsFromDb(debounceMs = 0L, error = null)
        } else {
            itemAdapter.notifyDataSetChanged()
        }
        infoProgram.text = if (added) "Added to ★ Favorites" else "Removed from ★ Favorites"
    }

    private fun updatePreviewInfoForSelection(position: Int) {
        when (browse) {
            Browse.Movies -> movies.getOrNull(position)?.let { movie ->
                infoTitle.text = movie.label()
                infoProgram.text = listOfNotNull(movie.category, movie.year, movie.rating?.let { "★ $it" })
                    .filter { it.isNotBlank() }
                    .joinToString("  •  ")
                    .ifEmpty { "Movie" }
            }
            Browse.Series -> series.getOrNull(position)?.let { item ->
                infoTitle.text = item.label()
                infoProgram.text = item.plot?.takeIf { it.isNotBlank() } ?: item.category.orEmpty().ifEmpty { "Series" }
            }
            Browse.Episodes -> episodes.getOrNull(position)?.let { (season, ep) ->
                infoTitle.text = ep.label(season)
                infoProgram.text = ep.plot?.takeIf { it.isNotBlank() } ?: openSeries?.label().orEmpty()
            }
            Browse.Live -> channels.getOrNull(position)?.let { ch ->
                infoTitle.text = ch.label(false)
                infoProgram.text = ch.group.orEmpty().ifEmpty { "Live TV" }
            }
        }
    }

    private fun schedulePreviewPlay(index: Int) {
        val token = ++playToken
        itemsList.removeCallbacks(pending)
        pendingIndex = index
        pendingToken = token
        itemsList.postDelayed(pending, 180L)
    }

    private var pendingIndex = -1
    private var pendingToken = 0
    private val pending = Runnable {
        if (pendingToken == playToken && stage == Stage.Browse && itemsList.hasFocus()) {
            playNow(pendingIndex)
        }
    }

    private fun onItemClicked(index: Int) {
        when (browse) {
            Browse.Live -> {
                val channel = channels.getOrNull(index) ?: return
                if (channel.key != playingKey) playNow(index)
                setStage(Stage.Fullscreen)
            }
            Browse.Movies -> {
                val movie = movies.getOrNull(index) ?: return
                if (movie.key != playingKey) playNow(index)
                setStage(Stage.Fullscreen)
            }
            Browse.Series -> playNow(index)
            Browse.Episodes -> {
                val (_, episode) = episodes.getOrNull(index) ?: return
                if (episode.id != playingKey) playNow(index)
                setStage(Stage.Fullscreen)
            }
        }
    }

    private fun playNow(index: Int) {
        playToken++
        playJob?.cancel()
        when (browse) {
            Browse.Live -> {
                val channel = channels.getOrNull(index) ?: return
                playJob = scope.launch { playChannel(channel) }
            }
            Browse.Movies -> {
                val movie = movies.getOrNull(index) ?: return
                val url = movie.streamUrl.orEmpty()
                if (url.isEmpty()) return
                start(url, sourceFor(movie.sourceId), movie.key, movie.label(), movie.category.orEmpty())
            }
            Browse.Series -> openEpisodes(series.getOrNull(index) ?: return)
            Browse.Episodes -> {
                val (season, episode) = episodes.getOrNull(index) ?: return
                val url = episode.streamUrl.orEmpty()
                if (url.isEmpty()) return
                start(url, sourceFor(openSeries?.sourceId), episode.id, episode.label(season), openSeries?.label().orEmpty())
            }
        }
    }

    private fun openEpisodes(item: SeriesItem) {
        status.text = "Loading episodes…"
        playJob = scope.launch {
            val source = sourceFor(item.sourceId)
            if (source != null && source.kind == SourceKind.Xtream && !item.detailsLoaded) {
                withContext(Dispatchers.IO) { XtreamClient.fillSeries(source, item, library.userAgent.orEmpty()) }
            }
            openSeries = item
            episodes = item.seasonList().flatMap { season -> season.episodeList().map { episode -> season.number to episode } }
            browse = Browse.Episodes
            bindGroupsAndLoadItems(error = null, autoOpenLast = false)
            if (episodes.isNotEmpty()) {
                itemsList.requestFocus()
                itemsList.setSelection(0)
            }
        }
    }

    private suspend fun playChannel(channel: Channel) {
        val source = sourceFor(channel.sourceId)
        var url = channel.streamUrl.orEmpty()
        val cmd = channel.stalkerCmd
        if (!cmd.isNullOrBlank() && source != null) {
            val client = stalkers.getOrPut(source.id) { StalkerClient() }
            val linked = client.createLink(source, cmd)
            if (linked.isNullOrBlank()) {
                infoProgram.text = "The portal did not return a stream."
                return
            }
            url = linked
        }
        if (url.isEmpty()) return
        val label = channel.label(false)
        val group = channel.group.orEmpty().ifEmpty { "Live TV" }
        start(url, source, channel.key, label, group)
        val streamId = channel.providerStreamId
        if (source?.kind == SourceKind.Xtream && streamId != null) {
            val title = epgCache.currentProgramTitle(source, streamId, library.userAgent.orEmpty())
            if (!title.isNullOrBlank() && playingKey == channel.key) {
                playingSubtitle = "$group  •  $title"
                infoProgram.text = playingSubtitle
                if (osdBanner.visibility == View.VISIBLE) {
                    osdSubtitle.text = playingSubtitle
                }
            }
        }
    }

    private fun start(url: String, source: SourceAccount?, key: String?, title: String, subtitle: String) {
        if (key != null && key == playingKey) return
        ensureEngine(library.networkCachingMs, library.hardwareDecoding)
            .play(url, library.userAgent.orEmpty(), source?.referer)
        playingKey = key
        playingTitle = title
        playingSubtitle = subtitle
        library.lastChannelKey = key
        scope.launch(Dispatchers.IO) { db.setLastChannelKey(key) }
        infoTitle.text = title
        infoProgram.text = subtitle
        syncPlayerBounds()
        if (stage == Stage.Fullscreen) flashOsd()
    }

    private fun sourceFor(id: String?): SourceAccount? = id?.let { sourceMap[it] }

    private enum class Stage { Rail, Browse, Fullscreen }

    private data class LoadedMeta(
        val library: Library,
        val cloudConfig: CloudSyncClient.CloudConfig,
        val error: String?,
        val channelGroups: List<TitanDatabase.GroupCount>,
        val movieGroups: List<TitanDatabase.GroupCount>,
        val seriesGroups: List<TitanDatabase.GroupCount>
    )

    private data class QueryResult(
        val channels: List<Channel> = emptyList(),
        val movies: List<VodItem> = emptyList(),
        val series: List<SeriesItem> = emptyList(),
        val hasMore: Boolean = false
    )

    companion object {
        private const val PAGE_SIZE = 150
    }
}
