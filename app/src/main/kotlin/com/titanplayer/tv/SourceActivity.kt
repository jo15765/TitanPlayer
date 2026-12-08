package com.titanplayer.tv

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.titanplayer.R
import com.titanplayer.core.CatalogService
import com.titanplayer.core.Library
import com.titanplayer.core.SourceAccount
import com.titanplayer.core.SourceKind
import com.titanplayer.core.SourceValidator
import com.titanplayer.data.TitanDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SourceActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var db: TitanDatabase

    private lateinit var stepTitle: TextView
    private lateinit var stepSubtitle: TextView
    private lateinit var stepType: View
    private lateinit var stepCredentials: View
    private lateinit var loadingRow: View
    private lateinit var loadingText: TextView
    private lateinit var message: TextView

    // Step 1
    private lateinit var pickXtream: Button
    private lateinit var pickM3u: Button
    private lateinit var pickStalker: Button

    // Step 2
    private lateinit var labelServer: TextView
    private lateinit var server: EditText
    private lateinit var labelMac: TextView
    private lateinit var mac: EditText
    private lateinit var labelUsername: TextView
    private lateinit var username: EditText
    private lateinit var labelPassword: TextView
    private lateinit var password: EditText
    private lateinit var btnBackToType: Button
    private lateinit var btnValidate: Button

    private var currentStep = Step.Type
    private var kind = SourceKind.Xtream
    private var validateJob: Job? = null
    private var loadedLibrary: Library = Library().apply { ready() }
    private var requiredSetup = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_source)
        db = TitanDatabase.get(this)
        requiredSetup = intent.getBooleanExtra(EXTRA_REQUIRED, false)

        stepTitle = findViewById(R.id.stepTitle)
        stepSubtitle = findViewById(R.id.stepSubtitle)
        stepType = findViewById(R.id.stepType)
        stepCredentials = findViewById(R.id.stepCredentials)
        loadingRow = findViewById(R.id.loadingRow)
        loadingText = findViewById(R.id.loadingText)
        message = findViewById(R.id.message)

        pickXtream = findViewById(R.id.pickXtream)
        pickM3u = findViewById(R.id.pickM3u)
        pickStalker = findViewById(R.id.pickStalker)

        labelServer = findViewById(R.id.labelServer)
        server = findViewById(R.id.server)
        labelMac = findViewById(R.id.labelMac)
        mac = findViewById(R.id.mac)
        labelUsername = findViewById(R.id.labelUsername)
        username = findViewById(R.id.username)
        labelPassword = findViewById(R.id.labelPassword)
        password = findViewById(R.id.password)
        btnBackToType = findViewById(R.id.btnBackToType)
        btnValidate = findViewById(R.id.btnValidate)

        pickXtream.setOnClickListener { chooseKind(SourceKind.Xtream) }
        pickM3u.setOnClickListener { chooseKind(SourceKind.M3uUrl) }
        pickStalker.setOnClickListener { chooseKind(SourceKind.Stalker) }

        btnBackToType.setOnClickListener {
            validateJob?.cancel()
            setLoading(false)
            showStep(Step.Type)
        }
        btnValidate.setOnClickListener { validateAndConnect() }

        password.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                btnValidate.requestFocus()
                true
            } else {
                false
            }
        }

        scope.launch {
            loadedLibrary = withContext(Dispatchers.IO) { db.loadLibrary() }
        }

        showStep(Step.Type)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackAction()
            }
        })
    }

    override fun onDestroy() {
        validateJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            handleBackAction()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleBackAction() {
        when (currentStep) {
            Step.Credentials -> {
                validateJob?.cancel()
                setLoading(false)
                showStep(Step.Type)
            }
            Step.Type -> {
                setResult(RESULT_CANCELED)
                finish()
            }
        }
    }

    private fun chooseKind(next: SourceKind) {
        kind = next
        configureCredentialFields()
        showStep(Step.Credentials)
    }

    private fun configureCredentialFields() {
        val isStalker = kind == SourceKind.Stalker
        labelMac.visibility = if (isStalker) View.VISIBLE else View.GONE
        mac.visibility = if (isStalker) View.VISIBLE else View.GONE

        when (kind) {
            SourceKind.Xtream -> {
                labelServer.text = "Server URL (required)"
                server.hint = "http://server.example.com:8080"
                labelUsername.text = "Username (required)"
                username.hint = "Enter username"
                labelPassword.text = "Password (required)"
                password.hint = "Enter password"
                server.nextFocusDownId = R.id.username
                username.nextFocusUpId = R.id.server
                username.nextFocusDownId = R.id.password
                password.nextFocusUpId = R.id.username
            }
            SourceKind.M3uUrl -> {
                labelServer.text = "Playlist URL (required)"
                server.hint = "http://example.com/playlist.m3u"
                labelUsername.text = "Username (optional if embedded in URL)"
                username.hint = "Optional username"
                labelPassword.text = "Password (optional if embedded in URL)"
                password.hint = "Optional password"
                server.nextFocusDownId = R.id.username
                username.nextFocusUpId = R.id.server
                username.nextFocusDownId = R.id.password
                password.nextFocusUpId = R.id.username
            }
            SourceKind.Stalker -> {
                labelServer.text = "Portal URL (required)"
                server.hint = "http://portal.example.com/c/"
                labelUsername.text = "Username (optional)"
                username.hint = "Optional username"
                labelPassword.text = "Password (optional)"
                password.hint = "Optional password"
                server.nextFocusDownId = R.id.mac
                mac.nextFocusUpId = R.id.server
                mac.nextFocusDownId = R.id.username
                username.nextFocusUpId = R.id.mac
                username.nextFocusDownId = R.id.password
                password.nextFocusUpId = R.id.username
            }
            else -> Unit
        }
    }

    private fun showStep(step: Step) {
        currentStep = step
        message.text = ""
        setLoading(false)
        stepType.visibility = if (step == Step.Type) View.VISIBLE else View.GONE
        stepCredentials.visibility = if (step == Step.Credentials) View.VISIBLE else View.GONE

        when (step) {
            Step.Type -> {
                stepTitle.text = if (requiredSetup) "Welcome to Titan Player" else "Add Playlist"
                stepSubtitle.text = if (requiredSetup) {
                    "Step 1 of 2  •  Sign in with a playlist to get started"
                } else {
                    "Step 1 of 2  •  Choose your playlist type"
                }
                pickXtream.isSelected = kind == SourceKind.Xtream
                pickM3u.isSelected = kind == SourceKind.M3uUrl
                pickStalker.isSelected = kind == SourceKind.Stalker
                when (kind) {
                    SourceKind.M3uUrl -> pickM3u.requestFocus()
                    SourceKind.Stalker -> pickStalker.requestFocus()
                    else -> pickXtream.requestFocus()
                }
            }
            Step.Credentials -> {
                stepTitle.text = when (kind) {
                    SourceKind.Xtream -> "Xtream Codes Login"
                    SourceKind.M3uUrl -> "M3U Playlist Login"
                    SourceKind.Stalker -> "Stalker Portal Login"
                    else -> "Playlist Login"
                }
                stepSubtitle.text = "Step 2 of 2  •  Enter & validate your credentials"
                btnValidate.isEnabled = true
                btnBackToType.isEnabled = true
                server.requestFocus()
            }
        }
    }

    private fun setLoading(busy: Boolean, label: String = "Validating credentials & loading playlist…") {
        loadingRow.visibility = if (busy) View.VISIBLE else View.GONE
        loadingText.text = label
        btnValidate.isEnabled = !busy
        btnValidate.text = if (busy) "Connecting…" else "Connect  →"
        server.isEnabled = !busy
        mac.isEnabled = !busy
        username.isEnabled = !busy
        password.isEnabled = !busy
    }

    private fun validateAndConnect() {
        val rawUrl = server.text?.toString().orEmpty()
        val rawUser = username.text?.toString().orEmpty()
        val rawPass = password.text?.toString().orEmpty()
        val rawMac = mac.text?.toString().orEmpty()

        val check = SourceValidator.validate(kind, rawUrl, rawUser, rawPass, rawMac)
        if (!check.isValid) {
            message.text = check.error
            when (check.errorField) {
                SourceValidator.Field.Url -> server.requestFocus()
                SourceValidator.Field.Username -> username.requestFocus()
                SourceValidator.Field.Password -> password.requestFocus()
                SourceValidator.Field.Mac -> mac.requestFocus()
                null -> server.requestFocus()
            }
            return
        }

        message.text = ""
        setLoading(true, "Validating credentials & loading playlist…")
        btnBackToType.requestFocus()

        val account = SourceAccount().apply {
            this.name = SourceValidator.defaultNameFor(check.normalizedUrl)
            this.kind = this@SourceActivity.kind
            this.server = check.normalizedUrl
            this.username = rawUser.trim()
            this.password = rawPass
            this.mac = check.normalizedMac
        }

        validateJob?.cancel()
        validateJob = scope.launch {
            val userAgent = loadedLibrary.userAgent.orEmpty()
            if (account.kind == SourceKind.Xtream) {
                loadingText.text = "Validating credentials & streaming playlist…"
                val result = db.streamXtreamCatalog(account, userAgent, saveSource = true)
                if (!result.hasMedia()) {
                    setLoading(false)
                    message.text = result.error?.ifBlank { null } ?: "Validation failed: no channels returned."
                    btnValidate.requestFocus()
                    return@launch
                }
                setResult(RESULT_OK)
                finish()
                return@launch
            }

            val catalog = withContext(Dispatchers.IO) {
                CatalogService.load(account, userAgent)
            }
            if (!catalog.hasMedia()) {
                setLoading(false)
                message.text = catalog.error?.ifBlank { null } ?: "Validation failed: no channels returned."
                btnValidate.requestFocus()
                return@launch
            }

            if (!catalog.discoveredEpgUrl.isNullOrBlank() && account.epgUrl.isNullOrBlank()) {
                account.epgUrl = catalog.discoveredEpgUrl
            }
            loadingText.text = "Saving playlist to local database…"
            withContext(Dispatchers.IO) {
                db.saveSourceAndCatalog(account, catalog)
            }
            setResult(RESULT_OK)
            finish()
        }
    }

    private enum class Step { Type, Credentials }

    companion object {
        const val EXTRA_REQUIRED = "extra_required"
    }
}
