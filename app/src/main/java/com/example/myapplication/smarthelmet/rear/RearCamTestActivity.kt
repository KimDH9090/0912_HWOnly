package com.example.myapplication.smarthelmet.rear

import android.content.SharedPreferences
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.example.myapplication.R
import com.example.myapplication.smarthelmet.MjpegReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.viewinterop.AndroidView

class RearCamTestActivity : ComponentActivity() {
    private var reader: MjpegReader? = null
    private var detector: TfliteDetector? = null
    private lateinit var prefs: SharedPreferences

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("stream_prefs", MODE_PRIVATE)
        detector = runCatching { TfliteDetector(this) }.getOrNull()

        setContent {
            MaterialTheme {
                RearScreen(
                    getIp = { prefs.getString("pi_ip", "10.42.0.1") ?: "10.42.0.1" },
                    onSetup = { iv, ip -> startStreaming(iv, ip) },
                    onTeardown = { reader?.stop(); reader = null }
                )
            }
        }
    }

    private fun startStreaming(imageView: ImageView, ip: String) {
        val url = "http://$ip:5000/rear"
        var lastDetMs = 0L
        reader?.stop()
        reader = MjpegReader(
            url = url,
            target = imageView,
            scope = lifecycleScope,
            fpsCap = 30,
            autoReconnect = true,
            onFrame = { bmp ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastDetMs < 150) return@MjpegReader
                lastDetMs = now
                val det = detector ?: return@MjpegReader
                lifecycleScope.launch(Dispatchers.Default) {
                    val out = runCatching { det.detect(bmp) }.getOrNull().orEmpty()
                    withContext(Dispatchers.Main) {
                        OverlayState.boxes = out
                        OverlayState.srcSize = Size(bmp.width, bmp.height)
                        OverlayState.status = "검출: ${out.size}개"
                    }
                }
            },
            onStatus = { s -> OverlayState.status = s }
        ).also { it.start() }
    }

    override fun onDestroy() {
        reader?.stop()
        detector?.close()
        super.onDestroy()
    }
}

private object OverlayState {
    var boxes by mutableStateOf<List<Det>>(emptyList())
    var srcSize by mutableStateOf(Size(0, 0))
    var status by mutableStateOf("연결 대기…")
}

private fun koLabel(en: String): String = when (en.lowercase()) {
    "person" -> "사람"
    "bicycle" -> "자전거"
    "car" -> "자동차"
    "motorcycle" -> "오토바이"
    "bus" -> "버스"
    "truck" -> "트럭"
    else -> en
}

private const val ANNOUNCE_COOLDOWN_MS = 5_000L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RearScreen(
    getIp: () -> String,
    onSetup: (ImageView, String) -> Unit,
    onTeardown: () -> Unit
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    var ip by remember { mutableStateOf(getIp()) }
    var preview by remember { mutableStateOf<ImageView?>(null) }

    val snackbarHostState = remember { SnackbarHostState() }
    val lastShownAt = remember { mutableStateMapOf<String, Long>() }

    DisposableEffect(Unit) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> preview?.let { onSetup(it, ip) }
                Lifecycle.Event.ON_STOP  -> onTeardown()
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs); onTeardown() }
    }

    val boxes = OverlayState.boxes
    LaunchedEffect(boxes) {
        if (boxes.isEmpty()) return@LaunchedEffect
        val now = SystemClock.elapsedRealtime()
        val labels = boxes.map { it.label }.toSet()
        for (label in labels) {
            val last = lastShownAt[label] ?: 0L
            if (now - last >= ANNOUNCE_COOLDOWN_MS) {
                snackbarHostState.showSnackbar("후방에서 \"${koLabel(label)}\" 감지")
                lastShownAt[label] = now
            }
        }
        lastShownAt.keys.retainAll(labels)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("후방 객체 검출") },
                navigationIcon = {
                    IconButton(onClick = { backDispatcher?.onBackPressed() }) {
                        Icon(painterResource(R.drawable.ic_home_24), contentDescription = "back")
                    }
                },
                actions = {
                    TextButton(onClick = {
                        ip = getIp()
                        preview?.let { onSetup(it, ip) }
                    }) { Text("재연결") }
                }
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            AndroidView(
                factory = { ctx ->
                    ImageView(ctx).apply {
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        preview = this
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            val srcSize = OverlayState.srcSize
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (srcSize.width > 0 && srcSize.height > 0 && boxes.isNotEmpty()) {
                    val W = size.width
                    val H = size.height
                    val sx = W / srcSize.width
                    val sy = H / srcSize.height
                    val scale = minOf(sx, sy)
                    val dw = srcSize.width * scale
                    val dh = srcSize.height * scale
                    val offX = (W - dw) / 2f
                    val offY = (H - dh) / 2f

                    for (d in boxes) {
                        val r = d.rect
                        val x0 = offX + r.left * scale
                        val y0 = offY + r.top * scale
                        val x1 = offX + r.right * scale
                        val y1 = offY + r.bottom * scale
                        drawRect(
                            topLeft = Offset(x0, y0),
                            size = androidx.compose.ui.geometry.Size(x1 - x0, y1 - y0),
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3f),
                            color = androidx.compose.ui.graphics.Color(0xFFFFEB3B)
                        )
                    }
                }
            }

            Text(
                text = OverlayState.status,
                modifier = Modifier
                    .align(androidx.compose.ui.Alignment.BottomStart)
                    .padding(12.dp),
                color = androidx.compose.ui.graphics.Color.White
            )
        }
    }
}
