package bolu.medley

import android.Manifest
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.io.File

sealed class PlayableItem {
    abstract val title: String

    data class LocalFile(val file: File) : PlayableItem() {
        override val title: String get() = file.nameWithoutExtension
    }

    data class ExternalUri(val uri: Uri, val name: String) : PlayableItem() {
        override val title: String get() = name
    }
}

class MainActivity : ComponentActivity() {

    private var playbackService: PlaybackService? = null
    private var isBound by mutableStateOf(false)
    private var fromNotificationLaunch by mutableStateOf(false)
    private var pendingAudioUri by mutableStateOf<Uri?>(null)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            playbackService = (service as PlaybackService.LocalBinder).getService()
            isBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            playbackService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        checkNotificationIntent(intent)
        checkAudioIntent(intent)

        val serviceIntent = Intent(this, PlaybackService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
        bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)

        setContent {
            MedleyApp(
                service = playbackService,
                isServiceBound = isBound,
                fromNotification = fromNotificationLaunch,
                onNotificationHandled = { fromNotificationLaunch = false },
                pendingAudioUri = pendingAudioUri,
                onAudioUriHandled = { pendingAudioUri = null }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        checkNotificationIntent(intent)
        checkAudioIntent(intent)
    }

    private fun checkNotificationIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("from_notification", false) == true) {
            fromNotificationLaunch = true
            intent.putExtra("from_notification", false)
        }
    }

    private fun checkAudioIntent(intent: Intent?) {
        val uri = extractAudioUri(this, intent)
        if (uri != null) {
            pendingAudioUri = uri
            intent?.action = null
            intent?.data = null
        }
    }

    override fun onPause() {
        super.onPause()
        playbackService?.pause()
    }

    override fun onStop() {
        super.onStop()
        playbackService?.pause()
        if (!isScreenOffOrLocked(this)) {
            finish()
        }
    }

    override fun onDestroy() {
        playbackService?.stop()
        if (isBound) {
            unbindService(connection)
            isBound = false
        }
        super.onDestroy()
    }

    private fun isScreenOffOrLocked(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager

        val isInteractive = powerManager?.isInteractive ?: true
        val isLocked = keyguardManager?.isKeyguardLocked ?: false

        return !isInteractive || isLocked
    }
}

@Composable
fun MedleyApp(
    service: PlaybackService?,
    isServiceBound: Boolean,
    fromNotification: Boolean,
    onNotificationHandled: () -> Unit,
    pendingAudioUri: Uri?,
    onAudioUriHandled: () -> Unit
) {
    val context = LocalContext.current
    var hasPermissions by remember { mutableStateOf(checkPermissions(context)) }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasPermissions = results.values.all { it } || checkPermissions(context)
    }

    LaunchedEffect(Unit) {
        if (!hasPermissions) {
            val perms = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.READ_MEDIA_AUDIO)
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            launcher.launch(perms.toTypedArray())
        }
    }

    if (!hasPermissions || !isServiceBound || service == null) {
        Box(modifier = Modifier.fillMaxSize().background(Color.Black))
        return
    }

    val files = remember { loadThemeFiles() }
    var currentScreen by remember { mutableStateOf("play") }
    var currentItem by remember { mutableStateOf<PlayableItem?>(null) }
    var playNonce by remember { mutableIntStateOf(0) }
    var playedFiles by remember { mutableStateOf(getPlayedFiles(context)) }

    LaunchedEffect(files) {
        if (files.isNotEmpty() && currentItem == null && pendingAudioUri == null) {
            currentItem = PlayableItem.LocalFile(pickRandomFile(context, files, null) { playedFiles = it })
            playNonce++
        }
    }

    LaunchedEffect(fromNotification) {
        if (fromNotification && files.isNotEmpty()) {
            val currentFile = (currentItem as? PlayableItem.LocalFile)?.file
            currentItem = PlayableItem.LocalFile(pickRandomFile(context, files, currentFile) { playedFiles = it })
            playNonce++
            onNotificationHandled()
        }
    }

    LaunchedEffect(pendingAudioUri) {
        pendingAudioUri?.let { uri ->
            val name = getDisplayNameFromUri(context, uri)
            currentItem = PlayableItem.ExternalUri(uri, name)
            playNonce++
            currentScreen = "play"
            onAudioUriHandled()
        }
    }

    if (currentScreen == "list") {
        ListScreen(
            files = files,
            playedFiles = playedFiles,
            onFileSelected = { selected ->
                currentItem = PlayableItem.LocalFile(selected)
                playNonce++
                currentScreen = "play"
            }
        )
    } else {
        currentItem?.let { item ->
            PlayScreen(
                item = item,
                playNonce = playNonce,
                service = service,
                onExitToList = {
                    service.stop()
                    currentScreen = "list"
                },
                onSkip = {
                    if (files.isNotEmpty()) {
                        val currentFile = (currentItem as? PlayableItem.LocalFile)?.file
                        currentItem = PlayableItem.LocalFile(pickRandomFile(context, files, currentFile) { playedFiles = it })
                        playNonce++
                    }
                },
                onSongCompleted = { completedItem ->
                    if (completedItem is PlayableItem.LocalFile) {
                        playedFiles = markFilePlayed(context, completedItem.file)
                    }
                }
            )
        }
    }
}

@Composable
fun ListScreen(
    files: List<File>,
    playedFiles: Set<String>,
    onFileSelected: (File) -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        items(files) { file ->
            val isPlayed = playedFiles.contains(file.name)
            val backgroundColor = if (isPlayed) Color(0xFFE65100) else Color.Transparent

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(backgroundColor)
                    .clickable { onFileSelected(file) }
                    .padding(vertical = 12.dp, horizontal = 8.dp)
            ) {
                Text(
                    text = file.nameWithoutExtension,
                    color = Color.White,
                    fontSize = 20.sp,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis
                )
            }
        }
    }
}

@Composable
fun PlayScreen(
    item: PlayableItem,
    playNonce: Int,
    service: PlaybackService,
    onExitToList: () -> Unit,
    onSkip: () -> Unit,
    onSongCompleted: (PlayableItem) -> Unit
) {
    val context = LocalContext.current
    var progress by remember(item, playNonce) { mutableFloatStateOf(0f) }
    var isStopped by remember(item, playNonce) { mutableStateOf(false) }
    var isRep by remember(item, playNonce) { mutableStateOf(false) }
    var isSlow by remember(item, playNonce) { mutableStateOf(false) }

    LaunchedEffect(isSlow) {
        service.setSpeed(if (isSlow) 0.6f else 1.0f)
    }

    DisposableEffect(item, playNonce, isRep) {
        service.onCompletionCallback = {
            onSongCompleted(item)
            if (isRep) {
                progress = 0f
                isStopped = false
                playItem(service, context, item, 0)
            } else {
                onSkip()
            }
        }
        onDispose {
            service.onCompletionCallback = null
        }
    }

    LaunchedEffect(item, playNonce) {
        isStopped = false
        progress = 0f
        playItem(service, context, item, 0)
    }

    LaunchedEffect(item, playNonce, isStopped) {
        while (!isStopped) {
            val dur = service.getDuration()
            val pos = service.getCurrentPosition()
            if (dur > 0 && service.isPlaying()) {
                progress = (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            }
            delay(30)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // Top: REP toggle (1/5), File name (3/5), SLOW toggle (1/5)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Max)
                .background(Color(0xFF1A1A1A))
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(if (isRep) Color(0xFFE65100) else Color(0xFF2A2A2A))
                    .clickable { isRep = !isRep },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "rep",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Box(
                modifier = Modifier
                    .weight(3f)
                    .fillMaxHeight()
                    .clickable { onExitToList() }
                    .padding(vertical = 16.dp, horizontal = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = item.title,
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(if (isSlow) Color(0xFFE65100) else Color(0xFF2A2A2A))
                    .clickable { isSlow = !isSlow },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "slow",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // Middle: 10 horizontal bars filling entire remaining space with zero gaps
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            for (i in 0 until 10) {
                val barStart = i * 0.1f
                val barFill = ((progress - barStart) / 0.1f).coerceIn(0f, 1f)
                val bgColor = if (i % 2 == 0) Color(0xFF121212) else Color(0xFF1E1E1E)
                val fillColor = if (i % 2 == 0) Color(0xFF388E3C) else Color(0xFF4CAF50)

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(bgColor)
                        .pointerInput(item, playNonce, i) {
                            detectTapGestures(
                                onPress = { offset ->
                                    val barFraction = (offset.x / size.width).coerceIn(0f, 1f)
                                    val totalFraction = (i * 0.1f) + (barFraction * 0.1f)

                                    isStopped = false
                                    progress = totalFraction

                                    val dur = service.getDuration()
                                    if (dur > 0) {
                                        val targetMs = (totalFraction * dur).toInt()
                                        service.seekAndPlay(targetMs)
                                    } else {
                                        playItem(service, context, item, startPositionFraction = totalFraction)
                                    }

                                    val startTime = System.currentTimeMillis()
                                    val released = tryAwaitRelease()
                                    val holdDuration = System.currentTimeMillis() - startTime

                                    if (!released || holdDuration > 300) {
                                        service.pause()
                                    }
                                }
                            )
                        }
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(barFill)
                            .background(fillColor)
                    )
                }
            }
        }

        // Bottom: STOP and SKIP buttons with zero gaps
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(Color(0xFFB71C1C))
                    .clickable {
                        isStopped = true
                        service.stop()
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "STOP",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(Color(0xFF0D47A1))
                    .clickable {
                        onSkip()
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "SKIP",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

private fun playItem(
    service: PlaybackService,
    context: Context,
    item: PlayableItem,
    startPositionMs: Int = 0,
    startPositionFraction: Float? = null
) {
    when (item) {
        is PlayableItem.LocalFile -> service.playFile(item.file, startPositionMs, startPositionFraction)
        is PlayableItem.ExternalUri -> service.playUri(context, item.uri, startPositionMs, startPositionFraction)
    }
}

private fun extractAudioUri(context: Context, intent: Intent?): Uri? {
    if (intent == null) return null
    val action = intent.action ?: return null

    val uri: Uri? = when (action) {
        Intent.ACTION_VIEW -> intent.data
        Intent.ACTION_SEND -> {
            val extraUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            extraUri ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: intent.data
        }
        else -> null
    }

    if (uri != null && isAudioFile(context, intent, uri)) {
        return uri
    }
    return null
}

private fun isAudioFile(context: Context, intent: Intent, uri: Uri): Boolean {
    val intentType = intent.type
    if (intentType != null) {
        if (intentType.startsWith("audio/")) return true
        if (!intentType.startsWith("*") && intentType != "application/octet-stream") {
            return false
        }
    }

    val crType = try { context.contentResolver.getType(uri) } catch (e: Exception) { null }
    if (crType != null) {
        if (crType.startsWith("audio/")) return true
        if (!crType.startsWith("*") && crType != "application/octet-stream") {
            return false
        }
    }

    val rawFileName = getRawFileNameFromUri(context, uri).lowercase()
    val ext = rawFileName.substringAfterLast('.', "").lowercase()
    if (ext.isNotEmpty() && ext != rawFileName) {
        val knownAudioExts = setOf(
            "mp3", "wav", "ogg", "m4a", "flac", "aac", "opus", "wma", "amr",
            "mid", "midi", "3gp", "m4b", "aiff", "alac", "mp2"
        )
        if (knownAudioExts.contains(ext)) return true

        val mimeFromExt = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        if (mimeFromExt?.startsWith("audio/") == true) return true
    }

    return false
}

private fun getRawFileNameFromUri(context: Context, uri: Uri): String {
    var name: String? = null
    if (uri.scheme == "content") {
        try {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (index != -1) {
                        name = cursor.getString(index)
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
    if (name == null) {
        name = uri.lastPathSegment
    }
    return name ?: "Audio"
}

private fun getDisplayNameFromUri(context: Context, uri: Uri): String {
    val rawName = getRawFileNameFromUri(context, uri)
    return if (rawName.contains(".")) {
        rawName.substringBeforeLast(".")
    } else {
        rawName
    }
}

private fun checkPermissions(context: Context): Boolean {
    val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_AUDIO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }
    return ContextCompat.checkSelfPermission(context, audioPerm) == PackageManager.PERMISSION_GRANTED
}

private fun loadThemeFiles(): List<File> {
    val themesDir = File(Environment.getExternalStorageDirectory(), "Themes")
    return themesDir.listFiles { file ->
        file.isFile && file.extension.equals("mp3", ignoreCase = true)
    }?.sortedBy { it.name.lowercase() } ?: emptyList()
}

private fun getPlayedFiles(context: Context): Set<String> {
    val prefs = context.getSharedPreferences("medley_prefs", Context.MODE_PRIVATE)
    return prefs.getStringSet("played", emptySet())?.toSet() ?: emptySet()
}

private fun pickRandomFile(
    context: Context,
    files: List<File>,
    currentFile: File? = null,
    onPlayedFilesUpdated: (Set<String>) -> Unit = {}
): File {
    val prefs = context.getSharedPreferences("medley_prefs", Context.MODE_PRIVATE)
    val playedSet = prefs.getStringSet("played", emptySet())?.toMutableSet() ?: mutableSetOf()

    var unplayed = files.filter { !playedSet.contains(it.name) && (files.size == 1 || it != currentFile) }
    if (unplayed.isEmpty()) {
        playedSet.clear()
        prefs.edit().putStringSet("played", playedSet).apply()
        onPlayedFilesUpdated(playedSet.toSet())
        unplayed = files.filter { files.size == 1 || it != currentFile }
    }

    val chosen = if (unplayed.isNotEmpty()) unplayed.random() else files.random()
    return chosen
}

private fun markFilePlayed(context: Context, file: File): Set<String> {
    val prefs = context.getSharedPreferences("medley_prefs", Context.MODE_PRIVATE)
    val playedSet = prefs.getStringSet("played", emptySet())?.toMutableSet() ?: mutableSetOf()
    playedSet.add(file.name)
    prefs.edit()
        .putStringSet("played", playedSet)
        .apply()
    return playedSet
}
