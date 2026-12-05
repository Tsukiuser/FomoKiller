package com.fomokiller

import android.Manifest
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.text.Html
import android.text.method.LinkMovementMethod
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.button.MaterialButtonToggleGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.fomokiller.databinding.ActivityMainBinding
import com.fomokiller.BuildConfig
import android.util.TypedValue
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settingsBehavior: BottomSheetBehavior<View>
    private var isKeywordsOpen = false

    // Direct 1:1 modal drag & snap state
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var isDraggingSettings = false
    private var isDraggingKeywords = false
    private var hasDecidedDrag = false
    private var velocityTracker: VelocityTracker? = null

    private var currentConfigMode = FomoMode.KILL_ALL
    private var isBlockAction = false

    private var downloadedApkFile: java.io.File? = null

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (packageManager.canRequestPackageInstalls()) {
                downloadedApkFile?.let { file -> launchApkInstall(file) } ?: deleteDownloadedApk()
            } else {
                // Permission not granted: delete APK as requested
                deleteDownloadedApk()
            }
        } else {
            deleteDownloadedApk()
        }
    }

    private val installApkLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // When installation completes or is cancelled, clean up the temporary apk
        deleteDownloadedApk()
    }

    private fun deleteDownloadedApk() {
        try {
            downloadedApkFile?.let { file ->
                if (file.exists()) file.delete()
            }
            downloadedApkFile = null
            // Nettoyer également tout fichier résiduel dans le dossier updates
            val updateDir = java.io.File(cacheDir, "updates")
            if (updateDir.exists()) {
                updateDir.listFiles()?.forEach { it.delete() }
            }
        } catch (_: Exception) {}
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (!isGranted) {
            Toast.makeText(this, getString(R.string.toast_permission_denied), Toast.LENGTH_LONG).show()
            findViewById<MaterialSwitch>(R.id.switchRedisplay)?.isChecked = false
            AppState.reDisplayNotifications = false
        }
    }

    private val serviceStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateUI()
        }
    }

    private val wearMessageListener = MessageClient.OnMessageReceivedListener { messageEvent ->
        if (messageEvent.path == WearSyncHelper.PATH_SET_MODE) {
            val modeStr = String(messageEvent.data, Charsets.UTF_8)
            try {
                val mode = FomoMode.valueOf(modeStr)
                runOnUiThread {
                    AppState.currentMode = mode
                    FomoNotificationService.triggerApplyMode(this@MainActivity)
                    updateUI()
                    WearSyncHelper.broadcastModeToWear(this, mode)
                }
            } catch (_: Exception) {}
        } else if (messageEvent.path == WearSyncHelper.PATH_REQUEST_MODE) {
            WearSyncHelper.broadcastModeToWear(this, AppState.currentMode)
        }
    }

    private val wearDataListener = DataClient.OnDataChangedListener { dataEvents ->
        for (event in dataEvents) {
            if (event.type == DataEvent.TYPE_CHANGED && event.dataItem.uri.path == WearSyncHelper.DATA_PATH_REQUEST) {
                try {
                    val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
                    val modeStr = dataMap.getString(WearSyncHelper.KEY_MODE)
                    if (modeStr != null) {
                        val mode = FomoMode.valueOf(modeStr)
                        runOnUiThread {
                            AppState.currentMode = mode
                            FomoNotificationService.triggerApplyMode(this@MainActivity)
                            updateUI()
                            WearSyncHelper.broadcastModeToWear(this, mode)
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(applicationContext)
        updateOrientationLock()
        
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        
        setupSettingsPanel()
        setupKeywordsPanel()
        
        AppState.openCount++
        if (AppState.openCount % 6 == 0 && !isIgnoringBatteryOptimizations()) {
            showBatteryTipSheet()
        }
        
        setupButtons()
        updateUI()

        // Fetch Gist notes if internet is available
        RemoteManager.fetchNotesIfAvailable(this) {
            runOnUiThread { updateMessageTile() }
        }

        // Check for updates if allowed by user and on Wi-Fi
        checkForUpdatesIfAllowed()

        // Handle shortcut / automation intents (Tasker, Routines, etc.)
        handleShortcutIntent(intent)
    }

    private fun updateOrientationLock() {
        val config = resources.configuration
        val isLargeScreen = config.smallestScreenWidthDp >= 600
        requestedOrientation = if (isLargeScreen) {
            ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun toggleKeywords(open: Boolean) {
        val panel = findViewById<View>(R.id.keywordsPanel) ?: return
        val container = findViewById<View>(R.id.keywordsPanelContainer)
        val scrim = findViewById<View>(R.id.settingsScrim) ?: return
        
        if (isKeywordsOpen == open) return
        isKeywordsOpen = open

        // Limit height to 70% of screen to ensure scroll works and handle stays accessible
        val maxHeight = (resources.displayMetrics.heightPixels * 0.7f).toInt()
        
        // Use post to ensure height is calculated if it was 0
        panel.post {
            if (panel.height > maxHeight) {
                val params = panel.layoutParams
                params.height = maxHeight
                panel.layoutParams = params
            }

            // Gérer l'élévation pour éviter l'ombre quand c'est fermé
            if (open) {
                panel.elevation = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 16f, resources.displayMetrics)
            }

            val targetY = if (open) 0f else -panel.height.toFloat()
            
            panel.animate()
                .translationY(targetY)
                .setDuration(300)
                .withStartAction {
                    if (open) {
                        scrim.visibility = View.VISIBLE
                        panel.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                }
                .withEndAction {
                    if (!open) {
                        panel.elevation = 0f
                        if (settingsBehavior.state == BottomSheetBehavior.STATE_HIDDEN) {
                            scrim.visibility = View.GONE
                        }
                    }
                }
                .start()
        }

        scrim.animate()
            .alpha(if (open) 0.6f else 0f)
            .setDuration(300)
            .start()
    }

    private fun setupKeywordsPanel() {
        val keywordsPanel = findViewById<View>(R.id.keywordsPanel) ?: return
        
        // Initial state: Hidden above screen with 70% max height (Uniquement en portrait)
        if (resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
            val maxHeight = (resources.displayMetrics.heightPixels * 0.7f).toInt()
            keywordsPanel.post {
                val params = keywordsPanel.layoutParams
                params.height = maxHeight
                keywordsPanel.layoutParams = params
                if (!isKeywordsOpen) {
                    keywordsPanel.translationY = -maxHeight.toFloat()
                }
            }
        }

        findViewById<View>(R.id.keywordsHandle)?.apply {
            findViewById<View>(R.id.handleIndicator).alpha = 0.8f
            setOnClickListener { toggleKeywords(false) }
            
            // Drag gesture on handle to follow finger slowly with snap
            var startY = 0f
            var initialTranslationY = 0f
            var isDragging = false
            var handleVelocityTracker: VelocityTracker? = null
            
            setOnTouchListener { _, event ->
                val panel = findViewById<View>(R.id.keywordsPanel) ?: return@setOnTouchListener false
                val scrim = findViewById<View>(R.id.settingsScrim)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startY = event.rawY
                        initialTranslationY = panel.translationY
                        isDragging = true
                        handleVelocityTracker?.recycle()
                        handleVelocityTracker = VelocityTracker.obtain()
                        handleVelocityTracker?.addMovement(event)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        handleVelocityTracker?.addMovement(event)
                        if (isDragging) {
                            val deltaY = event.rawY - startY
                            val newY = (initialTranslationY + deltaY).coerceIn(-panel.height.toFloat(), 0f)
                            panel.translationY = newY
                            val progress = 1f - (-newY / panel.height.toFloat())
                            scrim?.visibility = if (progress > 0.05f) View.VISIBLE else View.GONE
                            scrim?.alpha = progress * 0.6f
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (isDragging) {
                            isDragging = false
                            handleVelocityTracker?.addMovement(event)
                            handleVelocityTracker?.computeCurrentVelocity(1000)
                            val vy = handleVelocityTracker?.yVelocity ?: 0f
                            handleVelocityTracker?.recycle()
                            handleVelocityTracker = null

                            val currentY = panel.translationY
                            val panelHeight = panel.height.toFloat()
                            val progress = if (panelHeight > 0) 1f - (-currentY / panelHeight) else 0f
                            // Snap to close if dragged up past 35% or flicked up
                            if (vy < -600f || progress < 0.65f) {
                                toggleKeywords(false)
                            } else {
                                toggleKeywords(true)
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        val toggleMode = findViewById<MaterialButtonToggleGroup>(R.id.toggleGroupKeywordMode)
        val toggleAction = findViewById<MaterialButtonToggleGroup>(R.id.toggleGroupKeywordAction)
        val editKeyword = findViewById<TextInputEditText>(R.id.editKeyword)
        val chipGroup = findViewById<ChipGroup>(R.id.keywordChipGroup)
        val inputLayout = findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.inputKeywordLayout)

        fun refreshChips() {
            chipGroup.removeAllViews()
            val keywords = AppState.getKeywords(currentConfigMode, isBlockAction)
            keywords.forEach { word ->
                val chip = Chip(this).apply {
                    text = word
                    isCloseIconVisible = true
                    setOnCloseIconClickListener {
                        val updated = AppState.getKeywords(currentConfigMode, isBlockAction).toMutableSet()
                        updated.remove(word)
                        AppState.setKeywords(currentConfigMode, isBlockAction, updated)
                        refreshChips()
                        FomoNotificationService.triggerApplyMode(this@MainActivity)
                    }
                }
                chipGroup.addView(chip)
            }
        }

        toggleMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                currentConfigMode = if (checkedId == R.id.btnConfigKillAll) FomoMode.KILL_ALL else FomoMode.VIP_ONLY
                refreshChips()
            }
        }

        toggleAction.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                isBlockAction = checkedId == R.id.btnActionBlock
                refreshChips()
            }
        }

        inputLayout.setEndIconOnClickListener {
            val word = editKeyword.text?.toString()?.trim()
            if (!word.isNullOrEmpty()) {
                val updated = AppState.getKeywords(currentConfigMode, isBlockAction).toMutableSet()
                updated.add(word)
                AppState.setKeywords(currentConfigMode, isBlockAction, updated)
                editKeyword.setText("")
                refreshChips()
                FomoNotificationService.triggerApplyMode(this@MainActivity)
            }
        }

        refreshChips()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // En paysage, pas de geste modale
        if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
            return super.dispatchTouchEvent(ev)
        }

        val isSettingsClosed = if (::settingsBehavior.isInitialized) {
            settingsBehavior.state == BottomSheetBehavior.STATE_HIDDEN
        } else true

        // Si une modale est déjà ouverte, laisser les vues internes gérer les clics/scroll
        if (!isSettingsClosed || isKeywordsOpen) {
            return super.dispatchTouchEvent(ev)
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = ev.rawX
                touchDownY = ev.rawY
                isDraggingSettings = false
                isDraggingKeywords = false
                hasDecidedDrag = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()
                velocityTracker?.addMovement(ev)
                // Transmettre impérativement aux boutons pour qu'ils s'enclenchent (clic / appui long)
                return super.dispatchTouchEvent(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = ev.rawX - touchDownX
                val dy = ev.rawY - touchDownY
                val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

                if (!hasDecidedDrag) {
                    if (kotlin.math.abs(dy) > touchSlop && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.2f) {
                        hasDecidedDrag = true
                        if (dy < 0) {
                            // Vers le haut -> Modale Paramètres
                            isDraggingSettings = true
                        } else {
                            // Vers le bas -> Modale Filtrage Intelligent
                            isDraggingKeywords = true
                        }

                        // Annuler l'appui sur les boutons sous-jacents pour éviter un faux clic
                        val cancelEvent = MotionEvent.obtain(
                            ev.downTime,
                            ev.eventTime,
                            MotionEvent.ACTION_CANCEL,
                            ev.x,
                            ev.y,
                            0
                        )
                        super.dispatchTouchEvent(cancelEvent)
                        cancelEvent.recycle()
                    } else if (kotlin.math.abs(dx) > touchSlop && kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                        // Déplacement horizontal : laisser le système gérer sans interférence
                        hasDecidedDrag = true
                        isDraggingSettings = false
                        isDraggingKeywords = false
                    }
                }

                if (isDraggingSettings) {
                    val bottomSheet = findViewById<View>(R.id.settingsBottomSheet)
                    val scrim = findViewById<View>(R.id.settingsScrim)
                    if (bottomSheet != null) {
                        val parentHeight = (bottomSheet.parent as? View)?.height ?: resources.displayMetrics.heightPixels
                        val sheetHeight = when {
                            bottomSheet.height > 0 -> bottomSheet.height
                            bottomSheet.measuredHeight > 0 -> bottomSheet.measuredHeight
                            else -> (resources.displayMetrics.heightPixels * 0.6f).toInt()
                        }
                        if (sheetHeight > 0) {
                            val dragAmount = (touchDownY - ev.rawY).toInt().coerceIn(0, sheetHeight)
                            val targetTop = parentHeight - dragAmount
                            val dy = targetTop - bottomSheet.top
                            if (dy != 0) {
                                bottomSheet.offsetTopAndBottom(dy)
                            }
                            val progress = dragAmount.toFloat() / sheetHeight
                            scrim?.visibility = if (progress > 0.01f) View.VISIBLE else View.GONE
                            scrim?.alpha = progress * 0.6f
                        }
                    }
                    return true
                }

                if (isDraggingKeywords) {
                    val panel = findViewById<View>(R.id.keywordsPanel)
                    val scrim = findViewById<View>(R.id.settingsScrim)
                    if (panel != null) {
                        val panelHeight = when {
                            panel.height > 0 -> panel.height.toFloat()
                            panel.measuredHeight > 0 -> panel.measuredHeight.toFloat()
                            else -> resources.displayMetrics.heightPixels * 0.7f
                        }
                        if (panelHeight > 0) {
                            val dragAmount = (ev.rawY - touchDownY).coerceIn(0f, panelHeight)
                            panel.translationY = -panelHeight + dragAmount
                            val progress = (dragAmount / panelHeight).coerceIn(0f, 1f)
                            scrim?.visibility = if (progress > 0.01f) View.VISIBLE else View.GONE
                            scrim?.alpha = progress * 0.6f
                        }
                    }
                    return true
                }

                return super.dispatchTouchEvent(ev)
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(ev)
                velocityTracker?.computeCurrentVelocity(1000)
                val vy = velocityTracker?.yVelocity ?: 0f
                val wasDraggingSettings = isDraggingSettings
                val wasDraggingKeywords = isDraggingKeywords

                isDraggingSettings = false
                isDraggingKeywords = false
                hasDecidedDrag = false

                if (wasDraggingSettings) {
                    val bottomSheet = findViewById<View>(R.id.settingsBottomSheet)
                    if (bottomSheet != null) {
                        val parentHeight = (bottomSheet.parent as? View)?.height ?: resources.displayMetrics.heightPixels
                        val sheetHeight = when {
                            bottomSheet.height > 0 -> bottomSheet.height
                            bottomSheet.measuredHeight > 0 -> bottomSheet.measuredHeight
                            else -> (resources.displayMetrics.heightPixels * 0.6f).toInt()
                        }
                        val currentDragged = parentHeight - bottomSheet.top
                        val progress = if (sheetHeight > 0) currentDragged.toFloat() / sheetHeight else 0f
                        val shouldOpen = progress > 0.35f || vy < -600f

                        bottomSheet.translationY = 0f
                        if (shouldOpen) {
                            bottomSheet.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                            settingsBehavior.state = BottomSheetBehavior.STATE_EXPANDED
                        } else {
                            settingsBehavior.state = BottomSheetBehavior.STATE_HIDDEN
                        }
                    }
                    velocityTracker?.recycle()
                    velocityTracker = null
                    return true
                }

                if (wasDraggingKeywords) {
                    val panel = findViewById<View>(R.id.keywordsPanel)
                    val scrim = findViewById<View>(R.id.settingsScrim)
                    if (panel != null) {
                        val panelHeight = when {
                            panel.height > 0 -> panel.height.toFloat()
                            panel.measuredHeight > 0 -> panel.measuredHeight.toFloat()
                            else -> resources.displayMetrics.heightPixels * 0.6f
                        }
                        val currentOffset = panel.translationY + panelHeight
                        val progress = if (panelHeight > 0) (currentOffset / panelHeight).coerceIn(0f, 1f) else 0f
                        val shouldOpen = progress > 0.35f || vy > 600f

                        if (shouldOpen) {
                            // Snap to OPEN
                            panel.animate()
                                .translationY(0f)
                                .setDuration(220)
                                .setInterpolator(DecelerateInterpolator())
                                .withStartAction {
                                    panel.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                                    panel.elevation = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 16f, resources.displayMetrics)
                                }
                                .withEndAction {
                                    isKeywordsOpen = true
                                }
                                .start()

                            scrim?.animate()
                                ?.alpha(0.6f)
                                ?.setDuration(220)
                                ?.start()
                        } else {
                            // Snap to CLOSE
                            panel.animate()
                                .translationY(-panelHeight)
                                .setDuration(200)
                                .setInterpolator(DecelerateInterpolator())
                                .withEndAction {
                                    isKeywordsOpen = false
                                    panel.elevation = 0f
                                    scrim?.visibility = View.GONE
                                }
                                .start()

                            scrim?.animate()
                                ?.alpha(0f)
                                ?.setDuration(200)
                                ?.withEndAction {
                                    scrim.visibility = View.GONE
                                }
                                ?.start()
                        }
                    }
                    velocityTracker?.recycle()
                    velocityTracker = null
                    return true
                }

                velocityTracker?.recycle()
                velocityTracker = null

                // Clic simple ou appui long non dragué : super.dispatchTouchEvent transmet au bouton !
                return super.dispatchTouchEvent(ev)
            }
            MotionEvent.ACTION_CANCEL -> {
                if (isDraggingSettings) {
                    val bottomSheet = findViewById<View>(R.id.settingsBottomSheet)
                    bottomSheet?.translationY = 0f
                    if (::settingsBehavior.isInitialized) {
                        settingsBehavior.state = BottomSheetBehavior.STATE_HIDDEN
                    }
                }
                if (isDraggingKeywords) {
                    val panel = findViewById<View>(R.id.keywordsPanel)
                    val scrim = findViewById<View>(R.id.settingsScrim)
                    panel?.let { p ->
                        val panelHeight = when {
                            p.height > 0 -> p.height.toFloat()
                            p.measuredHeight > 0 -> p.measuredHeight.toFloat()
                            else -> resources.displayMetrics.heightPixels * 0.6f
                        }
                        p.animate()?.translationY(-panelHeight)?.setDuration(150)?.start()
                    }
                    scrim?.animate()?.alpha(0f)?.setDuration(150)?.withEndAction { scrim.visibility = View.GONE }?.start()
                }
                isDraggingSettings = false
                isDraggingKeywords = false
                hasDecidedDrag = false
                velocityTracker?.recycle()
                velocityTracker = null
                return super.dispatchTouchEvent(ev)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        super.onDestroy()
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun setupSettingsPanel() {
        val bottomSheet = findViewById<View>(R.id.settingsBottomSheet) ?: return
        val scrim = findViewById<View>(R.id.settingsScrim) ?: return
        settingsBehavior = BottomSheetBehavior.from(bottomSheet)
        settingsBehavior.state = BottomSheetBehavior.STATE_HIDDEN
        
        settingsBehavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (newState == BottomSheetBehavior.STATE_HIDDEN) {
                    scrim.visibility = View.GONE
                } else {
                    scrim.visibility = View.VISIBLE
                    if (newState == BottomSheetBehavior.STATE_EXPANDED) {
                        bottomSheet.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) {
                // slideOffset va de -1 (caché) à 1 (étendu). On veut 0 à 1.
                // Ici avec hideable=true et peek=0, 0 est "collapsé/caché" et 1 est étendu.
                val alpha = slideOffset.coerceIn(0f, 1f)
                scrim.alpha = alpha * 0.6f // Max 60% d'opacité
                scrim.visibility = if (alpha > 0) View.VISIBLE else View.GONE
            }
        })

        scrim.setOnClickListener {
            if (::settingsBehavior.isInitialized) settingsBehavior.state = BottomSheetBehavior.STATE_HIDDEN
            toggleKeywords(false)
        }

        val switchRedisplay = findViewById<MaterialSwitch>(R.id.switchRedisplay)
        switchRedisplay.isChecked = AppState.reDisplayNotifications
        switchRedisplay.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            AppState.reDisplayNotifications = isChecked
        }

        // Configuration du mode de raccourci (Segmented Button)
        val prefs = getSharedPreferences("fomokiller_prefs", Context.MODE_PRIVATE)
        val toggleGroup = findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.toggleGroupTileMode)
        val initialMode = prefs.getString("tile_target_mode", "KILL_ALL") ?: "KILL_ALL"
        
        if (initialMode == "KILL_ALL") {
            toggleGroup.check(R.id.btnTileKillAll)
        } else {
            toggleGroup.check(R.id.btnTileVipOnly)
        }

        toggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val modeStr = if (checkedId == R.id.btnTileKillAll) "KILL_ALL" else "VIP_ONLY"
                prefs.edit().putString("tile_target_mode", modeStr).apply()
            }
        }

        val switchAutoUpdate = findViewById<MaterialSwitch>(R.id.switchAutoUpdate)
        switchAutoUpdate.isChecked = AppState.autoUpdateEnabled
        switchAutoUpdate.setOnCheckedChangeListener { _, isChecked ->
            AppState.autoUpdateEnabled = isChecked
            if (!isChecked) {
                // Si désactivé, on coupe immédiatement tout état en attente et on supprime l'APK
                RemoteManager.clearPendingUpdate()
                deleteDownloadedApk()
                updateMessageTile()
            } else {
                // Si activé, on vérifie si une mise à jour est disponible
                checkForUpdatesIfAllowed()
            }
        }

        loadAboutMarkdown()
        setupSupportLink()
        updateMessageTile()
    }

    private fun checkForUpdatesIfAllowed() {
        if (!AppState.autoUpdateEnabled) return
        val currentVer = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
        } catch (_: Exception) { "1.0" }
        RemoteManager.fetchUpdateIfWifi(this, currentVer) {
            runOnUiThread {
                updateMessageTile()
            }
        }
    }

    private fun updateMessageTile() {
        val tile = findViewById<View>(R.id.messageTile) ?: return
        val titleView = findViewById<TextView>(R.id.messageTileTitle) ?: return
        val descView = findViewById<TextView>(R.id.messageTileDesc) ?: return

        // 1. Priorité à la mise à jour si disponible ET autorisée
        val update = if (AppState.autoUpdateEnabled) RemoteManager.pendingUpdate else null
        if (update != null) {
            tile.visibility = View.VISIBLE
            titleView.text = getString(R.string.update_available_title)
            descView.text = update.remoteVersion
            tile.setOnClickListener {
                startApkDownload(update.downloadUrl)
            }
            return
        }

        // 2. Sinon, afficher une note au hasard si disponible
        val note = RemoteManager.getRandomNote()
        if (note != null) {
            tile.visibility = View.VISIBLE
            titleView.text = note.title
            descView.text = note.description
            tile.setOnClickListener {
                if (note.link.isNotEmpty() && isTrustedUpdateUrl(note.link)) {
                    try {
                        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(note.link))
                        startActivity(browserIntent)
                    } catch (_: Exception) {}
                }
            }
        } else {
            tile.visibility = View.GONE
        }
    }

    private fun isTrustedUpdateUrl(rawUrl: String): Boolean =
        RemoteManager.isTrustedGitHubUrl(rawUrl)

    private fun getSignatureHashes(packageInfo: android.content.pm.PackageInfo): Set<String> {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures
        } ?: return emptySet()

        return sigs.map { sig ->
            digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun verifyDownloadedApk(apkFile: java.io.File): Boolean {
        return try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }
            val archiveInfo = packageManager.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
            if (archiveInfo.packageName != packageName) return false

            val installedInfo = packageManager.getPackageInfo(packageName, flags)
            val archiveHashes = getSignatureHashes(archiveInfo)
            val installedHashes = getSignatureHashes(installedInfo)

            archiveHashes.isNotEmpty() && archiveHashes.any { it in installedHashes }
        } catch (_: Exception) {
            false
        }
    }

    private fun startApkDownload(downloadUrl: String) {
        if (!isTrustedUpdateUrl(downloadUrl)) {
            Toast.makeText(this, getString(R.string.update_error), Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, getString(R.string.update_downloading), Toast.LENGTH_SHORT).show()
        Thread {
            var conn: java.net.HttpURLConnection? = null
            try {
                val url = java.net.URL(downloadUrl)
                conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 15000
                }
                conn.connect()

                if (!isTrustedUpdateUrl(conn.url.toString())) {
                    runOnUiThread {
                        Toast.makeText(this, getString(R.string.update_error), Toast.LENGTH_SHORT).show()
                    }
                    return@Thread
                }

                if (conn.responseCode == 200) {
                    val maxBytes = 50L * 1024 * 1024 // 50 Mo max
                    if (conn.contentLengthLong > maxBytes) {
                        runOnUiThread {
                            Toast.makeText(this, getString(R.string.update_error), Toast.LENGTH_SHORT).show()
                        }
                        return@Thread
                    }

                    val updateDir = java.io.File(cacheDir, "updates")
                    if (!updateDir.exists()) updateDir.mkdirs()
                    val apkFile = java.io.File(updateDir, "update.apk")
                    if (apkFile.exists()) apkFile.delete()

                    var totalRead = 0L
                    conn.inputStream.use { input ->
                        apkFile.outputStream().use { output ->
                            val buffer = ByteArray(8192)
                            var bytesRead: Int
                            while (input.read(buffer).also { bytesRead = it } != -1) {
                                totalRead += bytesRead
                                if (totalRead > maxBytes) {
                                    throw IllegalStateException("APK trop volumineux")
                                }
                                output.write(buffer, 0, bytesRead)
                            }
                        }
                    }

                    if (!verifyDownloadedApk(apkFile)) {
                        apkFile.delete()
                        runOnUiThread {
                            Toast.makeText(this, getString(R.string.update_error), Toast.LENGTH_SHORT).show()
                        }
                        return@Thread
                    }

                    downloadedApkFile = apkFile

                    runOnUiThread {
                        promptApkInstall(apkFile)
                    }
                } else {
                    runOnUiThread {
                        Toast.makeText(this, getString(R.string.update_error), Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "Erreur téléchargement APK: ${e.message}")
                deleteDownloadedApk()
                runOnUiThread {
                    Toast.makeText(this, getString(R.string.update_error), Toast.LENGTH_SHORT).show()
                }
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    private fun promptApkInstall(apkFile: java.io.File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!packageManager.canRequestPackageInstalls()) {
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:$packageName")
                }
                installPermissionLauncher.launch(intent)
                return
            }
        }
        launchApkInstall(apkFile)
    }

    private fun launchApkInstall(apkFile: java.io.File) {
        try {
            val contentUri = androidx.core.content.FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            installApkLauncher.launch(installIntent)
        } catch (e: Exception) {
            deleteDownloadedApk()
            Toast.makeText(this, getString(R.string.error_msg, e.message), Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupSupportLink() {
        val textAbout = findViewById<TextView>(R.id.textAbout)
        
        // Si l'app ne vient PAS du Play Store (donc GitHub ou Debug), on affiche le lien de soutien
        if (BuildConfig.INSTALL_SOURCE != "PLAY_STORE") {
            val supportText = if (java.util.Locale.getDefault().language == "fr") {
                "<br/><br/><a href=\"https://play.google.com/store/apps/details?id=com.fomokiller\">Soutenir le projet sur le Play Store ❤️</a>"
            } else {
                "<br/><br/><a href=\"https://play.google.com/store/apps/details?id=com.fomokiller\">Support the project on Play Store ❤️</a>"
            }
            
            val currentText = textAbout.text
            textAbout.text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Html.fromHtml(currentText.toString().replace("\n", "<br/>") + supportText, Html.FROM_HTML_MODE_COMPACT)
            } else {
                @Suppress("DEPRECATION")
                Html.fromHtml(currentText.toString().replace("\n", "<br/>") + supportText)
            }
            textAbout.movementMethod = LinkMovementMethod.getInstance()
        }
    }

    private fun loadAboutMarkdown() {
        val textAbout = findViewById<TextView>(R.id.textAbout)
        try {
            // On choisit le fichier en fonction de la langue du système
            val language = java.util.Locale.getDefault().language
            val fileName = if (language == "fr") "about.md" else "about_en.md"
            
            val content = assets.open(fileName).bufferedReader().use { it.readText() }
            // Conversion simple Markdown vers HTML (on gère les liens [text](url))
            val htmlContent = content
                .replace(Regex("\\[(.*?)\\]\\((.*?)\\)"), "<a href=\"$2\">$1</a>")
                .replace("\n", "<br/>")
            
            textAbout.text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Html.fromHtml(htmlContent, Html.FROM_HTML_MODE_COMPACT)
            } else {
                @Suppress("DEPRECATION")
                Html.fromHtml(htmlContent)
            }
            textAbout.movementMethod = LinkMovementMethod.getInstance()
        } catch (e: Exception) {
            textAbout.text = "${getString(R.string.app_name)} v1.1"
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun showBatteryTipSheet() {
        val dialog = BottomSheetDialog(this)
        dialog.setOnShowListener { d ->
            val bottomSheet = (d as BottomSheetDialog).findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.background = null
        }
        val view = layoutInflater.inflate(R.layout.bottom_sheet_battery_tip, null)
        dialog.setContentView(view)

        view.findViewById<View>(R.id.btnOpenBatterySettings).setOnClickListener {
            val intent = Intent().apply {
                action = Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
                data = Uri.parse("package:$packageName")
            }
            try {
                startActivity(intent)
            } catch (e: Exception) {
                try {
                    val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    startActivity(fallbackIntent)
                } catch (e2: Exception) {
                    Toast.makeText(this, getString(R.string.error_msg, e2.message), Toast.LENGTH_LONG).show()
                }
            }
            dialog.dismiss()
        }

        view.findViewById<View>(R.id.btnIgnoreBattery).setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(FomoNotificationService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(serviceStateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(serviceStateReceiver, filter)
        }
        
        // Si on revient dans l'app et que la permission n'est toujours pas là, 
        // on vérifie si on doit afficher l'aide pour les paramètres restreints
        if (!isNotificationListenerEnabled()) {
            checkRestrictedSettingsIfNeeded()
        }
        
        updateUI()

        // Enregistrer les écouteurs Wear OS en premier plan et synchroniser
        try {
            Wearable.getMessageClient(this).addListener(wearMessageListener)
            Wearable.getDataClient(this).addListener(wearDataListener)
            WearSyncHelper.broadcastModeToWear(this, AppState.currentMode)
        } catch (_: Exception) {}
    }


    private fun checkRestrictedSettingsIfNeeded() {
        // Cette aide n'est pertinente que sur Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                // Si l'utilisateur est sur Android 13+ et qu'on revient ici sans la permission,
                // il y a de fortes chances qu'il soit bloqué par les "Paramètres restreints".
                showRestrictedSettingsTip()
            } catch (e: Exception) {}
        }
    }

    private fun showRestrictedSettingsTip() {
        val dialog = BottomSheetDialog(this)
        dialog.setOnShowListener { d ->
            val bottomSheet = (d as BottomSheetDialog).findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.background = null
        }
        val view = layoutInflater.inflate(R.layout.bottom_sheet_restricted_settings, null)
        dialog.setContentView(view)

        // Support HTML tags for bold text
        val descView = view.findViewById<TextView>(R.id.restrictedSettingsDesc)
        descView.text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Html.fromHtml(getString(R.string.restricted_settings_desc), Html.FROM_HTML_MODE_COMPACT)
        } else {
            @Suppress("DEPRECATION")
            Html.fromHtml(getString(R.string.restricted_settings_desc))
        }

        view.findViewById<View>(R.id.btnOpenAppInfo).setOnClickListener {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
            dialog.dismiss()
        }

        view.findViewById<View>(R.id.btnIgnoreRestricted).setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(serviceStateReceiver) } catch (_: Exception) {}
        try { Wearable.getMessageClient(this).removeListener(wearMessageListener) } catch (_: Exception) {}
        try { Wearable.getDataClient(this).removeListener(wearDataListener) } catch (_: Exception) {}
    }


    private fun setupButtons() {
        binding.btnOff.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            updateMode(FomoMode.OFF)
        }
        binding.btnKillAll.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            updateMode(FomoMode.KILL_ALL)
        }
        binding.btnVipOnly.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            updateMode(FomoMode.VIP_ONLY)
        }
        binding.btnKillAll.setOnLongClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            showAppPickerSheet(mode = "blocked")
            true
        }
        binding.btnVipOnly.setOnLongClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            showAppPickerSheet(mode = "vip")
            true
        }
    }

    private fun handleShortcutIntent(intent: Intent?) {
        val modeStr = intent?.getStringExtra("mode")
            ?: intent?.getStringExtra("feature")
            ?: intent?.data?.getQueryParameter("mode")
            ?: intent?.data?.getQueryParameter("feature")
            ?: return

        val targetMode = when (modeStr.lowercase().trim()) {
            "off", "disabled", "désactivé", "désactiver", "stop", "couper", "arrêt", "none", "mode_off" -> FomoMode.OFF
            "kill_all", "enabled", "on", "bloquer", "bloquer tout", "black_list", "activé", "activer", "mode_kill_all" -> FomoMode.KILL_ALL
            "vip_only", "protected", "protégé", "vip", "vip only", "vip mode", "mode vip", "whitelist", "liste blanche", "mode_vip_only" -> FomoMode.VIP_ONLY
            else -> try { FomoMode.valueOf(modeStr.uppercase().trim()) } catch (_: Exception) { null }
        } ?: return

        AppState.currentMode = targetMode
        FomoNotificationService.triggerApplyMode(this)
        WearSyncHelper.broadcastModeToWear(this, targetMode)
        updateUI()

        if (intent?.getBooleanExtra("from_shortcut", false) == true) {
            finish()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleShortcutIntent(intent)
    }

    private fun updateMode(mode: FomoMode) {
        if (!isNotificationListenerEnabled()) {
            requestNotificationAccess()
            return
        }
        AppState.currentMode = mode
        WearSyncHelper.broadcastModeToWear(this, mode)
        
        FomoNotificationService.triggerApplyMode(this)
        updateUI()
    }

    private fun showAppPickerSheet(mode: String) {
        val dialog = BottomSheetDialog(this)
        dialog.setOnShowListener { d ->
            val bottomSheet = (d as BottomSheetDialog).findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.background = null
        }
        val sheetView = layoutInflater.inflate(R.layout.bottom_sheet_app_picker, null)
        dialog.setContentView(sheetView)

        val title = sheetView.findViewById<TextView>(R.id.sheetTitle)
        val subtitle = sheetView.findViewById<TextView>(R.id.sheetSubtitle)
        val loading = sheetView.findViewById<ProgressBar>(R.id.sheetLoading)
        val recycler = sheetView.findViewById<RecyclerView>(R.id.sheetRecyclerView)
        val btnCancel = sheetView.findViewById<com.google.android.material.button.MaterialButton>(R.id.sheetBtnCancel)
        val btnConfirm = sheetView.findViewById<com.google.android.material.button.MaterialButton>(R.id.sheetBtnConfirm)

        title.text = if (mode == "blocked") getString(R.string.picker_title_blocked) else getString(R.string.picker_title_vip)
        subtitle.text = if (mode == "blocked") getString(R.string.picker_subtitle_blocked) else getString(R.string.picker_subtitle_vip)

        val selectedApps = mutableSetOf<String>().apply {
            addAll(if (mode == "blocked") AppState.blockedApps else AppState.vipApps)
        }

        val allApps = mutableListOf<AppInfo>()
        val adapter = AppSheetAdapter(allApps, selectedApps) { count ->
            btnConfirm.text = if (count > 0) getString(R.string.picker_btn_confirm_count, count) else getString(R.string.picker_btn_confirm)
        }
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        Thread {
            try {
                val pm = packageManager
                val installed = pm.getInstalledPackages(PackageManager.GET_META_DATA)
                val apps = installed
                    .filter { pkg ->
                        val isUser = (pkg.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
                        val hasLauncher = pm.getLaunchIntentForPackage(pkg.packageName) != null
                        (isUser || hasLauncher) && pkg.packageName != packageName
                    }
                    .map { pkg ->
                        AppInfo(
                            packageName = pkg.packageName,
                            label = pm.getApplicationLabel(pkg.applicationInfo).toString(),
                            icon = try { pm.getApplicationIcon(pkg.packageName) } catch (_: Exception) { null }
                        )
                    }
                    .sortedBy { it.label.lowercase() }

                runOnUiThread {
                    allApps.clear()
                    allApps.addAll(apps)
                    adapter.notifyDataSetChanged()
                    loading.visibility = View.GONE
                    recycler.visibility = View.VISIBLE
                    val count = selectedApps.size
                    btnConfirm.text = if (count > 0) getString(R.string.picker_btn_confirm_count, count) else getString(R.string.picker_btn_confirm)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    loading.visibility = View.GONE
                    Toast.makeText(this, getString(R.string.error_msg, e.message), Toast.LENGTH_LONG).show()
                }
            }
        }.start()

        btnCancel.text = getString(R.string.picker_btn_cancel)
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnConfirm.setOnClickListener {
            if (mode == "blocked") AppState.blockedApps = selectedApps.toSet()
            else AppState.vipApps = selectedApps.toSet()
            
            // Réappliquer immédiatement
            FomoNotificationService.triggerApplyMode(this)

            updateUI()
            dialog.dismiss()
        }

        dialog.show()
    }

    data class AppInfo(
        val packageName: String,
        val label: String,
        val icon: android.graphics.drawable.Drawable?
    )

    inner class AppSheetAdapter(
        private val apps: List<AppInfo>,
        private val selected: MutableSet<String>,
        private val onSelectionChanged: (Int) -> Unit
    ) : RecyclerView.Adapter<AppSheetAdapter.VH>() {

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.appIcon)
            val label: TextView = view.findViewById(R.id.appLabel)
            val pkg: TextView = view.findViewById(R.id.appPackage)
            val checkbox: CheckBox = view.findViewById(R.id.appCheckbox)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_app, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val app = apps[position]
            holder.label.text = app.label
            holder.pkg.text = app.packageName
            holder.icon.setImageDrawable(app.icon)
            holder.checkbox.isChecked = selected.contains(app.packageName)

            val toggle = View.OnClickListener {
                if (selected.contains(app.packageName)) selected.remove(app.packageName)
                else selected.add(app.packageName)
                holder.checkbox.isChecked = selected.contains(app.packageName)
                onSelectionChanged(selected.size)
            }
            holder.itemView.setOnClickListener(toggle)
            holder.checkbox.setOnClickListener(toggle)
        }

        override fun getItemCount() = apps.size
    }

    private fun updateUI() {
        val listenerEnabled = isNotificationListenerEnabled()
        val mode = AppState.currentMode
        binding.permissionBanner.visibility = if (!listenerEnabled) View.VISIBLE else View.GONE
        binding.btnOff.isSelected = (mode == FomoMode.OFF)
        binding.btnKillAll.isSelected = (mode == FomoMode.KILL_ALL)
        binding.btnVipOnly.isSelected = (mode == FomoMode.VIP_ONLY)

        val blockedCount = AppState.blockedApps.size
        val vipCount = AppState.vipApps.size
        
        // Mode ACTIVÉ (KILL_ALL) : Bloque uniquement la liste noire
        binding.labelKillAll.text = if (blockedCount > 0) {
            if (blockedCount == 1) getString(R.string.label_blocked_count_single)
            else getString(R.string.label_blocked_count_plural, blockedCount)
        } else {
            getString(R.string.label_kill_all_default)
        }
            
        // Mode PROTÉGÉ (VIP_ONLY) : Bloque tout sauf VIP
        binding.labelVipOnly.text = if (vipCount > 0) {
            if (vipCount == 1) getString(R.string.label_vip_count_single)
            else getString(R.string.label_vip_count_plural, vipCount)
        } else {
            getString(R.string.label_vip_only_default)
        }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        return flat != null && flat.contains(packageName)
    }

    private fun requestNotificationAccess() {
        Toast.makeText(this, getString(R.string.toast_request_access), Toast.LENGTH_LONG).show()
        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }
}