package com.titanplayer.tv

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.titanplayer.R
import com.titanplayer.core.CloudSyncClient
import com.titanplayer.core.Library
import com.titanplayer.data.TitanDatabase

class SettingsOverlayController(
    root: View,
    private val guideOverlay: ViewGroup,
    private val returnFocusView: View,
    private val libraryProvider: () -> Library,
    private val cloudConfigProvider: () -> CloudSyncClient.CloudConfig,
    private val onSettingsChanged: (rebuildEngine: Boolean) -> Unit,
    private val onCloudLinkRequested: (apiUrl: String, email: String) -> Unit,
    private val onAddPlaylist: () -> Unit,
    private val onSignOut: () -> Unit
) {
    private val overlay: View = root.findViewById(R.id.settingsOverlay)
    private val cloudEmailInput: EditText = root.findViewById(R.id.setCloudEmail)
    private val cloudUrlInput: EditText = root.findViewById(R.id.setCloudUrl)
    private val cloudLinkBtn: Button = root.findViewById(R.id.setCloudLink)
    private val cloudStatusText: TextView = root.findViewById(R.id.setCloudStatus)
    private val bufferBtn: Button = root.findViewById(R.id.setBuffer)
    private val hwDecodeBtn: Button = root.findViewById(R.id.setHwDecode)
    private val openLastBtn: Button = root.findViewById(R.id.setOpenLast)
    private val addPlaylistBtn: Button = root.findViewById(R.id.setAddPlaylist)
    private val signOutBtn: Button = root.findViewById(R.id.setSignOut)
    private val closeBtn: Button = root.findViewById(R.id.setClose)

    var isVisible: Boolean = false
        private set

    init {
        cloudLinkBtn.setOnClickListener {
            val email = cloudEmailInput.text?.toString()?.trim().orEmpty()
            val url = cloudUrlInput.text?.toString()?.trim().orEmpty().ifEmpty { TitanDatabase.DEFAULT_CLOUD_URL }
            onCloudLinkRequested(url, email)
        }
        bufferBtn.setOnClickListener {
            val lib = libraryProvider()
            val currentIdx = BUFFER_PRESETS.indexOf(lib.networkCachingMs).let { if (it < 0) 1 else it }
            lib.networkCachingMs = BUFFER_PRESETS[(currentIdx + 1) % BUFFER_PRESETS.size]
            refreshLabels()
            onSettingsChanged(true)
        }
        hwDecodeBtn.setOnClickListener {
            val lib = libraryProvider()
            lib.hardwareDecoding = !lib.hardwareDecoding
            refreshLabels()
            onSettingsChanged(true)
        }
        openLastBtn.setOnClickListener {
            val lib = libraryProvider()
            lib.openLastChannel = !lib.openLastChannel
            refreshLabels()
            onSettingsChanged(false)
        }
        addPlaylistBtn.setOnClickListener {
            close()
            onAddPlaylist()
        }
        signOutBtn.setOnClickListener {
            close()
            onSignOut()
        }
        closeBtn.setOnClickListener { close() }
    }

    fun open() {
        isVisible = true
        val cfg = cloudConfigProvider()
        cloudEmailInput.setText(cfg.email)
        cloudUrlInput.setText(cfg.apiUrl.ifBlank { TitanDatabase.DEFAULT_CLOUD_URL })
        setCloudStatus(
            if (cfg.isLinked) "Linked to ${cfg.email} (Rev #${cfg.revision})  •  Auto-push active"
            else "Enter your web dashboard email to auto-sync playlists & settings"
        )
        refreshLabels()
        guideOverlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        overlay.visibility = View.VISIBLE
        cloudEmailInput.requestFocus()
    }

    fun close() {
        isVisible = false
        overlay.visibility = View.GONE
        guideOverlay.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        returnFocusView.requestFocus()
    }

    fun setCloudBusy(busy: Boolean, message: String) {
        cloudLinkBtn.isEnabled = !busy
        cloudLinkBtn.text = if (busy) "Syncing with Cloud…" else "Link Email & Sync Now"
        cloudStatusText.text = message
    }

    fun setCloudStatus(message: String) {
        cloudStatusText.text = message
    }

    private fun refreshLabels() {
        val lib = libraryProvider()
        val idx = BUFFER_PRESETS.indexOf(lib.networkCachingMs).let { if (it < 0) 1 else it }
        bufferBtn.text = "Buffer size:  ${BUFFER_LABELS[idx]}"
        hwDecodeBtn.text = "Hardware decoding:  ${if (lib.hardwareDecoding) "On" else "Off"}"
        openLastBtn.text = "Turn on last channel on app start:  ${if (lib.openLastChannel) "On" else "Off"}"
    }

    companion object {
        private val BUFFER_PRESETS = intArrayOf(500, 1000, 2500, 5000)
        private val BUFFER_LABELS = arrayOf(
            "Small (500 ms)",
            "Normal (1000 ms)",
            "Large (2500 ms)",
            "Very Large (5000 ms)"
        )
    }
}
