package com.example.cpulatency

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardColors
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import kotlin.math.roundToInt

/** Where the current run is. Drives the button state and the status line. */
private enum class Phase { Idle, Running, Done, Stopped }

/* Legend swatches: the exact ends and middle of the cell ramp below. */
private val RAMP_LOW = Color(0xFF1B5E20)
private val RAMP_MID = Color(0xFFF9A825)
private val RAMP_HIGH = Color(0xFFB71C1C)

private fun formatDuration(ms: Long): String =
    if (ms < 10_000L) "%.1fs".format(ms / 1000.0) else "%ds".format(ms / 1000L)

class MainActivity : ComponentActivity() {

    companion object {
        init { System.loadLibrary("cpulatency") }

        /** 顶栏内容区高度（不含状态栏），和 HyperOS 的 SmallTopAppBar 对齐。 */
        val BAR_HEIGHT = 56.dp

        /** Result codes — must match RES_* in cpu_latency.cpp */
        const val VAL_NA = -1     // CPU not in this process' cpuset (EINVAL/EPERM on setaffinity)
        const val VAL_ERR = -2    // pinned, but the measurement failed / was contaminated
        const val VAL_ABORT = -4  // the run was stopped before this pair finished
    }

    private external fun getCpuCoreCount(): Int
    private external fun getAllowedCpusMask(): Long

    /** > 0: one-way latency in ns; VAL_NA: outside cpuset; VAL_ERR: measurement failure */
    private external fun measureOnePair(src: Int, dst: Int, iterations: Int): Int

    /** Cooperative cancel: the native ping-pong leaves at its next abort check. */
    private external fun requestAbort()
    private external fun clearAbort()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        /* targetSdk 35+ is edge-to-edge anyway on Android 15+; calling this makes
           24..34 behave the same, so statusBarsPadding()/navigationBarsPadding()
           are meaningful on every supported release. */
        enableEdgeToEdge()

        val coreCount = getCpuCoreCount()
        val allowedMask = getAllowedCpusMask()

        setContent {
            val dark = isSystemInDarkTheme()
            /* miuix-blur 的模糊/混合依赖 RuntimeShader（API 33+）。
               低版本一律走不透明顶栏，完全不进模糊路径。 */
            val blurSupported = Build.VERSION.SDK_INT >= 33
            val backdrop = if (blurSupported) rememberLayerBackdrop() else null

            MiuixTheme(colors = if (dark) darkColorScheme() else lightColorScheme()) {
                val cs = MiuixTheme.colorScheme
                /* 内容绘制到状态栏下面了，状态栏图标要跟着明暗切换，否则
                   浅色模式下白图标糊在浅色磨砂上。 */
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                Box(modifier = Modifier.fillMaxSize()) {
                    /* 被捕获的内容层：自带不透明背景，否则模糊会把透明像素的
                       颜色扩散开，形成色块。 */
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(cs.background)
                        ) {
                            CpuLatencyScreen(
                                coreCount = coreCount,
                                initialAllowedMask = allowedMask
                            )
                        }
                    }
                    /* 顶栏浮在内容之上：内容滚到它下面时被实时模糊。 */
                    BlurredTopBar(
                        title = stringResource(R.string.app_title),
                        backdrop = backdrop
                    )
                }
            }
        }
    }

    /* ── Blurred top bar (miuix-blur) ─────────────────────────────── */

    /**
     * 半透明磨砂顶栏，做法和 miuix 的 `GlassTopAppBar` 一致：
     * 1) 内容层挂 [layerBackdrop] 把绘制结果录进 GraphicsLayer；
     * 2) 顶栏用 [textureBlur] 采样这层并做真实模糊（RuntimeShader）。
     * 没有 backdrop（API < 33）时退化成系统色不透明顶栏。
     */
    @Composable
    fun BlurredTopBar(title: String, backdrop: LayerBackdrop?) {
        val cs = MiuixTheme.colorScheme
        val dark = isSystemInDarkTheme()

        val barBase = Modifier.fillMaxWidth()
        val blurred = if (backdrop != null) {
            barBase.textureBlur(
                backdrop = backdrop,
                shape = RectangleShape,
                blurRadius = 28f,
                colors = BlurColors(
                    brightness = if (dark) -0.04f else 0.04f,
                    saturation = 1.15f
                )
            )
        } else {
            barBase
        }

        Box(modifier = blurred) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    /* 模糊层本身是透明的，叠一层薄色保证文字对比度；
                       不透明模式下这一层就是顶栏底色。 */
                    .background(
                        if (backdrop != null) {
                            if (dark) Color(0x99262A30) else Color(0xB3F7F8FA)
                        } else {
                            cs.surface
                        }
                    )
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .height(BAR_HEIGHT),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = title,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Medium,
                        color = cs.onBackground
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(0.5.dp)
                        .background(cs.dividerLine.copy(alpha = 0.5f))
                )
            }
        }
    }

    /* ── Main Screen ──────────────────────────────────────────────── */

    @Composable
    fun CpuLatencyScreen(
        coreCount: Int,
        initialAllowedMask: Long,
        modifier: Modifier = Modifier
    ) {
        var iterations by rememberSaveable { mutableIntStateOf(5000) }
        var matrix by remember { mutableStateOf(IntArray(coreCount * coreCount)) }
        var measured by remember { mutableStateOf(IntArray(coreCount * coreCount)) }
        var phase by remember { mutableStateOf(Phase.Idle) }
        var stopRequested by remember { mutableStateOf(false) }
        var curSrc by remember { mutableIntStateOf(-1) }
        var curDst by remember { mutableIntStateOf(-1) }
        var progress by remember { mutableFloatStateOf(0f) }
        var elapsedMs by remember { mutableLongStateOf(0L) }
        var etaMs by remember { mutableLongStateOf(-1L) }
        var allowedMask by remember { mutableLongStateOf(initialAllowedMask) }
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        val copiedText = stringResource(R.string.copied_toast)

        val isRunning = phase == Phase.Running
        val hasResults = measured.any { it == 1 }

        /* 测量期间保持屏幕常亮：熄屏会触发降频或把进程挂起，
           样本的墙钟时间被拉长，数据就废了。结束即恢复。
           走 window flag 而不是 View.keepScreenOn——后者在 HyperOS 上
           不会传播到窗口（实测窗口 flags 里没有 KEEP_SCREEN_ON）。 */
        val activity = LocalActivity.current
        DisposableEffect(isRunning) {
            val window = activity?.window
            if (isRunning) {
                window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }

        /* Backgrounding the app freezes the process for the cgroup freezer: the
           samples still come back, but they are 100x too slow and silently
           contaminate the matrix. Abort instead of reporting junk. */
        DisposableEffect(Unit) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) {
                    stopRequested = true
                    requestAbort()
                }
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }

        fun stopRun() {
            if (!isRunning) return
            stopRequested = true
            requestAbort()
        }

        fun startRun() {
            if (isRunning) return
            stopRequested = false
            clearAbort()
            matrix = IntArray(coreCount * coreCount)
            measured = IntArray(coreCount * coreCount)
            progress = 0f
            elapsedMs = 0L
            etaMs = -1L
            curSrc = -1
            curDst = -1
            phase = Phase.Running

            /* cpuset can change while the app moves between foreground and
               background — re-read it for every run. It is shown as information
               only: the gate is the real pin in native code, because the vendor
               scheduler rewrites per-thread affinity and an early mask check
               would wrongly mark cores as N/A. */
            allowedMask = getAllowedCpusMask()

            /* 对角线是同一个核，测了也没有意义，直接跳过。 */
            val cells = ArrayList<Int>(coreCount * (coreCount - 1))
            for (src in 0 until coreCount) {
                for (dst in 0 until coreCount) {
                    if (src != dst) cells.add(src * coreCount + dst)
                }
            }
            val total = cells.size
            val samples = iterations

            scope.launch {
                val startedAt = SystemClock.elapsedRealtime()
                var done = 0
                for (idx in cells) {
                    if (stopRequested) break
                    val src = idx / coreCount
                    val dst = idx % coreCount
                    curSrc = src
                    curDst = dst

                    val ns = withContext(Dispatchers.Default) {
                        measureOnePair(src, dst, samples)
                    }
                    if (ns == VAL_ABORT || stopRequested) break

                    val value = when {
                        ns > 0 -> ns
                        ns == VAL_NA -> VAL_NA
                        else -> VAL_ERR
                    }
                    matrix = matrix.copyOf().also { it[idx] = value }
                    measured = measured.copyOf().also { it[idx] = 1 }

                    done++
                    progress = done.toFloat() / total
                    elapsedMs = SystemClock.elapsedRealtime() - startedAt
                    etaMs = if (done > 0) elapsedMs / done * (total - done) else -1L
                }
                curSrc = -1
                curDst = -1
                elapsedMs = SystemClock.elapsedRealtime() - startedAt
                etaMs = 0L
                if (stopRequested) {
                    phase = Phase.Stopped
                } else {
                    progress = 1f
                    phase = Phase.Done
                }
            }
        }

        fun copyData() {
            val sb = StringBuilder()
            sb.append("# cores=").append(coreCount).append('\n')
            sb.append("# allowed_cpus=").append(formatCpuRanges(allowedMask)).append('\n')
            sb.append("# iterations=").append(iterations).append('\n')
            sb.append("# unit=ns; off-diagonal = one-way rtt/2, diagonal = same-core floor\n")
            sb.append("CPU")
            for (dst in 0 until coreCount) sb.append('\t').append('C').append(dst)
            sb.append('\n')
            for (src in 0 until coreCount) {
                sb.append('C').append(src)
                for (dst in 0 until coreCount) {
                    sb.append('\t')
                    val idx = src * coreCount + dst
                    if (measured[idx] != 1) {
                        sb.append('-')
                        continue
                    }
                    val v = matrix[idx]
                    when {
                        v == VAL_NA -> sb.append("N/A")
                        v > 0 -> sb.append(v)
                        else -> sb.append("err")
                    }
                }
                sb.append('\n')
            }
            val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clip.setPrimaryClip(ClipData.newPlainText("cpu_latency", sb.toString()))
            Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
        }

        val statusLabel = when {
            curSrc >= 0 && curDst >= 0 && curSrc == curDst -> stringResource(R.string.pair_self, curSrc)
            curSrc >= 0 && curDst >= 0 -> stringResource(R.string.pair_cross, curSrc, curDst)
            phase == Phase.Done -> stringResource(R.string.status_done)
            phase == Phase.Stopped -> stringResource(R.string.status_stopped)
            else -> stringResource(R.string.status_idle)
        }

        BoxWithConstraints(modifier = modifier.fillMaxSize()) {
            /* HyperOS 大屏应用 UX 指南：断点 compact < 600dp / medium 600–840dp /
               expanded >= 840dp；每个窗格控制在 280–600dp；长文本用「缩进」收拢到
               中央，而不是把手机界面横向拉满。
               双窗格需要 400dp + 24dp 间距 + 600dp 结果窗格，屏幕宽度不足 900dp 时
               退回单列缩进（平板竖屏 854dp 就属于这种），避免把矩阵压成一条。 */
            val compact = maxWidth < 600.dp
            val twoPane = maxWidth >= 900.dp
            val hPad = when {
                compact -> 16.dp
                twoPane -> 32.dp
                else -> 24.dp
            }
            val vPad = if (compact) 12.dp else 24.dp
            /* twoPane: 400dp 控制窗格 + 24dp 间距 + 600dp 结果窗格 = 1024dp */
            val contentMax: Dp = when {
                compact -> Dp.Infinity
                twoPane -> 1024.dp
                else -> 640.dp
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = hPad)
                    /* targetSdk 35+ 强制 edge-to-edge：底部没有这家 insets，
                       三键导航会压住最后一行。 */
                    .navigationBarsPadding()
                    .padding(bottom = vPad),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = contentMax)
                        .fillMaxWidth()
                ) {
                    /* 顶栏是浮层：内容要能滚到它下面，所以留的占位在滚动内容里，
                       而不是外层 padding。 */
                    Spacer(Modifier.statusBarsPadding().height(BAR_HEIGHT + 12.dp))
                    if (twoPane) {
                        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            Column(
                                modifier = Modifier.width(400.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                IterationsCard(iterations, isRunning) { iterations = it }
                                RunControls(isRunning, { startRun() }, { stopRun() })
                                if (phase != Phase.Idle) {
                                    ProgressBlock(statusLabel, progress, elapsedMs, etaMs, isRunning)
                                }
                                CopyButton(hasResults, { copyData() })
                                InfoCard(coreCount, allowedMask)
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                MatrixBlock(coreCount, matrix, measured)
                            }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            MatrixBlock(coreCount, matrix, measured)
                            IterationsCard(iterations, isRunning) { iterations = it }
                            RunControls(isRunning, { startRun() }, { stopRun() })
                            if (phase != Phase.Idle) {
                                ProgressBlock(statusLabel, progress, elapsedMs, etaMs, isRunning)
                            }
                            CopyButton(hasResults, { copyData() })
                            InfoCard(coreCount, allowedMask)
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }

    /* ── Sections ─────────────────────────────────────────────────── */

    /** Cards need a surface that separates from the page background. */
    @Composable
    fun appCardColors(): CardColors {
        val dark = isSystemInDarkTheme()
        return CardDefaults.defaultColors(
            color = if (dark) Color(0xFF2B2F36) else Color(0xFFF3F5F9),
            contentColor = MiuixTheme.colorScheme.onSurface
        )
    }

    @Composable
    fun InfoCard(coreCount: Int, allowedMask: Long) {
        val cs = MiuixTheme.colorScheme
        Card(
            modifier = Modifier.fillMaxWidth(),
            insideMargin = PaddingValues(18.dp),
            colors = appCardColors()
        ) {
            Text(
                text = stringResource(R.string.info_cores, coreCount),
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                color = cs.onSurface
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.info_affinity, formatCpuRanges(allowedMask)),
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                color = cs.onSurface
            )
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = cs.dividerLine)
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.info_note_mask),
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = cs.onBackgroundVariant
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.info_note_measure),
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = cs.onBackgroundVariant
            )
        }
    }

    @Composable
    fun IterationsCard(iterations: Int, isRunning: Boolean, onIterations: (Int) -> Unit) {
        val cs = MiuixTheme.colorScheme
        Card(
            modifier = Modifier.fillMaxWidth(),
            insideMargin = PaddingValues(18.dp),
            colors = appCardColors()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.iterations_title),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = cs.onSurface
                )
                Text(
                    text = "$iterations",
                    fontSize = 16.sp,
                    fontFamily = FontFamily.Monospace,
                    color = cs.primary
                )
            }
            Spacer(Modifier.height(2.dp))
            /* 下限 500：一次 run 的样本会被 5 个 pass 平摊，100 时每 pass 只有
               20 个样本，p1 索引整除成 0，等于直接取最小值，扛不住一次调度抖动。
               步长 500 让滑块停在整数档上（500/1000/…/10000），默认 5000 在格点上。 */
            Slider(
                value = iterations.toFloat(),
                onValueChange = { onIterations(it.roundToInt()) },
                valueRange = 500f..10000f,
                steps = 18,
                enabled = !isRunning
            )
            Text(
                text = stringResource(R.string.iterations_hint),
                fontSize = 12.sp,
                color = cs.onBackgroundVariant
            )
        }
    }

    @Composable
    fun RunControls(isRunning: Boolean, onStart: () -> Unit, onStop: () -> Unit) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = onStart,
                modifier = Modifier.weight(1f).height(52.dp),
                colors = ButtonDefaults.buttonColorsPrimary(),
                enabled = !isRunning
            ) {
                Text(
                    text = stringResource(
                        if (isRunning) R.string.action_running else R.string.action_start
                    ),
                    fontSize = 16.sp
                )
            }
            if (isRunning) {
                TextButton(
                    text = stringResource(R.string.action_stop),
                    onClick = onStop,
                    modifier = Modifier.height(52.dp)
                )
            }
        }
    }

    @Composable
    fun ProgressBlock(
        label: String,
        progress: Float,
        elapsedMs: Long,
        etaMs: Long,
        isRunning: Boolean
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LinearProgressIndicator(
                progress = progress,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = stringResource(
                    if (isRunning) R.string.progress_measuring else R.string.progress_finished,
                    label,
                    (progress * 100).toInt()
                ),
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                color = MiuixTheme.colorScheme.onBackgroundVariant
            )
            Text(
                text = if (isRunning && etaMs >= 0) {
                    stringResource(R.string.progress_eta, formatDuration(elapsedMs), formatDuration(etaMs))
                } else {
                    stringResource(R.string.progress_elapsed, formatDuration(elapsedMs))
                },
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = MiuixTheme.colorScheme.onBackgroundVariant
            )
        }
    }

    @Composable
    fun CopyButton(visible: Boolean, onCopy: () -> Unit) {
        if (!visible) return
        TextButton(
            text = stringResource(R.string.action_copy),
            onClick = onCopy,
            modifier = Modifier.fillMaxWidth()
        )
    }

    /* ── Latency Matrix ───────────────────────────────────────────── */

    @Composable
    fun MatrixBlock(numCores: Int, data: IntArray, measured: IntArray) {
        val cs = MiuixTheme.colorScheme
        val dark = isSystemInDarkTheme()
        val pal = matrixPalette(dark)
        val pendingText = stringResource(R.string.cell_pending)
        val naText = stringResource(R.string.cell_na)
        val errText = stringResource(R.string.cell_err)

        val validValues = data.filterIndexed { i, v ->
            v > 0 && measured[i] == 1 && (i / numCores) != (i % numCores)
        }
        val minNs = validValues.minOrNull() ?: 0
        val maxNs = validValues.maxOrNull() ?: 1
        val naCount = measured.indices.count { i ->
            (i / numCores) != (i % numCores) && measured[i] == 1 && data[i] == VAL_NA
        }
        val description = if (validValues.isNotEmpty()) {
            stringResource(
                R.string.matrix_description,
                numCores,
                numCores,
                validValues.average().roundToInt(),
                minNs,
                maxNs
            )
        } else {
            stringResource(R.string.matrix_title)
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            insideMargin = PaddingValues(18.dp),
            colors = appCardColors()
        ) {
            Text(
                text = stringResource(R.string.matrix_title),
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                color = cs.onSurface
            )
            Text(
                text = stringResource(R.string.matrix_subtitle),
                fontSize = 12.sp,
                color = cs.onBackgroundVariant
            )
            Spacer(Modifier.height(12.dp))

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) { contentDescription = description },
                contentAlignment = Alignment.Center
            ) {
                /* Tablet-aware: the grid keeps a readable cell size and stays
                   centred instead of being stretched to the full pane width. */
                val cell: Dp = minOf((maxWidth - 8.dp) / (numCores + 1), 54.dp)

                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(cs.surfaceVariant)
                        .padding(5.dp)
                ) {
                    /* Header row */
                    Row {
                        Box(Modifier.size(cell), contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(R.string.matrix_corner),
                                fontSize = 8.sp,
                                lineHeight = 9.sp,
                                fontFamily = FontFamily.Monospace,
                                color = cs.onBackgroundVariant,
                                textAlign = TextAlign.Center,
                                maxLines = 2
                            )
                        }
                        for (dst in 0 until numCores) {
                            Box(Modifier.size(cell), contentAlignment = Alignment.Center) {
                                Text(
                                    text = "C$dst",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = cs.onSurface
                                )
                            }
                        }
                    }

                    /* Data rows */
                    for (src in 0 until numCores) {
                        Row {
                            Box(Modifier.size(cell), contentAlignment = Alignment.Center) {
                                Text(
                                    text = "C$src",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = cs.onSurface
                                )
                            }
                            for (dst in 0 until numCores) {
                                val idx = src * numCores + dst
                                val isDone = measured[idx] == 1
                                val isDiag = src == dst
                                val ns = data[idx]
                                val display = when {
                                    isDiag -> "-"
                                    !isDone -> pendingText
                                    ns == VAL_NA -> naText
                                    ns > 0 -> "$ns"
                                    else -> errText
                                }
                                val bg = when {
                                    isDiag -> pal.diag
                                    !isDone -> pal.empty
                                    ns == VAL_NA -> pal.na
                                    ns > 0 -> latencyColor(ns, minNs, maxNs)
                                    else -> pal.err
                                }
                                /* 浅色模式下空/对角/N/A 是浅底，白字会看不见，
                                   按底色亮度决定字色。 */
                                val fg = if (bg.luminance() > 0.55f) Color(0xFF1B1E22) else Color.White

                                Box(
                                    modifier = Modifier
                                        .size(cell)
                                        .padding(1.5.dp)
                                        .background(bg, RoundedCornerShape(5.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = display,
                                        /* 小屏 + 多核时格子里还要塞得下 4 位数。 */
                                        fontSize = maxOf(9f, cell.value / 5.2f).sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = fg,
                                        textAlign = TextAlign.Center,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            /* Legend — the swatches use the same ramp the cells do. */
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                LegendItem(RAMP_LOW, stringResource(R.string.legend_low))
                LegendItem(RAMP_MID, stringResource(R.string.legend_med))
                LegendItem(RAMP_HIGH, stringResource(R.string.legend_high))
                LegendItem(pal.diag, stringResource(R.string.legend_diag))
                LegendItem(pal.na, stringResource(R.string.legend_na))
            }

            /* Summary — the diagonal is a floor, not a data point. */
            if (validValues.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = cs.dividerLine)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    StatItem(stringResource(R.string.stat_avg), "%.0f ns".format(validValues.average()))
                    StatItem(stringResource(R.string.stat_min), "${validValues.min()} ns")
                    StatItem(stringResource(R.string.stat_max), "${validValues.max()} ns")
                    if (naCount > 0) StatItem(stringResource(R.string.stat_na), "$naCount")
                }
            }
        }
    }

    @Composable
    fun StatItem(label: String, value: String) {
        val cs = MiuixTheme.colorScheme
        Column {
            Text(label, fontSize = 11.sp, color = cs.onBackgroundVariant)
            Text(
                value,
                fontSize = 15.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                color = cs.onSurface
            )
        }
    }

    @Composable
    fun LegendItem(color: Color, label: String) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(14.dp)
                    .background(color, RoundedCornerShape(4.dp))
                    .border(0.5.dp, MiuixTheme.colorScheme.dividerLine, RoundedCornerShape(4.dp))
            )
            Spacer(Modifier.width(5.dp))
            Text(label, fontSize = 11.sp, color = MiuixTheme.colorScheme.onBackgroundVariant)
        }
    }

    /* ── Color helper ─────────────────────────────────────────────── */

    /* 空单元格 / 对角 / N-A / 出错的底色，跟随明暗主题，
       否则浅色模式下未测量的格子是一块块黑砖。 */
    private data class MatrixPalette(
        val empty: Color,
        val diag: Color,
        val na: Color,
        val err: Color
    )

    private fun matrixPalette(dark: Boolean): MatrixPalette = if (dark) {
        MatrixPalette(
            empty = Color(0xFF3A3F44),
            diag = Color(0xFF37474F),
            na = Color(0xFF455A64),
            err = Color(0xFF424242)
        )
    } else {
        MatrixPalette(
            empty = Color(0xFFE9ECF2),
            diag = Color(0xFFDCE1E9),
            na = Color(0xFFC6CDDA),
            err = Color(0xFFE7BEBE)
        )
    }

    private fun latencyColor(ns: Int, minNs: Int, maxNs: Int): Color {
        if (ns <= 0) return Color(0xFF424242)
        val range = (maxNs - minNs).coerceAtLeast(1)
        val t = ((ns - minNs).toDouble() / range).coerceIn(0.0, 1.0)

        return when {
            t < 0.5 -> {
                val s = t * 2
                Color(
                    red = (0x1B + (0xF9 - 0x1B) * s).toInt() / 255f,
                    green = (0x5E + (0xA8 - 0x5E) * s).toInt() / 255f,
                    blue = (0x20 + (0x25 - 0x20) * s).toInt() / 255f
                )
            }
            else -> {
                val s = (t - 0.5) * 2
                Color(
                    red = (0xF9 + (0xB7 - 0xF9) * s).toInt() / 255f,
                    green = (0xA8 + (0x1C - 0xA8) * s).toInt() / 255f,
                    blue = (0x25 + (0x1C - 0x25) * s).toInt() / 255f
                )
            }
        }
    }
}
