package com.kira3.imageripping

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.kira3.imageripping.drive.Diagnostics
import com.kira3.imageripping.rip.ChdResult
import com.kira3.imageripping.rip.DatParser
import com.kira3.imageripping.rip.DatStore
import com.kira3.imageripping.rip.GdiToRedumpConverter
import com.kira3.imageripping.rip.SafOutputTarget
import com.kira3.imageripping.rip.SavedDisc
import com.kira3.imageripping.rip.SavedDiscFinder
import com.kira3.imageripping.rip.SavedDiscVerifier
import com.kira3.imageripping.rip.SavedGdiDisc
import com.kira3.imageripping.ui.MainActions
import com.kira3.imageripping.ui.MainScreen
import com.kira3.imageripping.ui.MainUiState
import com.kira3.imageripping.ui.OpticaRipTheme
import com.kira3.imageripping.usb.UsbDriveConnection
import com.kira3.imageripping.usb.UsbDriveConnection.Companion.describe
import com.kira3.imageripping.usb.describe
import com.kira3.imageripping.usb.findBulkOnlyInterface
import com.kira3.imageripping.usb.findMassStorageDevices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var usbManager: UsbManager
    private val ui = MainUiState()

    /** 吸い出しとCHD変換は RipService 側で動く。 */
    private var diagnosticsJob: Job? = null
    private var verifyJob: Job? = null
    /** 通知の許可を聞いたあとに吸い出しを始めるための保留。 */
    private var pendingRipFolder: Uri? = null
    /** USB権限が許可されたら実行する処理。 */
    private var pendingAction: ((UsbDevice) -> Unit)? = null
    private val permissionAction get() = "$packageName.USB_PERMISSION"
    private val prefs get() = getSharedPreferences("settings", MODE_PRIVATE)

    private val useRedumpNames get() = ui.useRedumpNames

    private var outputFolder: Uri?
        get() = prefs.getString(KEY_OUTPUT_FOLDER, null)?.let(Uri::parse)
        set(value) = prefs.edit { putString(KEY_OUTPUT_FOLDER, value?.toString()) }

    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // 許可されなくても吸い出し自体はできる（通知が表示されないだけ）
        pendingRipFolder?.let { folder -> withDevice { RipService.start(this, it, folder, useRedumpNames) } }
        pendingRipFolder = null
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        contentResolver.takePersistableUriPermission(
            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        outputFolder = uri
        refreshOutputFolder()
    }

    private val pickDat = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) importDats(uris)
    }

    private val pickVerifyFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) startVerifyAll { listOf(it.fromPicked(uris)) }
    }

    private val pickVerifyFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) startVerifyAll { it.list(uri) }
    }

    private val pickConvertFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) startConvert(uris)
    }

    private val pickGdiConvertFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                runCatching { SavedDiscFinder(contentResolver).listGdi(uri) }.getOrDefault(emptyList())
            }
            when (found.size) {
                0 -> Toast.makeText(this@MainActivity, R.string.gdi_convert_none_found, Toast.LENGTH_LONG).show()
                1 -> startGdiConvert(found[0])
                else -> ui.gdiConvertChoices = found
            }
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            when (intent.action) {
                permissionAction -> {
                    val action = pendingAction
                    pendingAction = null
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                        action?.invoke(device)
                    } else {
                        Tasks.log(t(R.string.log_usb_permission_denied))
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> refreshStatus()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    // 吸い出し中ならサービス側が検知して止める
                    if (diagnosticsJob?.isActive == true) {
                        diagnosticsJob?.cancel()
                        Tasks.log(t(R.string.log_drive_detached))
                    }
                    refreshStatus()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        usbManager = getSystemService(UsbManager::class.java)
        ui.useRedumpNames = prefs.getBoolean(KEY_REDUMP_NAMES, true)

        val actions = MainActions(
            onRip = ::onRipClicked,
            onDiagnostics = { withDevice(::runDiagnostics) },
            onVerify = ::onVerifyClicked,
            onCopyLog = ::copyLog,
            onPickFolder = { pickFolder.launch(outputFolder) },
            onAddDat = { pickDat.launch(arrayOf("*/*")) },
            onDeleteDats = {
                DatStore.forApp(this).clear()
                refreshDats()
            },
            onVerifyDisc = { disc -> startVerifyAll { listOf(disc) } },
            onVerifyAll = { discs -> startVerifyAll { discs } },
            onVerifyPickFolder = { pickVerifyFolder.launch(outputFolder) },
            onVerifyPickFiles = { pickVerifyFiles.launch(arrayOf("*/*")) },
            onConvert = ::onConvertClicked,
            onConvertDisc = { disc ->
                startConvert((disc.images + listOfNotNull(disc.cue, disc.gdi)).map { it.uri }, disc.folder)
            },
            onConvertPickFiles = { pickConvertFiles.launch(arrayOf("*/*")) },
            onConvertGdi = ::onConvertGdiClicked,
            onConvertGdiDisc = ::startGdiConvert,
            onConvertGdiPickFolder = { pickGdiConvertFolder.launch(outputFolder) },
            onDeleteSources = ::deleteSources,
            onKeepSources = Tasks::dismissConversion,
            onAnswer = Tasks::answer,
            onDismissResult = Tasks::dismissOutcome,
        )
        lifecycleScope.launch {
            snapshotFlow { ui.useRedumpNames }.collect { prefs.edit { putBoolean(KEY_REDUMP_NAMES, it) } }
        }
        setContent {
            OpticaRipTheme {
                val task by Tasks.state.collectAsState()
                MainScreen(ui, task, actions)
            }
        }

        ContextCompat.registerReceiver(
            this,
            usbReceiver,
            IntentFilter().apply {
                addAction(permissionAction)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        refreshStatus()
        refreshOutputFolder()
        refreshDats()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Tasks.state.collect(::updateKeepScreenOn)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        refreshStatus()
    }

    override fun onDestroy() {
        unregisterReceiver(usbReceiver)
        super.onDestroy()
    }

    private fun currentDevice(): UsbDevice? = usbManager.findMassStorageDevices().firstOrNull()

    private fun refreshStatus() {
        ui.driveName = currentDevice()?.describe()
    }

    private fun refreshOutputFolder() {
        val folder = outputFolder?.takeIf { uri ->
            contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        }
        ui.outputFolder = folder?.let { Uri.decode(it.lastPathSegment) }
    }

    private fun refreshDats() {
        lifecycleScope.launch {
            val dats = withContext(Dispatchers.IO) { DatStore.forApp(this@MainActivity).list() }
            ui.dats = dats
        }
    }

    /** 選ばれたファイル（DAT / ZIP、複数可）をすべて読み込み、結果を一覧で見せる。1つ失敗しても残りは続ける。 */
    private fun importDats(uris: List<Uri>) {
        ui.datImporting = true
        lifecycleScope.launch {
            val lines = withContext(Dispatchers.IO) {
                val store = DatStore.forApp(this@MainActivity)
                uris.flatMap { uri ->
                    val added = mutableListOf<String>()
                    try {
                        contentResolver.openInputStream(uri)?.use { input ->
                            DatParser.read(input) { dat ->
                                val entry = store.add(dat)
                                added += getString(R.string.dat_added, entry.name, entry.games)
                            }
                        } ?: throw java.io.IOException(t(R.string.err_open_file))
                        added
                    } catch (e: Exception) {
                        val name = uri.lastPathSegment?.substringAfterLast('/') ?: ""
                        added + getString(R.string.dat_failed, "$name: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }
            ui.datImporting = false
            refreshDats()
            ui.importResult = lines
        }
    }

    private fun onVerifyClicked() {
        if (Tasks.isRunning) return
        lifecycleScope.launch {
            val hasDat = withContext(Dispatchers.IO) { DatStore.forApp(this@MainActivity).list().isNotEmpty() }
            if (!hasDat) {
                Toast.makeText(this@MainActivity, R.string.verify_need_dat, Toast.LENGTH_LONG).show()
                return@launch
            }
            val folder = outputFolder?.takeIf { uri -> contentResolver.persistedUriPermissions.any { it.uri == uri } }
            val discs = folder?.let {
                withContext(Dispatchers.IO) { runCatching { SavedDiscFinder(contentResolver).list(it) }.getOrDefault(emptyList()) }
            }.orEmpty()
            ui.verifyChoices = discs
        }
    }

    private val conversionNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        showConversionChoices()
    }

    private fun onConvertClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            conversionNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else showConversionChoices()
    }

    /** 保存先から変換できるディスクを探して選んでもらう。保存先が未設定なら先に選んでもらう。 */
    private fun showConversionChoices() {
        if (Tasks.isRunning) return
        val folder = writableOutputFolder()
        if (folder == null) {
            Tasks.log(t(R.string.no_writable_folder))
            pickFolder.launch(null)
            return
        }
        lifecycleScope.launch {
            ui.convertChoices = withContext(Dispatchers.IO) {
                val finder = SavedDiscFinder(contentResolver)
                val standard = runCatching { finder.list(folder) }.getOrDefault(emptyList())
                val gdis = runCatching { finder.listGdi(folder) }.getOrDefault(emptyList()).map { g ->
                    SavedDisc(
                        name = "${g.name}/ (GDI)",
                        images = g.tracks.map { it.file },
                        cue = null,
                        missing = g.missing,
                        folder = g.name,
                        gdi = g.gdi,
                    )
                }
                (standard + gdis).sortedBy { it.name.lowercase() }
            }
        }
    }

    private fun writableOutputFolder(): Uri? =
        outputFolder?.takeIf { uri -> contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission } }

    private fun startConvert(files: List<Uri>, subfolder: String? = null) {
        val folder = writableOutputFolder() ?: run {
            Tasks.log(t(R.string.no_writable_folder))
            pickFolder.launch(null)
            return
        }
        if (Tasks.isRunning) return
        try {
            RipService.convert(this, folder, files, subfolder)
        } catch (e: RuntimeException) {
            Tasks.log(t(R.string.log_aborted, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun onConvertGdiClicked() {
        if (Tasks.isRunning) return
        val folder = writableOutputFolder()
        if (folder == null) {
            Tasks.log(t(R.string.no_writable_folder))
            pickFolder.launch(null)
            return
        }
        lifecycleScope.launch {
            val hasDat = withContext(Dispatchers.IO) { DatStore.forApp(this@MainActivity).list().isNotEmpty() }
            if (!hasDat) {
                Toast.makeText(this@MainActivity, R.string.verify_need_dat, Toast.LENGTH_LONG).show()
                return@launch
            }
            ui.gdiConvertChoices = withContext(Dispatchers.IO) {
                runCatching { SavedDiscFinder(contentResolver).listGdi(folder) }.getOrDefault(emptyList())
            }
        }
    }

    private fun startGdiConvert(gdi: SavedGdiDisc) {
        val folder = writableOutputFolder() ?: run {
            Tasks.log(t(R.string.no_writable_folder))
            pickFolder.launch(null)
            return
        }
        if (!Tasks.begin(Tasks.Kind.VERIFY)) return
        verifyJob = lifecycleScope.launch {
            var outcome: Tasks.Outcome? = null
            try {
                val result = withContext(Dispatchers.IO) {
                    val index = DatStore.forApp(this@MainActivity).loadIndex()
                    val output = SafOutputTarget(contentResolver, folder)
                    try {
                        GdiToRedumpConverter(
                            output = output,
                            tempDir = cacheDir,
                            redump = index,
                            useRedumpNames = ui.useRedumpNames,
                            log = Tasks::log,
                            onProgress = Tasks::progress,
                            confirmOverwrite = Tasks::askOverwrite,
                        ).convert(gdi) { file ->
                            contentResolver.openInputStream(file.uri)
                                ?: throw java.io.IOException(t(R.string.err_cannot_open, file.name))
                        }
                    } catch (e: Throwable) {
                        output.deleteCreated()
                        throw e
                    }
                }
                Tasks.log("")
                Tasks.log(t(R.string.log_finished))
                outcome = Tasks.Outcome.Success(result)
            } catch (e: CancellationException) {
                Tasks.log("")
                Tasks.log(t(R.string.result_cancelled_title))
                outcome = Tasks.Outcome.Cancelled
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                Tasks.log("")
                Tasks.log(t(R.string.log_aborted, msg))
                outcome = Tasks.Outcome.Failed(msg)
            } finally {
                Tasks.end(outcome)
            }
        }
    }

    private fun deleteSources(done: ChdResult) {
        lifecycleScope.launch {
            val sources = done.sources
            val failed = withContext(Dispatchers.IO) { SavedDiscFinder(contentResolver).delete(sources) }
            sources.filter { it !in failed }.forEach { Tasks.log(t(R.string.log_deleted, it.name)) }
            failed.forEach { Tasks.log(t(R.string.log_delete_failed, it.name)) }
        }
    }

    private fun startVerifyAll(discs: (SavedDiscFinder) -> List<SavedDisc>) {
        if (!Tasks.begin(Tasks.Kind.VERIFY)) return
        verifyJob = lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val finder = SavedDiscFinder(contentResolver)
                    val index = DatStore.forApp(this@MainActivity).loadIndex()
                    SavedDiscVerifier(finder, index, Tasks::log, Tasks::progress).verifyAll(discs(finder))
                }
                Tasks.log("")
                Tasks.log(t(R.string.log_finished))
            } catch (e: CancellationException) {
                Tasks.log("")
                Tasks.log(t(R.string.result_cancelled_title))
            } catch (e: Exception) {
                Tasks.log("")
                Tasks.log(t(R.string.log_aborted, e.message ?: e.javaClass.simpleName))
            } finally {
                Tasks.end()
            }
        }
    }

    /** ドライブを探し、権限がなければ要求してから [action] を実行する。 */
    private fun withDevice(action: (UsbDevice) -> Unit) {
        if (Tasks.isRunning) return
        val device = currentDevice()
        if (device == null) {
            Tasks.log(t(R.string.log_no_mass_storage, usbManager.deviceList.size))
            usbManager.deviceList.values.forEach { Tasks.log("  ${it.describe()}") }
            return
        }
        if (usbManager.hasPermission(device)) {
            action(device)
        } else {
            pendingAction = action
            val intent = Intent(permissionAction).setPackage(packageName)
            val pending = PendingIntent.getBroadcast(this, 0, intent, PendingIntent.FLAG_MUTABLE)
            usbManager.requestPermission(device, pending)
        }
    }

    private fun onRipClicked() {
        val state = Tasks.state.value
        if (state.running && (state.kind == Tasks.Kind.RIP || state.kind == Tasks.Kind.CONVERT)) {
            RipService.cancel(this)
            return
        }
        if (state.running && state.kind == Tasks.Kind.VERIFY) {
            verifyJob?.cancel()
            return
        }
        val folder = outputFolder
        if (folder == null || contentResolver.persistedUriPermissions.none { it.uri == folder }) {
            Tasks.log(t(R.string.no_writable_folder))
            pickFolder.launch(null)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingRipFolder = folder
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        withDevice { RipService.start(this, it, folder, useRedumpNames) }
    }

    private fun runDiagnostics(device: UsbDevice) {
        if (!Tasks.begin(Tasks.Kind.DIAGNOSTICS)) return
        diagnosticsJob = lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    logUsbDescriptor(device)
                    UsbDriveConnection.open(usbManager, device).use { drive ->
                        Diagnostics(drive.transport, Tasks::log).run()
                    }
                }
                Tasks.log("")
                Tasks.log(t(R.string.log_finished))
            } catch (e: CancellationException) {
                Tasks.log("")
                Tasks.log(t(R.string.result_cancelled_title))
            } catch (e: Exception) {
                Tasks.log("")
                Tasks.log(t(R.string.log_aborted, e.message ?: e.javaClass.simpleName))
            } finally {
                Tasks.end()
            }
        }
    }

    /** 照合は画面側で動くので、終わるまで画面を消さない。 */
    private fun updateKeepScreenOn(state: Tasks.State) {
        if (state.running && (state.kind == Tasks.Kind.VERIFY || state.kind == Tasks.Kind.CONVERT)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun logUsbDescriptor(device: UsbDevice) {
        Tasks.log(t(R.string.log_usb_device))
        Tasks.log(device.describe())
        device.findBulkOnlyInterface()?.let { usbInterface ->
            Tasks.log(t(R.string.log_usb_interface, 
                usbInterface.interfaceClass, usbInterface.interfaceSubclass, usbInterface.interfaceProtocol,
            ))
            (0 until usbInterface.endpointCount).forEach {
                Tasks.log(t(R.string.log_usb_endpoint, usbInterface.getEndpoint(it).describe()))
            }
        }
    }

    private fun copyLog() {
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("OpticaRip log", Tasks.state.value.lines.joinToString("\n")))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val KEY_OUTPUT_FOLDER = "output_folder"
        private const val KEY_REDUMP_NAMES = "redump_names"
    }
}
