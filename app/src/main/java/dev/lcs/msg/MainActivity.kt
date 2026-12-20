package dev.lcs.msg

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Divider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Surface
import dev.lcs.msg.data.AppLock
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.lcs.msg.crypto.EnvCheck
import dev.lcs.msg.crypto.Identity
import dev.lcs.msg.crypto.Integrity
import dev.lcs.msg.crypto.QrCodec
import dev.lcs.msg.crypto.b64
import dev.lcs.msg.crypto.SafetyNumber
import dev.lcs.msg.data.Contact
import dev.lcs.msg.data.ImageBox
import dev.lcs.msg.data.Msg
import dev.lcs.msg.data.Repo
import dev.lcs.msg.net.Blob
import dev.lcs.msg.service.MsgService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private val LcsLight = androidx.compose.material3.lightColorScheme(
    primary = Color(0xFF3560D8),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE5FF),
    onPrimaryContainer = Color(0xFF10204A),
    background = Color(0xFFF7F8FA),
    onBackground = Color(0xFF121722),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF121722),
    surfaceVariant = Color(0xFFEDEFF4),
    onSurfaceVariant = Color(0xFF4A5468),
    outline = Color(0xFF7A869C),
    error = Color(0xFFB3261E),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410E0B),
)

private val LcsColors = darkColorScheme(
    primary = Color(0xFF7C9CFF),
    onPrimary = Color(0xFF0A0E1A),
    primaryContainer = Color(0xFF243A6B),
    onPrimaryContainer = Color(0xFFDCE5FF),
    secondary = Color(0xFF9BB0D8),
    onSecondary = Color(0xFF101725),
    background = Color(0xFF070A10),
    onBackground = Color(0xFFE3E8F2),
    surface = Color(0xFF0E1219),
    onSurface = Color(0xFFE3E8F2),
    surfaceVariant = Color(0xFF161C27),
    onSurfaceVariant = Color(0xFFA8B3C7),
    outline = Color(0xFF8B97AD),
    error = Color(0xFFFF6B6B),
    errorContainer = Color(0xFF4A1F1F),
    onErrorContainer = Color(0xFFFFD9D9),
)

private fun fmtTime(ts: Long): String {
    if (ts <= 0L) return ""
    val c = java.util.Calendar.getInstance().apply { timeInMillis = ts }
    val n = java.util.Calendar.getInstance()
    val sameDay = c.get(java.util.Calendar.YEAR) == n.get(java.util.Calendar.YEAR) &&
        c.get(java.util.Calendar.DAY_OF_YEAR) == n.get(java.util.Calendar.DAY_OF_YEAR)
    val pattern = if (sameDay) "HH:mm" else "MM-dd HH:mm"
    return java.text.SimpleDateFormat(pattern, Locale.getDefault()).format(java.util.Date(ts))
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.outline,
        modifier = Modifier.padding(start = 6.dp, top = 8.dp, bottom = 2.dp)
    )
}

@Composable
private fun SettingRow(text: String, danger: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text,
            fontSize = 14.sp,
            color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun AvatarBox(cid: String, name: String, size: Dp = 40.dp, repo: Repo) {
    // 头像更新时 repo.bumpUi() 会让版本号变化，这里跟着重算
    val realCid = if (cid == "me") repo.myAvatarCid() else cid
    val av = remember(realCid, repo.uiVersion) {
        repo.loadAvatar(realCid) ?: repo.loadThumb(realCid)
    }
    val bmp = remember(av) {
        av?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
    }
    Box(
        Modifier.size(size).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        if (bmp != null) {
            Image(bmp.asImageBitmap(), null, Modifier.size(size).clip(CircleShape))
        } else {
            Text(
                if (name.isNotEmpty()) name.take(1) else "?",
                fontSize = (size.value / 2.4f).sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

class MainActivity : ComponentActivity() {

    companion object {
        /** 设置密码后置位，让顶层重新判断是否需要锁屏。 */
        @Volatile
        var lockRecheck = false

        /** 进入后台的时刻；回到前台时据此判断是否要重新上锁。 */
        @Volatile
        private var backgroundAt = 0L

        /** 立即锁：只要离开前台就要求重新输密码。 */
        private const val RELOCK_AFTER_MS = 60_000L

        /** 正在调用系统选择器（相册/扫码）时不锁，否则选完回来没法用。 */
        @Volatile
        var picking = false
    }

    /** Android 13+ 首次启动请求通知权限。 */
    private fun requestNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val perm = android.Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        runCatching {
            requestPermissions(arrayOf(perm), 1001)
        }
    }

    /**
     * 后台线程的未捕获异常不再让整个进程退出。
     * 加锁后大量解密失败发生在 Dispatchers.IO 上，一次异常就闪退的代价太大。
     */
    /** 仅 DEBUG：自动验证加锁/解锁/应急/冷启动状态机。 */
    private fun runLockSelfTest() {
        val repo = Repo.get(this)
        val T = "LCSTEST"
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                android.util.Log.i(T, "=== 加锁自检开始 ===")

                // 先清干净，保证从零开始
                AppLock.lock()
                runCatching { AppLock.disable(repo, "8492") }
                AppLock.lock()
                android.util.Log.i(T, "1 初始 isEnabled=${AppLock.isEnabled(repo)} 应为 false")

                // 设置密码
                val okSetup = AppLock.setup(repo, "8492", "1111")
                android.util.Log.i(T, "2 setup=$okSetup 应为 true")

                // 设置后应立刻是「锁定」状态
                AppLock.lock()
                android.util.Log.i(
                    T,
                    "3 设置后 isEnabled=${AppLock.isEnabled(repo)} isUnlocked=${AppLock.isUnlocked()} 应为 true/false"
                )

                // 未解锁时读数据应为空
                android.util.Log.i(T, "4 未解锁 contacts=${repo.contacts().size} groups=${repo.groups().size} 应为 0/0")

                // 错误密码
                android.util.Log.i(T, "5 错误密码 unlock=${AppLock.unlock(repo, "0000")} 应为 false")
                android.util.Log.i(T, "6 失败后仍未解锁 isUnlocked=${AppLock.isUnlocked()} 应为 false")

                // 正常密码
                val ok1 = AppLock.unlock(repo, "8492")
                android.util.Log.i(
                    T,
                    "7 正常密码 unlock=$ok1 应急=${AppLock.isDuress()} 应为 true/false"
                )

                // 应急密码
                AppLock.lock()
                val ok2 = AppLock.unlock(repo, "1111")
                android.util.Log.i(
                    T,
                    "8 应急密码 unlock=$ok2 应急=${AppLock.isDuress()} 应为 true/true"
                )
                android.util.Log.i(
                    T,
                    "9 应急模式下 isUnlocked=${AppLock.isUnlocked()} 应为 false（不启动服务）"
                )

                // 取消密码
                AppLock.lock()
                val okDis = AppLock.disable(repo, "8492")
                AppLock.lock()
                android.util.Log.i(
                    T,
                    "10 disable=$okDis isEnabled=${AppLock.isEnabled(repo)} 应为 true/false"
                )

                android.util.Log.i(T, "=== 加锁自检结束 ===")
            }.onFailure {
                android.util.Log.e(T, "自检异常：${it.javaClass.simpleName} ${it.message}", it)
            }
        }
    }

    private fun installCrashGuard() {
        val def = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            val bg = t.name.contains("DefaultDispatcher") ||
                t.name.contains("pool") || t.name.contains("OkHttp")
            android.util.Log.e("LCSCRASH", "未捕获：${t.name} ${e.javaClass.simpleName}: ${e.message}", e)
            // 一律吞掉：闪退对用户是灾难，宁可停在一个可用的界面上
            return@setDefaultUncaughtExceptionHandler
        }
    }

    override fun onStop() {
        super.onStop()
        backgroundAt = System.currentTimeMillis()
    }

    override fun onResume() {
        super.onResume()
        // 从系统选择器回来：不算真正的离开，清掉后台时间
        if (picking) {
            picking = false
            backgroundAt = 0L
        }
    }

    override fun onStart() {
        super.onStart()
        val at = backgroundAt
        if (at > 0L && System.currentTimeMillis() - at > RELOCK_AFTER_MS) {
            // 后台待久了：丢掉内存里的会话密钥，强制回锁屏
            AppLock.lock()
            lockRecheck = true
        }
        backgroundAt = 0L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashGuard()
        requestNotificationPermission()
        super.onCreate(savedInstanceState)
        // 防截屏与录屏
        // 截屏开关交给用户：默认允许，关掉后加 FLAG_SECURE
        runCatching {
            if (!Repo.get(this).allowScreenshot()) {
                window.setFlags(
                    android.view.WindowManager.LayoutParams.FLAG_SECURE,
                    android.view.WindowManager.LayoutParams.FLAG_SECURE
                )
            }
        }
        if (!BuildConfig.DEBUG && !Integrity.check(this)) {
            val d = android.app.AlertDialog.Builder(this)
                .setTitle("完整性校验失败")
                .setMessage("安装包已被修改，拒绝启动。")
                .setPositiveButton("退出") { _, _ -> finish() }
                .setCancelable(false)
                .create()
            d.show()
            return
        }
        // 锁着（已设密码但本次还没解锁）时不要启动后台服务：
        // 此身份是临时占位，任何收发都会用错密钥。
        val lockedNow = runCatching { Repo.get(this).let { r ->
            AppLock.isEnabled(r) && !AppLock.isUnlocked()
        } }.getOrDefault(false)
        if (!lockedNow) {
            if (BuildConfig.DEBUG) {
            when (intent?.getStringExtra("selftest")) {
                "lock" -> runLockSelfTest()
                "lockonly" -> {
                    val r = Repo.get(this)
                    AppLock.lock()
                    val ok = AppLock.setup(r, "8492", "1111")
                    android.util.Log.i("LCSTEST", "lockonly setup=$ok，接下来冷启动应出现锁屏")
                    finish()
                    return
                }
            }
        }
        runCatching { MsgService.start(this) }
        }
        setContent {
            val repo0 = Repo.get(this)
            // 启动锁：已启用且未解锁时，先停在密码页
            var lockTick by remember { mutableStateOf(0) }
            var resumeTick by remember { mutableStateOf(0) }
            val lifeOwner = this@MainActivity
            androidx.compose.runtime.DisposableEffect(lifeOwner) {
                val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
                    if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) resumeTick++
                }
                lifeOwner.lifecycle.addObserver(obs)
                onDispose { lifeOwner.lifecycle.removeObserver(obs) }
            }
            LaunchedEffect(Unit) {
                while (true) {
                    kotlinx.coroutines.delay(1_000)
                    if (MainActivity.lockRecheck) {
                        MainActivity.lockRecheck = false
                        lockTick++
                    }
                }
            }
            // 应急模式：只给一个干净的空界面，绝不进入 HomeScreen
            if (AppLock.isDuress()) {
                MaterialTheme(colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) LcsColors else LcsLight) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column(
                            Modifier.fillMaxSize().padding(32.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("Relay", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(12.dp))
                            Text(
                                "还没有联系人",
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                return@setContent
            }

            var uiTheme by remember { mutableStateOf(repo0.uiTheme()) }
            val dark0 = when (uiTheme) {
                "light" -> false
                "dark" -> true
                else -> androidx.compose.foundation.isSystemInDarkTheme()
            }
            val scheme0 = if (dark0) LcsColors else LcsLight

            // 每次回到前台都要重新判定：onStart 里可能已经把 master 清掉了
            // 应急模式解锁后 isUnlocked() 仍是 false（不启动服务），
            // 但 UI 必须放行，否则会无限弹回锁屏。
            var duressAccepted by remember { mutableStateOf(false) }
            var needUnlock by remember(lockTick, uiTheme, resumeTick, duressAccepted) {
                mutableStateOf(
                    !duressAccepted && AppLock.isEnabled(repo0) && !AppLock.isUnlocked()
                )
            }
            if (needUnlock) {
                // 锁屏也用当前深浅配色，和设置里保持一致
                MaterialTheme(colorScheme = scheme0) {
                    LockScreen(
                        repo0,
                        onWiped = {
                            // 清理完成后重启进程，用户看到的是全新安装
                            android.os.Process.killProcess(android.os.Process.myPid())
                        }
                    ) {
                        needUnlock = false
                        if (AppLock.isDuress()) {
                            duressAccepted = true
                        } else {
                            // 正常解锁：数据现在可读了，让界面和服务都重新开始
                            repo0.bumpUi()
                            lockRecheck = true
                            runCatching { MsgService.start(this@MainActivity) }
                        }
                    }
                }
                return@setContent
            }
            // 开屏：图形弹性放大 + 轻微回弹，结束后淡出
            var splash by remember { mutableStateOf(true) }
            val scale = remember { androidx.compose.animation.core.Animatable(0.22f) }
            val alpha by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (splash) 1f else 0f,
                animationSpec = androidx.compose.animation.core.tween(420),
                label = "splashAlpha"
            )
            val view = androidx.compose.ui.platform.LocalView.current
            LaunchedEffect(Unit) {
                // 等系统启动画面（Android 12+ 的静止图标）退出，否则动画被它盖住
                kotlinx.coroutines.delay(380)
                runCatching {
                    scale.animateTo(
                        1f,
                        androidx.compose.animation.core.spring(
                            dampingRatio = 0.30f,
                            stiffness = androidx.compose.animation.core.Spring.StiffnessLow
                        )
                    )
                }
                // 落定瞬间给一次触感反馈，做出「弹到位」的手感
                runCatching {
                    view.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                }
                kotlinx.coroutines.delay(1_100)
                splash = false
            }
            val dark = when (uiTheme) {
                "light" -> false
                "dark" -> true
                else -> androidx.compose.foundation.isSystemInDarkTheme()
            }
            val scheme = if (dark) LcsColors else LcsLight
            MaterialTheme(colorScheme = scheme) {
                androidx.compose.material3.Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxSize()
                ) {
                    LcsApp(this, uiTheme) { v ->
                        Repo.get(this).setUiTheme(v)
                        uiTheme = v
                    }
                    if (alpha > 0.01f) {
                        Box(
                            Modifier.fillMaxSize()
                                .background(MaterialTheme.colorScheme.background.copy(alpha = alpha)),
                            contentAlignment = Alignment.Center
                        ) {
                            androidx.compose.foundation.Canvas(
                                Modifier.size(132.dp).graphicsLayer {
                                    scaleX = scale.value
                                    scaleY = scale.value
                                }
                            ) {
                                val w = size.width; val h = size.height
                                val p0 = Offset(w * 0.30f, h * 0.68f)
                                val p1 = Offset(w * 0.50f, h * 0.37f)
                                val p2 = Offset(w * 0.70f, h * 0.68f)
                                val lw = w * 0.028f
                                val col = if (dark) {
                                    androidx.compose.ui.graphics.Color(0xFFEAF0FF)
                                } else {
                                    androidx.compose.ui.graphics.Color(0xFF141A24)
                                }
                                drawLine(col, p0, p1, strokeWidth = lw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                                drawLine(col, p1, p2, strokeWidth = lw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                                drawCircle(col, w * 0.043f, p0)
                                drawCircle(col, w * 0.043f, p2)
                                drawCircle(col, w * 0.068f, p1)
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LcsApp(ctx: Context, uiTheme: String, onUiTheme: (String) -> Unit) {
    val repo = remember { Repo.get(ctx) }
    val me = remember { Identity.get(ctx) }
    val scope = rememberCoroutineScope()

    var contacts by remember { mutableStateOf<List<Contact>>(emptyList()) }
    // 读一次版本号：确认状态/头像变化时驱动整个首页重组
    val uiVer = repo.uiVersion
    var pending by remember { mutableStateOf<List<Repo.PendingReq>>(emptyList()) }
    var outgoing by remember { mutableStateOf<List<Repo.OutReq>>(emptyList()) }
    var groups by remember { mutableStateOf<List<Repo.Group>>(emptyList()) }
    var current by remember { mutableStateOf<Contact?>(null) }
    var curGroup by remember { mutableStateOf<Repo.Group?>(null) }


    LaunchedEffect(Unit) {
        while (true) {
            runCatching { repo.contacts().filterNot { it.groupOnly } }
                .onSuccess { contacts = it }
            runCatching { repo.pendingRequests() }.onSuccess { pending = it }
            runCatching { repo.outgoingRequests() }.onSuccess { outgoing = it }
            runCatching { repo.groups() }.onSuccess { groups = it }
            delay(2_000)
        }
    }

    // 群主转让通知：任何界面都弹一次
    var ownerNotice by remember { mutableStateOf<String?>(null) }
    var kickNotice by remember { mutableStateOf<String?>(null) }
    var childNotice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            repo.pendingTransferNotice?.let { msg ->
                ownerNotice = msg
                repo.pendingTransferNotice = null
            }
            repo.pendingKickNotice?.let { msg ->
                kickNotice = msg
                repo.pendingKickNotice = null
            }
            repo.pendingMuteNotice?.let { msg ->
                childNotice = msg
                repo.pendingMuteNotice = null
            }
            repo.pendingJoinNotice?.let { msg ->
                childNotice = msg
                repo.pendingJoinNotice = null
            }
            repo.groupApprovedNotice?.let { msg ->
                childNotice = msg
                repo.groupApprovedNotice = null
            }
            repo.groupRejectedNotice?.let { msg ->
                childNotice = msg
                repo.groupRejectedNotice = null
            }
            repo.pendingDeleteNotice?.let { msg ->
                childNotice = msg
                repo.pendingDeleteNotice = null
            }
            delay(1_500L)
        }
    }
    childNotice?.let { msg ->
        AlertDialog(
            onDismissRequest = { childNotice = null },
            title = { Text("联系人变动") },
            text = { Text(msg, fontSize = 13.sp) },
            confirmButton = { TextButton(onClick = { childNotice = null }) { Text("知道了") } }
        )
    }
    kickNotice?.let { msg ->
        AlertDialog(
            onDismissRequest = { kickNotice = null },
            title = { Text("已离开群聊") },
            text = { Text(msg, fontSize = 13.sp) },
            confirmButton = { TextButton(onClick = { kickNotice = null }) { Text("知道了") } }
        )
    }
    ownerNotice?.let { msg ->
        AlertDialog(
            onDismissRequest = { ownerNotice = null },
            title = { Text("群主变更") },
            text = { Text(msg, fontSize = 13.sp) },
            confirmButton = {
                TextButton(onClick = { ownerNotice = null }) { Text("知道了") }
            }
        )
    }

    val cur = current
    val cg = curGroup
    BackHandler(enabled = cur != null || cg != null) {
        if (cur != null) current = null else curGroup = null
    }


    if (cg != null) {
        GroupScreen(ctx, repo, me, cg) { curGroup = null }
        return
    }
    if (cur != null) {
        ChatScreen(ctx, repo, me, cur) { current = null }
        return
    }
    HomeScreen(ctx, repo, me, contacts, pending, outgoing, groups, uiTheme, onUiTheme, { current = it }, { curGroup = it }, scope)
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(
    ctx: Context,
    repo: Repo,
    me: Identity,
    contacts: List<Contact>,
    pending: List<Repo.PendingReq>,
    outgoing: List<Repo.OutReq>,
    groups: List<Repo.Group>,
    uiTheme: String,
    onUiTheme: (String) -> Unit,
    onOpen: (Contact) -> Unit,
    onOpenGroup: (Repo.Group) -> Unit,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    val myNameNow = repo.myName()
    val myInvite = remember(myNameNow) { me.invite(myNameNow) }
    val env = remember { EnvCheck.inspect() }

    var status by remember { mutableStateOf("") }
    var inviteInput by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(false) }
    var showQr by remember { mutableStateOf(false) }
    var showInviteCode by remember { mutableStateOf(false) }
    var showMyName by remember { mutableStateOf(false) }
    var showServer by remember { mutableStateOf(false) }
    var showCreateGroup by remember { mutableStateOf(false) }
    var confirmWipeAll by remember { mutableStateOf(false) }
    var longPressContact by remember { mutableStateOf<Contact?>(null) }
    var longPressGroup by remember { mutableStateOf<Repo.Group?>(null) }
    var presenceOn by remember { mutableStateOf(repo.presenceEnabled()) }
    var mqttUp by remember { mutableStateOf(repo.mqtt.isConnected()) }
    var lastRx by remember { mutableStateOf(repo.kvGetLong("net.rx")) }

    var generatedCode by remember { mutableStateOf("") }
    var redeemInput by remember { mutableStateOf("") }
    var icMsg by remember { mutableStateOf("") }
    var icBusy by remember { mutableStateOf(false) }
    var inviteHours by remember { mutableStateOf(6) }
    var oneShot by remember { mutableStateOf(false) }
    var myNameInput by remember { mutableStateOf(repo.myName()) }
    var serverInput by remember { mutableStateOf("") }
    var groupNameInput by remember { mutableStateOf("") }
    var groupPicked by remember { mutableStateOf<Set<String>>(emptySet()) }
    var verifyPrompt by remember { mutableStateOf<Contact?>(null) }

    var lastScan by remember { mutableStateOf("") }
    var lastScanAt by remember { mutableStateOf(0L) }

    LaunchedEffect(Unit) {
        while (true) {
            mqttUp = runCatching { repo.mqtt.isConnected() }.getOrDefault(false)
            lastRx = runCatching { repo.kvGetLong("net.rx") }.getOrDefault(0L)
            delay(5_000L)
        }
    }

    var avatarPick by remember { mutableStateOf(false) }
    var cropBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var showProfile by remember { mutableStateOf(false) }
    var showChatPanel by remember { mutableStateOf(false) }
    var showCheck by remember { mutableStateOf(false) }
    var showLockSetup by remember { mutableStateOf(false) }
    var showLockDisable by remember { mutableStateOf(false) }
    var checkResult by remember { mutableStateOf("") }
    var avatarMenu by remember { mutableStateOf(false) }
    val avatarPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: return@runCatching false
                    val bmp = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size)
                        ?: return@runCatching false
                    // 交给裁剪界面：用户可以缩放和拖动，确定后才真正保存
                    cropBitmap = bmp
                    true
                }.getOrDefault(false)
            }
            if (!ok) {
                status = "头像处理失败"
                return@launch
            }
            status = "头像已更新，正在同步给联系人…"
            val n = repo.shareMyAvatar()
            status = "头像已同步给 $n 位联系人"
        }
    }
    LaunchedEffect(avatarPick) {
        if (avatarPick) {
            avatarPick = false
            avatarPicker.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
    }

    if (showLockDisable) {
        var pass by remember { mutableStateOf("") }
        var err by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showLockDisable = false },
            title = { Text("取消启动密码") },
            text = {
                Column {
                    Text("输入当前密码确认。取消后数据保持原样，下次启动不再要求密码。",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = pass, onValueChange = { pass = it }, singleLine = true,
                        label = { Text("当前密码") },
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (err.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(err, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val ok = AppLock.disable(repo, pass)
                    if (ok) { showLockDisable = false; status = "启动密码已取消" }
                    else err = "密码错误"
                }) { Text("确认取消") }
            },
            dismissButton = { TextButton(onClick = { showLockDisable = false }) { Text("返回") } }
        )
    }
    if (showLockSetup) {
        LockSetupDialog(repo) { showLockSetup = false }
    }

    if (showCheck) {
        AlertDialog(
            onDismissRequest = { showCheck = false },
            title = { Text("自检结果") },
            text = {
                Text(
                    checkResult,
                    fontSize = 10.sp,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                )
            },
            confirmButton = { TextButton(onClick = { showCheck = false }) { Text("关闭") } }
        )
    }

    if (showProfile) {
        val myUid = remember { b64(me.identityKey().serialize()) }
        var myAv by remember { mutableStateOf(repo.loadAvatar(myUid)) }
        val myBmp = remember(myAv) {
            myAv?.let { runCatching { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
        }
        Dialog(onDismissRequest = { showProfile = false }) {
            Column(
                Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // 头像在最上面，点击弹菜单
                Box {
                    Box(
                        Modifier.size(96.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer)
                            .clickable { avatarMenu = true },
                        contentAlignment = Alignment.Center
                    ) {
                        if (myBmp != null) {
                            Image(myBmp.asImageBitmap(), null, Modifier.size(96.dp).clip(CircleShape))
                        } else {
                            Text(
                                repo.myName().take(1).ifEmpty { "我" },
                                fontSize = 34.sp,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                    DropdownMenu(expanded = avatarMenu, onDismissRequest = { avatarMenu = false }) {
                        DropdownMenuItem(text = { Text("更换头像") }, onClick = {
                            avatarMenu = false; showProfile = false; avatarPick = true
                        })
                        DropdownMenuItem(text = { Text("保存头像") }, onClick = {
                            avatarMenu = false
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val src = repo.loadAvatar(myUid) ?: return@runCatching false
                                        val bmp = android.graphics.BitmapFactory
                                            .decodeByteArray(src, 0, src.size) ?: return@runCatching false
                                        val name = "relay-avatar-${System.currentTimeMillis()}.jpg"
                                        val values = android.content.ContentValues().apply {
                                            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                                            put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                                            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Relay")
                                        }
                                        val uri = ctx.contentResolver.insert(
                                            android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                                        ) ?: return@runCatching false
                                        ctx.contentResolver.openOutputStream(uri)?.use {
                                            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it)
                                        }
                                        true
                                    }.getOrDefault(false)
                                }
                                status = if (ok) "头像已保存到相册 Pictures/Relay" else "保存失败（还没有头像？）"
                                showProfile = false
                            }
                        })
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    repo.myName().ifEmpty { "未设置昵称" },
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    "点击头像可更换或保存",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.outline
                )
                Spacer(Modifier.height(16.dp))
                Divider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                Spacer(Modifier.height(10.dp))
                SettingRow("修改昵称") {
                    myNameInput = repo.myName(); showMyName = true; showProfile = false
                }
                SettingRow("复制邀请串") {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("invite", myInvite))
                    status = "已复制"; showProfile = false
                }
                SettingRow("显示二维码") { showQr = true; showProfile = false }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { showProfile = false }) { Text("关闭") }
            }
        }
    }

    cropBitmap?.let { src ->
        AvatarCropDialog(
            source = src,
            onCancel = { cropBitmap = null },
            onConfirm = { cropped ->
                cropBitmap = null
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching {
                            val scaled = android.graphics.Bitmap.createScaledBitmap(cropped, 128, 128, true)
                            val out = java.io.ByteArrayOutputStream()
                            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 60, out)
                            val jpeg = out.toByteArray()
                            repo.saveAvatar(b64(me.identityKey().serialize()), jpeg)
                            android.util.Log.i("LCSUI", "头像已存 ${jpeg.size}B")
                            true
                        }.getOrDefault(false)
                    }
                    if (!ok) { status = "头像保存失败"; return@launch }
                    status = "头像已更新，正在同步…"
                    val n = repo.shareAvatarFast()
                    status = if (n > 0) "头像已更新（对方 10 分钟内可见）" else "头像已保存，同步稍后进行"
                }
            }
        )
    }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents
        val now = System.currentTimeMillis()
        if (text.isNullOrBlank()) {
            status = "未扫描到内容"
        } else if (text == lastScan && now - lastScanAt < 5_000L) {
            status = "刚刚已处理过同一个二维码"
        } else {
            lastScan = text
            lastScanAt = now
            scope.launch {
                status = "处理中…"
                val done = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                    runCatching {
                        val r = repo.addByQr(text)
                        status = if (r.requestSent) "已添加并通知对方" else "已添加（通知未送达）"
                        verifyPrompt = r.contact
                    }.onFailure { status = "无效二维码" }
                }
                if (done == null) status = "超时：中继无响应"
            }
        }
    }

    val camLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { ok ->
        if (ok) {
            MainActivity.picking = true
            runCatching { scanner.launch(com.journeyapps.barcodescanner.ScanOptions().apply {
                                            setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
                                            setPrompt("对准 Relay 二维码")
                                            setBeepEnabled(false)
                                            setOrientationLocked(false)
                                        }) }
                .onFailure { status = "无法打开扫码：${it.message}" }
        } else {
            status = "需要相机权限才能扫码"
        }
    }

    if (showChatPanel) {
        Dialog(onDismissRequest = { showChatPanel = false }) {
            Column(
                Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                    .padding(18.dp)
            ) {
                Text("聊天", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(12.dp))

                // 粘贴邀请串 / 8 位邀请码
                OutlinedTextField(
                    value = inviteInput,
                    onValueChange = { inviteInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("邀请串或 8 位邀请码", fontSize = 12.sp) },
                    singleLine = false,
                    maxLines = 3,
                    shape = RoundedCornerShape(12.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp)
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            showChatPanel = false
                            val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                                ctx, android.Manifest.permission.CAMERA
                            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                            if (!granted) {
                                camLauncher.launch(android.Manifest.permission.CAMERA)
                            } else {
                                runCatching {
                                    MainActivity.picking = true
                                    scanner.launch(
                                        com.journeyapps.barcodescanner.ScanOptions().apply {
                                            setDesiredBarcodeFormats(
                                                com.journeyapps.barcodescanner.ScanOptions.QR_CODE
                                            )
                                            setPrompt("对准 Relay 二维码")
                                            setBeepEnabled(false)
                                            setOrientationLocked(false)
                                        }
                                    )
                                }.onFailure { status = "无法打开扫码：${it.message}" }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(11.dp)
                    ) { Text("扫码", fontSize = 12.sp) }
                    Button(
                        onClick = {
                            val t = inviteInput.trim()
                            if (t.isEmpty()) { status = "请输入邀请串或邀请码"; return@Button }
                            scope.launch {
                                val r = runCatching {
                                    if (t.length == 8 && t.all { it.isLetterOrDigit() }) {
                                        // 8 位码可能是「好友邀请码」也可能是「群邀请码」
                                        val asFriend = runCatching { repo.redeemInviteCode(t) }.getOrNull()
                                        if (asFriend == null) {
                                            // 群码：只发申请，等群主同意
                                            repo.requestJoinByCode(t).getOrThrow()
                                            throw IllegalStateException("已申请加入，等待群主同意")
                                        }
                                        asFriend
                                    } else {
                                        repo.addByQr(t)
                                    }
                                }
                                status = r.fold(
                                    { "已添加 ${repo.displayName(it.contact)}" },
                                    { "失败：${it.message}" }
                                )
                                if (r.isSuccess) { inviteInput = ""; showChatPanel = false }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(11.dp)
                    ) { Text("添加", fontSize = 12.sp) }
                }

                Spacer(Modifier.height(14.dp))
                Divider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                Spacer(Modifier.height(6.dp))

                SettingRow("我的资料") { showChatPanel = false; showProfile = true }
                SettingRow("邀请码（限时可分享）") {
                    generatedCode = ""; redeemInput = ""; icMsg = ""
                    showChatPanel = false; showInviteCode = true
                }
                SettingRow("创建群聊") { showChatPanel = false; showCreateGroup = true }
                Spacer(Modifier.height(6.dp))
                TextButton(
                    onClick = { showChatPanel = false },
                    modifier = Modifier.align(Alignment.End)
                ) { Text("关闭", fontSize = 12.sp) }
            }
        }
    }


    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 10.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Relay", fontSize = 21.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            val rxFresh = lastRx > 0 && System.currentTimeMillis() - lastRx < 900_000L
            val light = when (uiTheme) {
                "light" -> true
                "dark" -> false
                else -> !androidx.compose.foundation.isSystemInDarkTheme()
            }
            val chipColor = when {
                mqttUp -> if (light) Color(0xFF1B8A3C) else Color(0xFF35C759)
                rxFresh -> if (light) Color(0xFF2C63C8) else Color(0xFF4C8DFF)
                else -> MaterialTheme.colorScheme.outline
            }
            val chipBg = when {
                mqttUp -> if (light) Color(0x141B8A3C) else Color(0x2435C759)
                rxFresh -> if (light) Color(0x142C63C8) else Color(0x244C8DFF)
                else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.12f)
            }
            Row(
                Modifier.background(chipBg, RoundedCornerShape(20.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(6.dp).background(chipColor, CircleShape))
                Spacer(Modifier.width(5.dp))
                Text(
                    when {
                        mqttUp -> "双通道"
                        rxFresh -> "仅 ntfy"
                        else -> "静默"
                    },
                    fontSize = 9.sp,
                    color = chipColor
                )
            }
            Spacer(Modifier.width(4.dp))
            TextButton(onClick = { showChatPanel = true }) {
                Text("聊天", fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }
            TextButton(onClick = { showSettings = true }) { Text("⚙", fontSize = 17.sp) }
        }
        Divider(
            thickness = 0.6.dp,
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.18f),
            modifier = Modifier.padding(horizontal = 14.dp)
        )

        // 未加入电池优化白名单时，后台长连接随时会被系统掐断
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        var battOk by remember { mutableStateOf(runCatching { pm.isIgnoringBatteryOptimizations(ctx.packageName) }.getOrDefault(true)) }
        // 从系统设置返回时重新检测
        val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current
        androidx.compose.runtime.DisposableEffect(lifecycle) {
            val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
                if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                    battOk = runCatching { pm.isIgnoringBatteryOptimizations(ctx.packageName) }.getOrDefault(true)
                }
            }
            lifecycle.lifecycle.addObserver(obs)
            onDispose { lifecycle.lifecycle.removeObserver(obs) }
        }
        var battDismissed by remember { mutableStateOf(repo.kvGetLong("ui.battdismiss") > 0L) }
        if (!battOk && !battDismissed) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f))
                    .clickable {
                        val pkgUri = android.net.Uri.parse("package:" + ctx.packageName)
                        val tries = listOf(
                            android.content.Intent(
                                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri),
                            android.content.Intent(
                                android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                            android.content.Intent(android.provider.Settings.ACTION_SETTINGS),
                        )
                        var ok = false
                        for (it0 in tries) {
                            it0.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            if (runCatching { ctx.startActivity(it0) }.isSuccess) { ok = true; break }
                        }
                        android.util.Log.i("LCSUI", "电池优化跳转=$ok")
                        scope.launch {
                            delay(3_000L)
                            battOk = runCatching { pm.isIgnoringBatteryOptimizations(ctx.packageName) }.getOrDefault(true)
                        }
                        if (!ok) status = "无法打开系统设置，请手动进入：设置 → 应用 → Relay → 省电策略 → 无限制"
                    }
                    .padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "后台可能被系统限制",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "长连接会被省电策略掐断，建议加入白名单",
                        fontSize = 9.sp,
                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.75f)
                    )
                }
                Text(
                    "去设置",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "✕",
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable {
                            repo.kvPutLong("ui.battdismiss", System.currentTimeMillis())
                            battDismissed = true
                        }
                        .padding(6.dp),
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.7f)
                )
            }
            Spacer(Modifier.height(4.dp))
        }

        if (env.risky) {
            Box(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp)
                    .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(8.dp))
                    .padding(8.dp)
            ) {
                Text(
                    "环境不安全：" + env.summary(),
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            Spacer(Modifier.height(6.dp))
        }

        val gInvites = remember(repo.uiVersion, contacts.size, status) { repo.groupInvites() }
        if (gInvites.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp)
                    .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                gInvites.forEach { inv ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "${inv.fromName} 邀请你加入「${inv.name}」",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                "${inv.members.size} 人",
                                fontSize = 9.sp,
                                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f)
                            )
                        }
                        TextButton(onClick = {
                            scope.launch {
                                repo.acceptGroupInvite(inv.gid)
                                    .onSuccess { status = "已加入「${it.name}」" }
                                    .onFailure { status = "加入失败：${it.message}" }
                            }
                        }) { Text("加入", fontSize = 11.sp) }
                        TextButton(onClick = {
                            repo.rejectGroupInvite(inv.gid)
                            status = "已忽略群邀请"
                        }) { Text("忽略", fontSize = 11.sp) }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }

        if (pending.isNotEmpty()) {
            var expanded by remember { mutableStateOf(false) }
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().clickable { expanded = !expanded },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "收到 ${pending.size} 则好友申请",
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Text(
                        if (expanded) "收起" else "展开",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (expanded) {
                    Spacer(Modifier.height(6.dp))
                    pending.forEach { req ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    req.name,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    req.uid.take(12) + "…",
                                    fontSize = 9.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.outline
                                )
                            }
                            TextButton(onClick = {
                                scope.launch {
                                    repo.acceptRequest(req.uid)
                                        .onSuccess { status = "已添加：${repo.displayName(it)}" }
                                        .onFailure { status = "添加失败：${it.message}" }
                                }
                            }) { Text("添加", fontSize = 11.sp) }
                            TextButton(onClick = {
                                repo.rejectRequest(req.uid)
                                status = "已忽略"
                            }) { Text("忽略", fontSize = 11.sp) }
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        if (outgoing.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
                    .padding(10.dp)
            ) {
                Text(
                    "${outgoing.size} 个请求等待对方接受",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                outgoing.forEach { o ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            o.name,
                            fontSize = 11.sp,
                            modifier = Modifier.weight(1f),
                            color = MaterialTheme.colorScheme.outline
                        )
                        TextButton(onClick = {
                            scope.launch {
                                val ok = repo.resendAddRequest(o.uid)
                                status = if (ok) "已重发请求" else "重发失败"
                            }
                        }) { Text("重发", fontSize = 10.sp) }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        if (status.isNotEmpty()) {
            Text(
                status,
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp),
                color = MaterialTheme.colorScheme.primary
            )
        }

        // 群主的待审申请：放在最显眼的位置
        val ownedPending = remember(repo.uiVersion) {
            repo.groups().filter { repo.isOwner(it) }
                .map { it to repo.pendingJoinRequests(it.gid) }
                .filter { it.second.isNotEmpty() }
        }
        if (ownedPending.isNotEmpty()) {
            Column(Modifier.padding(horizontal = 10.dp, vertical = 2.dp)) {
                ownedPending.forEach { (grp, reqs) ->
                    Row(
                        Modifier.fillMaxWidth()
                            .background(
                                MaterialTheme.colorScheme.primaryContainer,
                                RoundedCornerShape(8.dp)
                            )
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("👤+", fontSize = 14.sp)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text("「${grp.name}」有 ${reqs.size} 条入群申请", fontSize = 12.sp)
                            Text("进入群设置审批", fontSize = 9.sp,
                                color = MaterialTheme.colorScheme.outline)
                        }
                        TextButton(onClick = { onOpenGroup(grp) }) {
                            Text("去处理", fontSize = 11.sp)
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
        }

        if (groups.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("群聊", fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier.weight(1f).height(1.dp)
                        .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
                )
            }
        }

        // 入群申请状态：等待中 / 被拒绝
        val pendings = remember(repo.uiVersion) { repo.myPendingJoinList() }
        val rejecteds = remember(repo.uiVersion) { repo.myRejectedJoins() }
        if (pendings.isNotEmpty() || rejecteds.isNotEmpty()) {
            Column(Modifier.padding(horizontal = 10.dp, vertical = 2.dp)) {
                pendings.forEach { j ->
                    Row(
                        Modifier.fillMaxWidth()
                            .background(
                                MaterialTheme.colorScheme.surfaceVariant,
                                RoundedCornerShape(8.dp)
                            )
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("⏳", fontSize = 14.sp)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(j.name, fontSize = 12.sp)
                            Text(
                                if (j.tries > 0) "等待群主同意（已重试 ${j.tries} 次）"
                                else "等待群主同意",
                                fontSize = 9.sp, color = MaterialTheme.colorScheme.outline
                            )
                        }
                        TextButton(onClick = {
                            scope.launch {
                                repo.cancelJoinRequest(j.gid)
                                status = "已撤回申请"
                            }
                        }) { Text("撤回", fontSize = 10.sp) }
                    }
                }
                rejecteds.forEach { (gid, gname, reason) ->
                    Row(
                        Modifier.fillMaxWidth()
                            .background(
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
                                RoundedCornerShape(8.dp)
                            )
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("✕", fontSize = 14.sp)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(gname, fontSize = 12.sp)
                            Text(reason, fontSize = 9.sp,
                                color = MaterialTheme.colorScheme.outline)
                        }
                        TextButton(onClick = {
                            repo.clearRejectedJoin(gid)
                            status = "已清除"
                        }) { Text("清除", fontSize = 10.sp) }
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
        }

        if (groups.isNotEmpty()) {
            LazyColumn(Modifier.heightIn(max = 160.dp).padding(horizontal = 10.dp)) {
                items(groups, key = { it.gid }) { g ->
                    Row(
                        Modifier.fillMaxWidth()
                            .combinedClickable(
                                onClick = { onOpenGroup(g) },
                                onLongClick = { longPressGroup = g }
                            )
                            .padding(vertical = 8.dp, horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier.size(40.dp).background(MaterialTheme.colorScheme.secondary, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("群", fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSecondary)
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(g.name, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        val un2 = repo.unread("g:" + g.gid)
                        if (un2 > 0) {
                            Box(
                                Modifier.background(Color(0xFFFF453A), CircleShape)
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    if (un2 > 99) "99+" else "$un2",
                                    fontSize = 10.sp, color = Color.White
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                        Text("${g.members.size} 人", fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.outline)
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }

        if (contacts.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier.size(64.dp)
                            .border(
                                1.dp,
                                MaterialTheme.colorScheme.outline.copy(alpha = 0.28f),
                                CircleShape
                            )
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "还没有联系人",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "点右上角「聊天」添加联系人或建群",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.outline,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            // 分隔行 + 小标题：把「群聊」和「联系人」明确分开
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("联系人", fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier.weight(1f).height(1.dp)
                        .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
                )
            }
            LazyColumn(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                items(contacts, key = { it.id }) { c ->
                    Row(
                        Modifier.fillMaxWidth()
                            .combinedClickable(
                                onClick = { onOpen(c) },
                                onLongClick = { longPressContact = c }
                            )
                            .padding(vertical = 8.dp, horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(40.dp)) {
                            AvatarBox(c.id, repo.displayName(c), 40.dp, repo)
                            val seen = repo.lastSeen(c.id)
                            val online = presenceOn && seen > 0 &&
                                System.currentTimeMillis() - seen < repo.onlineWindowMs()
                            Box(
                                Modifier.align(Alignment.BottomEnd).size(11.dp)
                                    .background(
                                        if (online) Color(0xFF34C759) else MaterialTheme.colorScheme.outline,
                                        CircleShape
                                    )
                                    .border(2.dp, MaterialTheme.colorScheme.background, CircleShape)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                repo.displayName(c),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                            if (!repo.isConfirmed(c.id)) {
                                // 我发过请求 → 等对方；没发过 → 对方在等我
                                val iAsked = repo.hasOutgoingReq(c.uid)
                                Text(
                                    if (iAsked) "等待对方同意" else "对方请求加你",
                                    fontSize = 9.sp, color = Color(0xFFC77E12)
                                )
                            }
                        }
                        val un = repo.unread(c.id)
                        if (un > 0) {
                            Box(
                                Modifier.background(Color(0xFFFF453A), CircleShape)
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    if (un > 99) "99+" else "$un",
                                    fontSize = 10.sp,
                                    color = Color.White,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            "›",
                            fontSize = 18.sp,
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
                        )
                    }
                }
            }
        }


    }

    val lc = longPressContact
    if (lc != null) {
        AlertDialog(
            onDismissRequest = { longPressContact = null },
            title = { Text(repo.displayName(lc)) },
            text = {
                Column {
                    SettingRow("打开会话") { onOpen(lc); longPressContact = null }
                    SettingRow("删除联系人", danger = true) {
                        scope.launch(Dispatchers.IO) {
                            runCatching { repo.deleteContact(lc.id) }
                        }
                        status = "已删除 ${repo.displayName(lc)}"
                        longPressContact = null
                    }
                }
            },
            confirmButton = { TextButton(onClick = { longPressContact = null }) { Text("取消") } }
        )
    }

    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("设置") },
            text = {
                Column {
                    SectionLabel("维护")
                    SettingRow("服务器：${repo.currentServer().removePrefix("https://")}") {
                        serverInput = repo.currentServer(); showServer = true; showSettings = false
                    }
                    SettingRow("重新发布目录") {
                        scope.launch {
                            status = if (repo.publishBundle()) "目录已发布" else "发布失败"
                            showSettings = false
                        }
                    }
                    SettingRow(
                        when (uiTheme) {
                            "light" -> "外观：浅色"
                            "dark" -> "外观：深色"
                            else -> "外观：跟随系统"
                        }
                    ) {
                        val next = when (uiTheme) {
                            "auto" -> "light"
                            "light" -> "dark"
                            else -> "auto"
                        }
                        onUiTheme(next)
                    }
                    SettingRow(
                        if (AppLock.isEnabled(repo)) "启动密码（已启用）" else "设置启动密码"
                    ) {
                        showSettings = false
                        showLockSetup = true
                    }
                    if (AppLock.isEnabled(repo)) {
                        SettingRow("取消启动密码") { showLockDisable = true }
                    }
                    SettingRow(
                        if (repo.allowScreenshot()) "允许截屏（开）" else "允许截屏（关）"
                    ) {
                        val nv = !repo.allowScreenshot()
                        repo.setAllowScreenshot(nv)
                        runCatching {
                            val act = ctx as? android.app.Activity
                            if (nv) act?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                            else act?.window?.setFlags(
                                android.view.WindowManager.LayoutParams.FLAG_SECURE,
                                android.view.WindowManager.LayoutParams.FLAG_SECURE
                            )
                        }
                        status = if (nv) "已允许截屏" else "已禁止截屏"
                    }
                    SettingRow("运行自检") {
                        showSettings = false
                        scope.launch {
                            val r = repo.selfCheck()
                            checkResult = r.joinToString("\n")
                            showCheck = true
                        }
                    }
                    SettingRow("导出诊断日志") {
                        runCatching {
                            val f = dev.lcs.msg.Diag.export(ctx)
                            status = "已导出：${f.absolutePath}"
                            android.util.Log.i("LCSUI", "诊断日志 → ${f.absolutePath}")
                        }.onFailure { status = "导出失败：${it.message}" }
                        showSettings = false
                    }
                    SettingRow(if (presenceOn) "在线状态：开" else "在线状态：关") {
                        val next = !presenceOn
                        repo.setPresenceEnabled(next); presenceOn = next
                    }
                    SettingRow("清空全部消息", danger = true) {
                        confirmWipeAll = true; showSettings = false
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSettings = false }) { Text("关闭") } }
        )
    }

    val mineUid = remember { runCatching { b64(me.identityKey().serialize()) }.getOrDefault("") }
    val lg = longPressGroup
    if (lg != null) {
        AlertDialog(
            onDismissRequest = { longPressGroup = null },
            title = { Text(lg.name) },
            text = {
                Column {
                    SettingRow("打开群聊") { onOpenGroup(lg); longPressGroup = null }
                    val iAmOwner = remember(lg.gid, lg.ownerUid) {
                        lg.ownerUid.isNotEmpty() && lg.ownerUid == mineUid
                    }
                    if (iAmOwner) {
                        SettingRow("解散群聊", danger = true) {
                            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                                val r = repo.dissolveGroup(lg.gid)
                                withContext(Dispatchers.Main) {
                                    status = r.fold(
                                        { "已解散「${lg.name}」" },
                                        { "解散失败：${it.message}" }
                                    )
                                }
                            }
                            longPressGroup = null
                        }
                    }
                    SettingRow("退出群聊", danger = true) {
                        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                            val r = repo.leaveGroup(lg.gid)
                            withContext(Dispatchers.Main) {
                                status = r.fold(
                                    { "已退出「${lg.name}」" },
                                    { "退出失败：${it.message}" }
                                )
                            }
                        }
                        longPressGroup = null
                    }
                }
            },
            confirmButton = { TextButton(onClick = { longPressGroup = null }) { Text("取消") } }
        )
    }

    val vp = verifyPrompt
    if (vp != null) {
        AlertDialog(
            onDismissRequest = { verifyPrompt = null },
            title = { Text("是否已完成当面验证？") },
            text = {
                Text(
                    "当面扫码即完成身份交换，可标记为已验证。\n" +
                        "如果是截图发出去扫的，这条不成立，请改用朗读安全码。",
                    fontSize = 12.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    repo.setVerified(vp.id, true)
                    repo.clearIdentityWarn(vp.id)
                    status = "已标记为已验证"
                    verifyPrompt = null
                }) { Text("当面扫的，确认") }
            },
            dismissButton = { TextButton(onClick = { verifyPrompt = null }) { Text("稍后") } }
        )
    }

    if (showQr) {
        val qr = remember(myInvite) { QrCodec.bitmap(myInvite) }
        AlertDialog(
            onDismissRequest = { showQr = false },
            title = { Text("我的二维码") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Image(qr.asImageBitmap(), "邀请二维码", Modifier.size(240.dp))
                    Spacer(Modifier.height(8.dp))
                    Text("对方扫码即可添加你", fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.outline)
                }
            },
            confirmButton = { TextButton(onClick = { showQr = false }) { Text("关闭") } }
        )
    }

    if (showInviteCode) {
        AlertDialog(
            onDismissRequest = { showInviteCode = false },
            title = { Text("邀请码") },
            text = {
                Column {
                    val mine = remember(icMsg) { repo.activeInviteCodes().take(3) }
                    if (mine.isNotEmpty()) {
                        SectionLabel("我的有效邀请码")
                        mine.forEach { ic ->
                            Text(
                                "${ic.code}  ·  至 ${fmtTime(ic.exp)}",
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Divider(Modifier.padding(vertical = 6.dp))
                    }
                    val used = remember(icMsg) { repo.activeUsedCodes().take(3) }
                    if (used.isNotEmpty()) {
                        SectionLabel("最近用过的邀请码")
                        used.forEach { u ->
                            Text(u, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.outline)
                        }
                        Divider(Modifier.padding(vertical = 6.dp))
                    }
                    SectionLabel("生成")
                    Row {
                        Column {
                            Row {
                                listOf(0 to "一次性", 1 to "1h").forEach { (h, label) ->
                                    TextButton(onClick = { inviteHours = h }) {
                                        Text(
                                            if (inviteHours == h) "● $label" else "○ $label",
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                            Row {
                                listOf(6 to "6h", 12 to "12h").forEach { (h, label) ->
                                    TextButton(onClick = { inviteHours = h }) {
                                        Text(
                                            if (inviteHours == h) "● $label" else "○ $label",
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                    // 一次性连接：兑换后自动对这段会话开启定时清理
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = oneShot, onCheckedChange = { oneShot = it })
                        Column {
                            Text("一次性连接", fontSize = 12.sp)
                            Text(
                                "对方兑换后自动开启定时清理（60 秒）",
                                fontSize = 9.sp,
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(enabled = !icBusy, onClick = {
                            // hours=0 表示一次性：先按 12 小时上限发布，兑换后立刻清空
                            val ic = repo.createInviteCode(
                                if (inviteHours == 0) 12 else inviteHours,
                                if (oneShot) 60 else 0
                            )
                            generatedCode = ic.code
                            icBusy = true
                            icMsg = "正在发布…"
                            scope.launch {
                                val ok = kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                                    repo.publishInviteCode(ic.code)
                                }
                                icBusy = false
                                icMsg = when {
                                    ok == true -> "已发布 · 至 " + fmtTime(ic.exp)
                                    else -> "发布失败，码已记下，可重试"
                                }
                            }
                        }) { Text(if (icBusy) "请稍候" else "生成", fontSize = 12.sp) }
                        if (generatedCode.isNotEmpty()) {
                            TextButton(onClick = {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("code", generatedCode))
                                icMsg = "已复制"
                            }) { Text("复制", fontSize = 11.sp) }
                            TextButton(onClick = {
                                icBusy = true
                                scope.launch {
                                    val ok = kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                                        repo.publishInviteCode(generatedCode)
                                    }
                                    icBusy = false
                                    icMsg = if (ok == true) "已发布" else "仍失败"
                                }
                            }) { Text("重发", fontSize = 11.sp) }
                        }
                    }
                    if (generatedCode.isNotEmpty()) {
                        Text(generatedCode, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary)
                    }
                    if (icMsg.isNotEmpty()) {
                        Text(icMsg, fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
                    }
                    Divider(Modifier.padding(vertical = 6.dp))
                    SectionLabel("使用邀请码")
                    OutlinedTextField(
                        value = redeemInput,
                        onValueChange = { if (it.length <= 10) redeemInput = it.uppercase() },
                        singleLine = true,
                        placeholder = { Text("8 位邀请码") }
                    )
                    TextButton(onClick = {
                        icMsg = "兑换中…"
                        scope.launch {
                            runCatching {
                                kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                                    repo.redeemInviteCode(redeemInput)
                                } ?: throw IllegalStateException("超时")
                            }.onSuccess {
                                status = "已添加"
                                verifyPrompt = it.contact
                                showInviteCode = false
                                // 一次性码：兑换成功即清空，别人再用同一个码无效
                                scope.launch { repo.burnInviteCode(redeemInput) }
                            }.onFailure { icMsg = "失败：${it.message}" }
                        }
                    }) { Text("使用", fontSize = 12.sp) }
                }
            },
            confirmButton = { TextButton(onClick = { showInviteCode = false }) { Text("关闭") } }
        )
    }

    if (showMyName) {
        AlertDialog(
            onDismissRequest = { showMyName = false },
            title = { Text("我的昵称") },
            text = {
                Column {
                    OutlinedTextField(
                        value = myNameInput,
                        onValueChange = { if (repo.fitsName(it)) myNameInput = it },
                        singleLine = true,
                        placeholder = { Text("最多 15 个汉字（英文算半个）") }
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("对方未给你改备注时显示", fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.outline)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val r = repo.renameSelf(myNameInput)
                    status = r.message
                    if (r.ok) {
                        showMyName = false
                        scope.launch { repo.broadcastName() }
                    }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showMyName = false }) { Text("取消") } }
        )
    }

    if (showServer) {
        AlertDialog(
            onDismissRequest = { showServer = false },
            title = { Text("中继服务器") },
            text = {
                Column {
                    OutlinedTextField(
                        value = serverInput,
                        onValueChange = { serverInput = it },
                        singleLine = true,
                        placeholder = { Text("https://ntfy.example.com") }
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("双方必须填同一地址，否则互相收不到。改动后需重启 App。",
                        fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (repo.setServer(serverInput)) {
                        status = "已切换，请重启 App"; showServer = false
                    } else status = "地址格式不正确"
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showServer = false }) { Text("取消") } }
        )
    }

    if (showCreateGroup) {
        AlertDialog(
            onDismissRequest = { showCreateGroup = false },
            title = { Text("创建群聊") },
            text = {
                Column {
                    OutlinedTextField(
                        value = groupNameInput,
                        onValueChange = { if (it.length <= 12) groupNameInput = it },
                        singleLine = true,
                        placeholder = { Text("群名称（最多 12 字）") }
                    )
                    Spacer(Modifier.height(8.dp))
                    SectionLabel("选择成员（可多选）")
                    contacts.take(10).forEach { c ->
                        val picked = groupPicked.contains(c.uid)
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                groupPicked = if (picked) groupPicked - c.uid else groupPicked + c.uid
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = picked, onCheckedChange = {
                                groupPicked = if (picked) groupPicked - c.uid else groupPicked + c.uid
                            })
                            Text(repo.displayName(c), fontSize = 13.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val picked = groupPicked.toList()
                    if (picked.isEmpty()) status = "请选择成员"
                    else scope.launch {
                        val r = kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                            repo.createGroup(groupNameInput, picked)
                        }
                        status = if (r == null) "超时（群可能已建，请返回查看）" else r.fold(
                            { "群已创建（${it.members.size} 人）" }, { "失败：${it.message}" }
                        )
                        groupPicked = emptySet()
                        showCreateGroup = false
                    }
                }) { Text("创建") }
            },
            dismissButton = { TextButton(onClick = { showCreateGroup = false }) { Text("取消") } }
        )
    }

    if (confirmWipeAll) {
        AlertDialog(
            onDismissRequest = { confirmWipeAll = false },
            title = { Text("清空全部消息？") },
            text = { Text("删除本机所有消息并物理压实。会话密钥与水位保留。", fontSize = 12.sp) },
            confirmButton = {
                TextButton(onClick = {
                    confirmWipeAll = false
                    scope.launch {
                        val n = withContext(Dispatchers.IO) { repo.clearAllMessages() }
                        status = "已清空 $n 条"
                    }
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmWipeAll = false }) { Text("取消") } }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun ChatScreen(ctx: Context, repo: Repo, me: Identity, contact: Contact, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val myUid = remember { b64(me.identityKey().serialize()) }
    // 实时群对象：repo.uiVersion 变化时重读，禁言/成员变更立刻反映
    var msgs by remember { mutableStateOf<List<Msg>>(emptyList()) }
    var input by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var showMenu by remember { mutableStateOf(false) }
    var showRename by remember { mutableStateOf(false) }
    var renameInput by remember { mutableStateOf("") }
    var showSafety by remember { mutableStateOf(false) }
    var showBurn by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var longPressMsg by remember { mutableStateOf<Msg?>(null) }
    var quote by remember { mutableStateOf<Msg?>(null) }
    var uploadProgress by remember { mutableStateOf("") }
    var presenceOn by remember { mutableStateOf(repo.presenceEnabled()) }

    val displayName = remember(contact.id, msgs.size) { repo.contact(contact.id)?.name ?: contact.name }

    androidx.compose.runtime.DisposableEffect(contact.id) {
        onDispose { if (repo.activeChat == contact.id) repo.activeChat = null }
    }
    var localFull by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    localFull?.let { bmp ->
        Dialog(onDismissRequest = { localFull = null }) {
            Box(
                Modifier.fillMaxWidth().clickable { localFull = null },
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bmp.asImageBitmap(), null,
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)),
                    contentScale = androidx.compose.ui.layout.ContentScale.Fit
                )
            }
        }
    }
    LaunchedEffect(contact.id) {
        repo.activeChat = contact.id
        repo.clearUnread(contact.id)
        // 一进来就拉一次对方快照：头像/昵称立刻是最新的，
        // 也是推送全部过期后唯一的兜底。
        launch {
            runCatching { repo.refreshContactProfile(contact.id) }
        }
        var lastCount = -1
        var lastTopId = -1L
        while (true) {
            runCatching { repo.messages(contact.id) }.onSuccess { list ->
                // 内容没变就不刷新 state，避免每 900ms 无谓重组整棵消息树
                val top = list.firstOrNull()?.rid ?: -1L
                if (list.size != lastCount || top != lastTopId) {
                    lastCount = list.size
                    lastTopId = top
                    msgs = list
                }
            }
            delay(1_200)
        }
    }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            // 边传边刷新百分比
            val ticker = launch {
                while (true) {
                    val p = repo.uploadPercent
                    status = if (p >= 0) "发送中 $p%" else "准备中…"
                    kotlinx.coroutines.delay(300)
                }
            }
            val r = repo.sendFile(contact.id, uri)
            ticker.cancel()
            status = r.fold({ "文件已发送" }, { "发送失败：${it.message}" })
        }
    }
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            uploadProgress = "处理图片…"
            val bytes = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }.getOrNull()
            }
            if (bytes == null) {
                uploadProgress = "读取图片失败"
                return@launch
            }
            uploadProgress = "发送中…"
            val r = repo.sendImage(contact.id, bytes)
            uploadProgress = if (r.isSuccess) "" else "发送失败：${r.exceptionOrNull()?.message}"
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) { Text("←", fontSize = 18.sp) }
            AvatarBox(contact.id, displayName, 32.dp, repo)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(displayName, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                val seen = repo.lastSeen(contact.id)
                val online = presenceOn && seen > 0 &&
                    System.currentTimeMillis() - seen < repo.onlineWindowMs()
                Text(
                    buildString {
                        append(if (online) "在线" else "离线")
                        append(" · ")
                        append(if (repo.isVerified(contact.id)) "安全码已核对" else "安全码未核对")
                        if (!repo.isConfirmed(contact.id)) {
                            append(
                                if (repo.hasOutgoingReq(contact.uid)) " · 等待对方同意"
                                else " · 对方请求加你"
                            )
                        }
                    },
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.outline
                )
            }
            Box {
                TextButton(onClick = { showMenu = true }) { Text("⋮", fontSize = 18.sp) }
                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    DropdownMenuItem(text = { Text("备注与资料") }, onClick = {
                        renameInput = displayName.take(30)
                        showRename = true
                        showMenu = false
                    })
                    DropdownMenuItem(text = { Text("安全码") }, onClick = {
                        showSafety = true; showMenu = false
                    })
                    DropdownMenuItem(
                        text = { Text("定时清理：${repo.getBurnTtl(contact.id).let { if (it <= 0) "关" else "${it}秒" }}") },
                        onClick = { showBurn = true; showMenu = false }
                    )
                    DropdownMenuItem(text = { Text("清空聊天") }, onClick = {
                        confirmClear = true; showMenu = false
                    })
                    DropdownMenuItem(text = { Text("删除联系人", color = MaterialTheme.colorScheme.error) }, onClick = {
                        confirmDelete = true; showMenu = false
                    })
                }
            }
        }

        if (status.isNotEmpty()) {
            Text(status, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp))
        }

        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        LaunchedEffect(msgs.size) {
            if (msgs.isNotEmpty()) {
                runCatching { listState.animateScrollToItem(msgs.size - 1) }
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp)
        ) {
            items(msgs, key = { it.rid }) { m ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 3.dp),
                    horizontalArrangement = if (m.outgoing) Arrangement.End else Arrangement.Start,
                    verticalAlignment = Alignment.Bottom
                ) {
                    if (!m.outgoing) {
                        AvatarBox(contact.id, repo.displayName(contact), 26.dp, repo)
                        Spacer(Modifier.width(6.dp))
                    }
                    Column(
                        Modifier
                            .widthIn(max = 260.dp)
                            .background(
                                if (m.outgoing) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant,
                                RoundedCornerShape(12.dp)
                            )
                            .border(
                                1.dp,
                                if (m.outgoing) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                                else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                                RoundedCornerShape(12.dp)
                            )
                            .combinedClickable(
                                onClick = {},
                                onLongClick = { longPressMsg = m }
                            )
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        // 顶部一行：昵称（备注） + 时间
                        Text(
                            (if (m.outgoing) repo.myName().ifEmpty { "我" }
                             else repo.displayName(contact)) + "  " + fmtTime(m.ts),
                            fontSize = 9.sp,
                            color = MaterialTheme.colorScheme.outline
                        )
                        Spacer(Modifier.height(3.dp))
                        if (m.text.isEmpty() && (m.imgUrl == null || m.imgUrl.isEmpty())) {
                            Text("此消息已撤回", fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.outline)
                        } else if (m.fileUrl != null) {
                            // 文件消息：只展示，操作走长按菜单
                            Column {

                                Text("📎 ${m.fileName.ifEmpty { "文件" }}", fontSize = 13.sp, maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    color = if (m.outgoing) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurface)
                                Text(
                                    "${fmtSize(m.fileSize)}  点击保存",
                                    fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.outline
                                )
                            }
                        } else if (!m.imgUrl.isNullOrEmpty()) {
                            var imgTick by remember(m.rid) { mutableStateOf(0) }
                            val bytes = remember(m.rid, repo.uiVersion, imgTick) {
                                repo.loadImageCache(m.rid)
                            }
                            // 还没下载完就每 2 秒重试，下完自动停
                            LaunchedEffect(m.rid, bytes) {
                                if (bytes == null) {
                                    repeat(30) {
                                        kotlinx.coroutines.delay(2_000L)
                                        imgTick++
                                        if (repo.loadImageCache(m.rid) != null) return@LaunchedEffect
                                    }
                                }
                            }
                            val bmp = remember(bytes) {
                                bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
                            }
                            Text(
                                if (m.outgoing) "📷 你发送了一张图片  点击查看"
                                else "📷 对方发来一张图片  点击查看",
                                fontSize = 13.sp,
                                color = if (m.outgoing) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.clickable {
                                    if (bmp != null) localFull = bmp
                                    else status = "图片还在下载，请稍候"
                                }
                            )
                        } else {
                            Text(
                                m.text,
                                fontSize = 14.sp,
                                color = if (m.outgoing) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (m.outgoing) {
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    when {
                                        m.state == 4 -> "未送达"
                                        m.state >= 2 -> "已送达"
                                        m.state == 1 -> "已发送"
                                        else -> "待发送"
                                    },
                                    fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.outline
                                )
                            }
                        }
                    }
                    if (m.outgoing) {
                        Spacer(Modifier.width(6.dp))
                        AvatarBox("me", repo.myName().ifEmpty { "我" }, 26.dp, repo)
                    }
                }
            }
        }

        if (uploadProgress.isNotEmpty()) {
            Text(uploadProgress, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.primary)
        }

        quote?.let { q ->
            Row(
                Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("引用", fontSize = 9.sp, color = MaterialTheme.colorScheme.primary)
                    Text(q.text.ifEmpty { "[图片]" }.take(60), fontSize = 11.sp,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                TextButton(onClick = { quote = null }) { Text("取消", fontSize = 11.sp) }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = {
                MainActivity.picking = true
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }) { Text("图", fontSize = 15.sp) }
            TextButton(onClick = {
                MainActivity.picking = true
                filePicker.launch(arrayOf("*/*"))
            }) { Text("文件", fontSize = 13.sp) }
            TextField(
                value = input,
                onValueChange = { if (it.length <= 1800) input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("消息", fontSize = 13.sp) },
                maxLines = 4,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface
                ),
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp)
            )
            Spacer(Modifier.width(6.dp))
            FilledIconButton(onClick = {
                val t = input.trim()
                if (t.isEmpty()) return@FilledIconButton
                input = ""
                val q = quote
                quote = null
                scope.launch {
                    val body = if (q != null) {
                        val ttl = q.text.ifEmpty { "[图片]" }.take(40)
                        "↩ $ttl\n$t"
                    } else t
                    repo.sendText(contact.id, body)
                        .onFailure { status = "发送失败：${it.message}" }
                }
            }) { Icon(Icons.Default.Send, null, Modifier.size(18.dp)) }
        }
    }

    val lm = longPressMsg
    if (lm != null) {
        AlertDialog(
            onDismissRequest = { longPressMsg = null },
            title = { Text("消息") },
            text = {
                Column {
                    SettingRow("复制") {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("msg", lm.text))
                        status = "已复制"; longPressMsg = null
                    }
                    val canRecall = lm.outgoing &&
                        (System.currentTimeMillis() - lm.ts) < 120_000L &&
                        !(lm.text.isEmpty() && lm.imgUrl.isNullOrEmpty() && lm.fileUrl == null)
                    if (canRecall) {
                        SettingRow("撤回", danger = true) {
                            scope.launch {
                                repo.recallMessage(lm.rid)
                                    .onFailure { status = "撤回失败：${it.message}" }
                            }
                            longPressMsg = null
                        }
                    }
                    if (lm.fileUrl != null) {
                        SettingRow("保存文件") {
                            scope.launch(Dispatchers.IO) {
                                val ticker = launch {
                                    while (true) {
                                        val p = repo.downloadPercent
                                        status = if (p >= 0) "下载中 $p%" else "准备中…"
                                        kotlinx.coroutines.delay(300)
                                    }
                                }
                                val data = repo.downloadFileMsg(
                                    lm.fileUrl, lm.fileKey ?: "", lm.fileIv ?: ""
                                )
                                ticker.cancel()
                                if (data == null) {
                                    withContext(Dispatchers.Main) { status = "下载或解密失败" }
                                    return@launch
                                }
                                val ok = runCatching {
                                    val dir = java.io.File(
                                        android.os.Environment.getExternalStoragePublicDirectory(
                                            android.os.Environment.DIRECTORY_DOWNLOADS
                                        ), "Relay"
                                    )
                                    dir.mkdirs()
                                    val f = java.io.File(dir, lm.fileName.ifEmpty { "file_${lm.rid}" })
                                    f.writeBytes(data)
                                    android.media.MediaScannerConnection.scanFile(
                                        ctx, arrayOf(f.absolutePath), null, null
                                    )
                                    true
                                }.getOrDefault(false)
                                withContext(Dispatchers.Main) {
                                    status = if (ok) "已保存到 Downloads/Relay/${lm.fileName}"
                                             else "保存失败"
                                }
                            }
                            longPressMsg = null
                        }
                    }
                    if (!lm.imgUrl.isNullOrEmpty()) {
                        SettingRow("保存图片") {
                            val b = repo.loadImageCache(lm.rid)
                            if (b == null) {
                                status = "图片还没下载好"
                            } else {
                                scope.launch(Dispatchers.IO) {
                                    val ok = runCatching {
                                        val dir = java.io.File(
                                            android.os.Environment.getExternalStoragePublicDirectory(
                                                android.os.Environment.DIRECTORY_PICTURES
                                            ), "Relay"
                                        )
                                        dir.mkdirs()
                                        val f = java.io.File(dir, "relay_${lm.rid}.jpg")
                                        f.writeBytes(b)
                                        android.media.MediaScannerConnection.scanFile(
                                            ctx, arrayOf(f.absolutePath), null, null
                                        )
                                        true
                                    }.getOrDefault(false)
                                    withContext(Dispatchers.Main) {
                                        status = if (ok) "已保存到 Pictures/Relay" else "保存失败"
                                    }
                                }
                            }
                            longPressMsg = null
                        }
                    }
                    SettingRow("引用") {
                        quote = lm
                        longPressMsg = null
                    }
                    SettingRow("仅本机删除", danger = true) {
                        repo.deleteMessageLocal(lm.rid)
                        longPressMsg = null
                    }
                }
            },
            confirmButton = { TextButton(onClick = { longPressMsg = null }) { Text("关闭") } }
        )
    }

    if (showRename) {
        AlertDialog(
            onDismissRequest = { showRename = false },
            title = { Text("备注") },
            text = {
                Column {
                    OutlinedTextField(
                        value = renameInput,
                        onValueChange = { if (repo.fitsName(it)) renameInput = it },
                        singleLine = true,
                        placeholder = { Text("最多 15 个汉字（英文算半个）") }
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val r = repo.renameContact(contact.id, renameInput.trim())
                    if (r.ok) { status = "已更新"; showRename = false } else status = r.message
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showRename = false }) { Text("取消") } }
        )
    }

    if (showSafety) {
        val code = remember(contact.id) {
            runCatching {
                val myIk = me.identityKey().serialize()
                val peerIk = java.util.Base64.getDecoder().decode(contact.uid)
                SafetyNumber.of(myIk, peerIk)
            }.getOrDefault("无法计算")
        }
        AlertDialog(
            onDismissRequest = { showSafety = false },
            title = { Text("安全码") },
            text = {
                Column {
                    Text(
                        code.chunked(4).joinToString(" "),
                        fontSize = 15.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "和对方当面比对，一致即说明没有中间人。",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.outline
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (repo.isVerified(contact.id)) "状态：已核对" else "状态：未核对",
                        fontSize = 11.sp,
                        color = if (repo.isVerified(contact.id)) Color(0xFF35C759)
                        else MaterialTheme.colorScheme.error
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    repo.setVerified(contact.id, true)
                    repo.clearIdentityWarn(contact.id)
                    showSafety = false
                }) { Text("标记为已核对") }
            },
            dismissButton = { TextButton(onClick = { showSafety = false }) { Text("关闭") } }
        )
    }

    if (showBurn) {
        val cur = repo.getBurnTtl(contact.id)
        AlertDialog(
            onDismissRequest = { showBurn = false },
            title = { Text("定时清理") },
            text = {
                Column {
                    listOf(0 to "关闭", 10 to "10 秒", 60 to "1 分钟", 300 to "5 分钟", 3600 to "1 小时")
                        .forEach { (sec, label) ->
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    repo.setBurnTtl(contact.id, sec)
                                    showBurn = false
                                }.padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(selected = cur == sec, onClick = {
                                    repo.setBurnTtl(contact.id, sec)
                                    showBurn = false
                                })
                                Text(label, fontSize = 13.sp)
                            }
                        }
                    Text("只对本人生效，双方各自设置", fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.outline)
                }
            },
            confirmButton = { TextButton(onClick = { showBurn = false }) { Text("关闭") } }
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空聊天？") },
            text = { Text("删除本机与 ${displayName} 的全部消息。", fontSize = 12.sp) },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch {
                        val n = withContext(Dispatchers.IO) { repo.clearMessages(contact.id) }
                        status = "已清空 $n 条"
                    }
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } }
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除联系人？") },
            text = { Text("会同时删除会话密钥、头像与全部消息。", fontSize = 12.sp) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    // 用独立 scope：界面退场后照样跑完，删完再返回列表
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                        runCatching { repo.deleteContact(contact.id) }
                        withContext(Dispatchers.Main) { onBack() }
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun GroupScreen(ctx: Context, repo: Repo, me: Identity, group: Repo.Group, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val myUid = remember { b64(me.identityKey().serialize()) }
    // 实时群对象：repo.uiVersion 变化时重读，禁言/成员变更立刻反映
    val liveGroup = remember(group.gid, repo.uiVersion) {
        repo.group(group.gid) ?: group
    }
    var msgs by remember { mutableStateOf<List<Msg>>(emptyList()) }
    var input by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var showMenu by remember { mutableStateOf(false) }
    var groupCodeHours by remember { mutableStateOf(6) }
    var showShare by remember { mutableStateOf(false) }
    var showJoinReqs by remember { mutableStateOf(false) }
    var cropBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var cropGroupGid by remember { mutableStateOf<String?>(null) }

    cropBitmap?.let { src ->
        if (cropGroupGid != null) {
            AvatarCropDialog(
                source = src,
                onCancel = { cropBitmap = null; cropGroupGid = null },
                onConfirm = { cropped ->
                    val gid = cropGroupGid
                    cropBitmap = null
                    cropGroupGid = null
                    if (gid != null) {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                runCatching {
                                    val scaled = android.graphics.Bitmap.createScaledBitmap(cropped, 128, 128, true)
                                    val out = java.io.ByteArrayOutputStream()
                                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 60, out)
                                    repo.setGroupAvatar(gid, out.toByteArray()).isSuccess
                                }.getOrDefault(false)
                            }
                            status = if (ok) "群头像已更新" else "群头像保存失败"
                        }
                    }
                }
            )
        }
    }
    var showRenameGroup by remember { mutableStateOf(false) }
    var renameGroupInput by remember { mutableStateOf("") }
    val groupAvatarPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching {
                    val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: return@runCatching null
                    android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size)
                }.getOrNull()
            }
            if (bmp == null) {
                status = "读取图片失败"
                return@launch
            }
            // 交给裁剪界面，强制 1:1
            cropGroupGid = liveGroup.gid
            cropBitmap = bmp
        }
    }
    val gFilePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ticker = launch {
                while (true) {
                    val p = repo.uploadPercent
                    status = if (p >= 0) "发送中 $p%" else "准备中…"
                    kotlinx.coroutines.delay(300)
                }
            }
            val r = repo.sendGroupFile(liveGroup.gid, uri)
            ticker.cancel()
            status = r.fold({ "文件已发送" }, { "发送失败：${it.message}" })
        }
    }
    val gPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            val bytes = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            if (bytes == null) {
                withContext(Dispatchers.Main) { status = "读取图片失败" }
                return@launch
            }
            val r = repo.sendGroupImage(liveGroup.gid, bytes)
            withContext(Dispatchers.Main) {
                status = r.fold({ "图片已发送" }, { "发送失败：${it.message}" })
            }
        }
    }
    var gLongPress by remember { mutableStateOf<Msg?>(null) }
    var gQuote by remember { mutableStateOf<Msg?>(null) }
    var localFull by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    localFull?.let { bmpG ->
        Dialog(onDismissRequest = { localFull = null }) {
            Box(
                Modifier.fillMaxWidth().clickable { localFull = null },
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bmpG.asImageBitmap(), null,
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)),
                    contentScale = androidx.compose.ui.layout.ContentScale.Fit
                )
            }
        }
    }

    var showMembers by remember { mutableStateOf(false) }
    var showAdd by remember { mutableStateOf(false) }
    var addCandidates by remember { mutableStateOf<List<Contact>>(emptyList()) }
    var showTransfer by remember { mutableStateOf(false) }
    var transferCandidates by remember { mutableStateOf<List<Repo.Group.Member>>(emptyList()) }
    var transferTarget by remember { mutableStateOf<Repo.Group.Member?>(null) }

    androidx.compose.runtime.DisposableEffect(group.gid) {
        onDispose { if (repo.activeChat == "g:" + group.gid) repo.activeChat = null }
    }
    LaunchedEffect(group.gid) {
        repo.activeChat = "g:" + group.gid
        repo.clearUnread("g:" + group.gid)
        var lastCountG = -1
        var lastTopIdG = -1L
        while (true) {
            runCatching { repo.messages("g:" + group.gid) }.onSuccess { list ->
                val top = list.firstOrNull()?.rid ?: -1L
                if (list.size != lastCountG || top != lastTopIdG) {
                    lastCountG = list.size
                    lastTopIdG = top
                    msgs = list
                }
            }
            delay(1_200)
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) { Text("←", fontSize = 18.sp) }
            Column(Modifier.weight(1f)) {
                Text(liveGroup.name, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                Text("${liveGroup.members.size} 人", fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.outline)
            }
            Box {
                TextButton(onClick = { showMenu = true }) { Text("⋮", fontSize = 18.sp) }
                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    val iAmOwnerNow = repo.isOwner(liveGroup)
                    DropdownMenuItem(text = { Text("查看成员") }, onClick = {
                        showMembers = true; showMenu = false
                    })
                    if (iAmOwnerNow) {
                        DropdownMenuItem(text = { Text("添加成员") }, onClick = {
                            addCandidates = repo.contacts().filter { c ->
                                !c.groupOnly && liveGroup.members.none { it.uid == c.uid }
                            }
                            showAdd = true; showMenu = false
                        })
                    }
                    val jrList = if (iAmOwnerNow) repo.pendingJoinRequests(liveGroup.gid)
                                 else emptyList()
                    if (iAmOwnerNow) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (jrList.isEmpty()) "入群申请"
                                    else "入群申请（${jrList.size}）"
                                )
                            },
                            onClick = { showJoinReqs = true; showMenu = false }
                        )
                    }
                    if (iAmOwnerNow) {
                        DropdownMenuItem(text = { Text("修改群名") }, onClick = {
                            renameGroupInput = liveGroup.name
                            showRenameGroup = true; showMenu = false
                        })
                        DropdownMenuItem(text = { Text("设置群头像") }, onClick = {
                            showMenu = false
                            MainActivity.picking = true
                            groupAvatarPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        })
                    }
                    DropdownMenuItem(text = { Text("分享该群") }, onClick = {
                        showShare = true; showMenu = false
                    })
                    DropdownMenuItem(text = { Text("分享群邀请码") }, onClick = {
                        showMenu = false
                        scope.launch {
                            val code = repo.createGroupCode(group.gid, groupCodeHours)
                            if (code != null) {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("gcode", code))
                                status = "群邀请码 $code 已复制（" +
                                    (if (groupCodeHours == 0) "一次性" else "${groupCodeHours} 小时") + "内有效）"
                            } else {
                                status = "生成失败，请稍后重试"
                            }
                        }
                    })
                    if (liveGroup.ownerUid.isNotEmpty() && liveGroup.ownerUid == myUid) {
                        DropdownMenuItem(text = { Text("转让群主") }, onClick = {
                            transferCandidates = liveGroup.members.filter { it.uid != myUid }
                            showTransfer = true
                            showMenu = false
                        })
                    }
                    DropdownMenuItem(
                        text = { Text("退出群聊", color = MaterialTheme.colorScheme.error) },
                        onClick = {
                            showMenu = false
                            scope.launch {
                                repo.leaveGroup(group.gid)
                                    .onSuccess { onBack() }
                                    .onFailure { status = "${it.message}" }
                            }
                        }
                    )
                }
            }
        }

        if (status.isNotEmpty()) {
            Text(status, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp))
        }

        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        LaunchedEffect(msgs.size) {
            if (msgs.isNotEmpty()) {
                runCatching { listState.animateScrollToItem(msgs.size - 1) }
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp)
        ) {
            items(msgs, key = { it.rid }) { m ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 3.dp),
                    horizontalArrangement = if (m.outgoing) Arrangement.End else Arrangement.Start,
                    verticalAlignment = Alignment.Bottom
                ) {
                    if (!m.outgoing) {
                        // 用发送者的头像，不是群头像
                        val uidPart = m.mid.split("|").getOrNull(2) ?: ""
                        val who = liveGroup.members.firstOrNull {
                            it.uid.take(12) == uidPart || (m.sender.isNotEmpty() && it.name == m.sender)
                        }
                        val avCid = who?.let { w -> repo.contactByUid(w.uid)?.id ?: w.uid }
                        AvatarBox(
                            avCid ?: ("g:" + group.gid),
                            m.sender.ifEmpty { who?.name ?: liveGroup.name },
                            26.dp, repo
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Column(
                        Modifier
                            .widthIn(max = 260.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .combinedClickable(
                                onClick = { if (m.imgUrl != null) localFull = repo.loadImageCache(m.rid)?.let {
                                    runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull()
                                } },
                                onLongClick = { gLongPress = m }
                            )
                            .background(
                                if (m.outgoing) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant,
                                RoundedCornerShape(12.dp)
                            )
                            .border(
                                1.dp,
                                if (m.outgoing) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                                else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                                RoundedCornerShape(12.dp)
                            )
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        val speaker = if (m.outgoing) {
                            repo.myName().ifEmpty { "我" }
                        } else {
                            // 按 mid 里的 uid 前缀反查当前成员表，
                            // 这样对方改名后历史消息的署名也跟着变
                            val uidPartS = m.mid.split("|").getOrNull(2) ?: ""
                            val cur = liveGroup.members.firstOrNull { it.uid.take(12) == uidPartS }
                            cur?.name?.ifEmpty { m.sender } ?: m.sender.ifEmpty { "群成员" }
                        }
                        Text(
                            "$speaker  " + fmtTime(m.ts),
                            fontSize = 9.sp,
                            color = MaterialTheme.colorScheme.outline
                        )
                        Spacer(Modifier.height(3.dp))
                        if (m.fileUrl != null) {
                            Column {
                                Text("📎 ${m.fileName.ifEmpty { "文件" }}", fontSize = 13.sp, maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    color = if (m.outgoing) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurface)
                                Text("${fmtSize(m.fileSize)}  点击保存", fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.outline)
                            }
                        } else if (!m.imgUrl.isNullOrEmpty()) {
                            var gImgTick by remember(m.rid) { mutableStateOf(0) }
                            val gBytes = remember(m.rid, repo.uiVersion, gImgTick) {
                                repo.loadImageCache(m.rid)
                            }
                            LaunchedEffect(m.rid, gBytes) {
                                if (gBytes == null) {
                                    repeat(30) {
                                        kotlinx.coroutines.delay(2_000L)
                                        gImgTick++
                                        if (repo.loadImageCache(m.rid) != null) return@LaunchedEffect
                                    }
                                }
                            }
                            val gBmp = remember(gBytes) {
                                gBytes?.let {
                                    runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }
                                        .getOrNull()
                                }
                            }
                            Text(
                                if (m.outgoing) "📷 你发送了一张图片  点击查看"
                                else "📷 群友发来一张图片  点击查看",
                                fontSize = 13.sp,
                                color = if (m.outgoing) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.clickable {
                                    if (gBmp != null) {
                                        localFull = gBmp
                                    } else {
                                        // 区分「文件不存在」和「解密失败」，现场能判断卡在哪
                                        val raw = runCatching {
                                            java.io.File(ctx.filesDir, "imgs/${m.rid}.bin").exists()
                                        }.getOrDefault(false)
                                        status = if (raw) "图片解密失败（密钥不匹配）"
                                                 else "图片还没下载好，请稍候"
                                        android.util.Log.i(
                                            "LCSIMG",
                                            "群图点击 rid=${m.rid} url=${m.imgUrl?.take(40)} 文件存在=$raw"
                                        )
                                    }
                                }
                            )
                        } else {
                            Text(m.text, fontSize = 14.sp)
                        }
                    }
                    if (m.outgoing) {
                        Spacer(Modifier.width(6.dp))
                        AvatarBox("me", repo.myName().ifEmpty { "我" }, 26.dp, repo)
                    }
                }
            }
        }

        gQuote?.let { q ->
            Row(
                Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("引用", fontSize = 9.sp, color = MaterialTheme.colorScheme.primary)
                    Text(q.text.ifEmpty { "[图片]" }.take(60), fontSize = 11.sp, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                TextButton(onClick = { gQuote = null }) { Text("取消", fontSize = 11.sp) }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = {
                MainActivity.picking = true
                gPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }) { Text("图", fontSize = 15.sp) }
            TextButton(onClick = {
                MainActivity.picking = true
                gFilePicker.launch(arrayOf("*/*"))
            }) { Text("文件", fontSize = 13.sp) }
            TextField(
                value = input,
                onValueChange = { if (it.length <= 1800) input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("群消息", fontSize = 13.sp) },
                maxLines = 4,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface
                ),
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp)
            )
            Spacer(Modifier.width(6.dp))
            FilledIconButton(onClick = {
                val t = input.trim()
                if (t.isEmpty()) return@FilledIconButton
                input = ""
                val qq = gQuote
                gQuote = null
                scope.launch {
                    val body = if (qq != null) {
                        val ttl = qq.text.ifEmpty { "[图片]" }.take(40)
                        "↩ $ttl\n$t"
                    } else t
                    repo.sendGroup(liveGroup.gid, body)
                        .onFailure { status = "发送失败：${it.message}" }
                }
            }) { Icon(Icons.Default.Send, null, Modifier.size(18.dp)) }
        }
    }

    if (showShare) {
        AlertDialog(
            onDismissRequest = { showShare = false },
            title = { Text("分享该群") },
            text = {
                Column {
                    Text("有效期", fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
                    Row {
                        listOf(0 to "一次性", 1 to "1h").forEach { (h, lb) ->
                            TextButton(onClick = { groupCodeHours = h }) {
                                Text(if (groupCodeHours == h) "● $lb" else lb, fontSize = 11.sp)
                            }
                        }
                    }
                    Row {
                        listOf(6 to "6h", 12 to "12h").forEach { (h, lb) ->
                            TextButton(onClick = { groupCodeHours = h }) {
                                Text(if (groupCodeHours == h) "● $lb" else lb, fontSize = 11.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Button(
                        onClick = {
                            scope.launch {
                                val code = repo.createGroupCode(group.gid, groupCodeHours)
                                if (code != null) {
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("gcode", code))
                                    status = "群邀请码 $code 已复制"
                                    showShare = false
                                } else status = "生成失败"
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("生成并复制邀请码", fontSize = 13.sp) }

                    val recent = remember(showShare) { repo.recentGroupCodes(group.gid) }
                    if (recent.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text("最近的邀请码", fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.outline)
                        recent.forEach { (code, exp) ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(code, fontSize = 13.sp, fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.weight(1f))
                                Text(
                                    if (exp == 0L) "一次性" else fmtTime(exp),
                                    fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.outline
                                )
                                TextButton(onClick = {
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("gcode", code))
                                    status = "已复制 $code"
                                }) { Text("复制", fontSize = 10.sp) }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showShare = false }) { Text("关闭") } }
        )
    }

    if (showRenameGroup) {
        AlertDialog(
            onDismissRequest = { showRenameGroup = false },
            title = { Text("修改群名") },
            text = {
                OutlinedTextField(
                    value = renameGroupInput,
                    onValueChange = { if (it.length <= 12) renameGroupInput = it },
                    label = { Text("群名称（最多 12 字）") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val nm = renameGroupInput.trim()
                    if (nm.isEmpty()) {
                        status = "群名不能为空"
                    } else {
                        scope.launch {
                            val r = repo.renameGroup(liveGroup.gid, nm)
                            status = r.fold({ "群名已改为「$nm」" }, { "失败：${it.message}" })
                            showRenameGroup = false
                        }
                    }
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showRenameGroup = false }) { Text("取消") }
            }
        )
    }

    if (showJoinReqs) {
        val reqs = remember(showJoinReqs, repo.uiVersion) {
            repo.pendingJoinRequests(liveGroup.gid)
        }
        AlertDialog(
            onDismissRequest = { showJoinReqs = false },
            title = { Text("入群申请") },
            text = {
                Column {
                    if (reqs.isEmpty()) {
                        Text("暂无待处理的申请", fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.outline)
                    } else {
                        reqs.forEach { r ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(r.name, fontSize = 13.sp)
                                    Text(fmtTime(r.ts), fontSize = 9.sp,
                                        color = MaterialTheme.colorScheme.outline)
                                }
                                TextButton(onClick = {
                                    scope.launch {
                                        val res = repo.rejectJoin(liveGroup.gid, r.uid)
                                        status = res.fold({ "已拒绝 ${r.name}" },
                                                          { "失败：${it.message}" })
                                    }
                                }) { Text("拒绝", fontSize = 11.sp,
                                          color = MaterialTheme.colorScheme.error) }
                                TextButton(onClick = {
                                    scope.launch {
                                        val res = repo.approveJoin(liveGroup.gid, r.uid)
                                        status = res.fold({ "已同意 ${r.name} 入群" },
                                                          { "失败：${it.message}" })
                                    }
                                }) { Text("同意", fontSize = 11.sp) }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showJoinReqs = false }) { Text("关闭") }
            }
        )
    }

    val glm = gLongPress
    if (glm != null) {
        AlertDialog(
            onDismissRequest = { gLongPress = null },
            title = { Text("消息") },
            text = {
                Column {
                    if (glm.text.isNotEmpty()) {
                        SettingRow("复制") {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("msg", glm.text))
                            status = "已复制"; gLongPress = null
                        }
                    }
                    val canRecallG = glm.outgoing &&
                        (System.currentTimeMillis() - glm.ts) < 120_000L
                    if (canRecallG) {
                        SettingRow("撤回", danger = true) {
                            scope.launch {
                                repo.recallMessage(glm.rid)
                                    .onFailure { status = "撤回失败：${it.message}" }
                            }
                            gLongPress = null
                        }
                    }
                    if (glm.fileUrl != null) {
                        SettingRow("保存文件") {
                            scope.launch(Dispatchers.IO) {
                                val tickerG = launch {
                                    while (true) {
                                        val p = repo.downloadPercent
                                        status = if (p >= 0) "下载中 $p%" else "准备中…"
                                        kotlinx.coroutines.delay(300)
                                    }
                                }
                                val data = repo.downloadFileMsg(
                                    glm.fileUrl, glm.fileKey ?: "", glm.fileIv ?: ""
                                )
                                tickerG.cancel()
                                if (data == null) {
                                    withContext(Dispatchers.Main) { status = "下载或解密失败" }
                                    return@launch
                                }
                                val ok = runCatching {
                                    val dir = java.io.File(
                                        android.os.Environment.getExternalStoragePublicDirectory(
                                            android.os.Environment.DIRECTORY_DOWNLOADS
                                        ), "Relay"
                                    )
                                    dir.mkdirs()
                                    val f = java.io.File(dir, glm.fileName.ifEmpty { "file_${glm.rid}" })
                                    f.writeBytes(data)
                                    android.media.MediaScannerConnection.scanFile(
                                        ctx, arrayOf(f.absolutePath), null, null
                                    )
                                    true
                                }.getOrDefault(false)
                                withContext(Dispatchers.Main) {
                                    status = if (ok) "已保存到 Downloads/Relay/${glm.fileName}"
                                             else "保存失败"
                                }
                            }
                            gLongPress = null
                        }
                    }
                    if (!glm.imgUrl.isNullOrEmpty()) {
                        SettingRow("保存图片") {
                            val b = repo.loadImageCache(glm.rid)
                            if (b == null) status = "图片还没下载好"
                            else scope.launch(Dispatchers.IO) {
                                runCatching {
                                    val dir = java.io.File(
                                        android.os.Environment.getExternalStoragePublicDirectory(
                                            android.os.Environment.DIRECTORY_PICTURES
                                        ), "Relay"
                                    )
                                    dir.mkdirs()
                                    val f = java.io.File(dir, "relay_${glm.rid}.jpg")
                                    f.writeBytes(b)
                                    android.media.MediaScannerConnection.scanFile(
                                        ctx, arrayOf(f.absolutePath), null, null
                                    )
                                }
                                withContext(Dispatchers.Main) { status = "已保存到 Pictures/Relay" }
                            }
                            gLongPress = null
                        }
                    }
                    SettingRow("引用") {
                        gQuote = glm
                        gLongPress = null
                    }
                    SettingRow("仅本机删除", danger = true) {
                        repo.deleteMessageLocal(glm.rid)
                        gLongPress = null
                    }
                }
            },
            confirmButton = { TextButton(onClick = { gLongPress = null }) { Text("关闭") } }
        )
    }

    if (showMembers) {
        AlertDialog(
            onDismissRequest = { showMembers = false },
            title = { Text("群成员 · ${liveGroup.members.size} 人") },
            text = {
                Column {
                    liveGroup.members.forEach { m ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            val mc = repo.contactByUid(m.uid)
                            // 优先用联系人的实时昵称/备注，拿不到才回退到群快照里的名字
                            val showName = mc?.let { repo.displayName(it) } ?: m.name
                            AvatarBox(mc?.id ?: m.uid, showName, 28.dp, repo)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(showName, fontSize = 13.sp)
                                val seenAt = mc?.let { repo.lastSeen(it.id) } ?: 0L
                                val onlineNow = seenAt > 0 && System.currentTimeMillis() - seenAt < 180_000L
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (mc != null) {
                                        Box(
                                            Modifier.size(6.dp)
                                                .clip(androidx.compose.foundation.shape.CircleShape)
                                                .background(
                                                    if (onlineNow) Color(0xFF2FBF71)
                                                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                                                )
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            if (onlineNow) "在线" else "离线",
                                            fontSize = 9.sp,
                                            color = if (onlineNow) Color(0xFF2FBF71)
                                            else MaterialTheme.colorScheme.outline
                                        )
                                        Spacer(Modifier.width(6.dp))
                                    }
                                    if (liveGroup.muted.contains(m.uid)) {
                                        Text("已禁言", fontSize = 9.sp, color = Color(0xFFC77E12))
                                    }
                                }
                            }
                            val mcRow = repo.contactByUid(m.uid)
                            val isFriend = mcRow != null && repo.isConfirmed(mcRow.id)
                            if (m.uid != myUid && !isFriend) {
                                TextButton(onClick = {
                                    scope.launch {
                                        val r = repo.addFriendFromGroup(liveGroup.gid, m.uid)
                                        status = r.fold(
                                            { "已向 $it 发送好友申请" },
                                            { "失败：${it.message}" }
                                        )
                                    }
                                }) { Text("加好友", fontSize = 10.sp) }
                            }
                            val manageable = repo.canManage(liveGroup, m.uid)
                            if (m.uid != myUid) {
                                val isMuted = liveGroup.muted.contains(m.uid)
                                if (manageable) {
                                    TextButton(onClick = {
                                        scope.launch {
                                            repo.setMuted(group.gid, m.uid, !isMuted)
                                                .onSuccess { status = if (isMuted) "已解禁 ${m.name}" else "已禁言 ${m.name}" }
                                                .onFailure { status = "失败：${it.message}" }
                                        }
                                    }) {
                                        Text(
                                            if (isMuted) "解禁" else "禁言",
                                            fontSize = 10.sp,
                                            color = if (isMuted) MaterialTheme.colorScheme.primary
                                            else Color(0xFFC77E12)
                                        )
                                    }
                                }
                                if (manageable) TextButton(onClick = {
                                    scope.launch {
                                        repo.removeGroupMember(group.gid, m.uid)
                                            .onSuccess { status = "已移除 ${m.name}"; showMembers = false }
                                            .onFailure { status = "失败：${it.message}" }
                                    }
                                }) { Text("移除", fontSize = 10.sp, color = MaterialTheme.colorScheme.error) }
                            } else {
                                Text("我", fontSize = 10.sp, color = MaterialTheme.colorScheme.outline)
                            }
                            if (m.uid == liveGroup.ownerUid) {
                                Spacer(Modifier.width(4.dp))
                                Text("群主", fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showMembers = false }) { Text("关闭") } }
        )
    }

    if (showTransfer) {
        AlertDialog(
            onDismissRequest = { showTransfer = false; transferTarget = null },
            title = { Text("转让群主") },
            text = {
                Column {
                    if (transferTarget == null) {
                        Text("选择新的群主", fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.outline)
                        Spacer(Modifier.height(6.dp))
                        transferCandidates.forEach { m ->
                            Row(
                                Modifier.fillMaxWidth().clickable { transferTarget = m }
                                    .padding(vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val mc = repo.contactByUid(m.uid)
                            // 优先用联系人的实时昵称/备注，拿不到才回退到群快照里的名字
                            val showName = mc?.let { repo.displayName(it) } ?: m.name
                            AvatarBox(mc?.id ?: m.uid, showName, 28.dp, repo)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(showName, fontSize = 13.sp)
                                val seenAt = mc?.let { repo.lastSeen(it.id) } ?: 0L
                                val onlineNow = seenAt > 0 && System.currentTimeMillis() - seenAt < 180_000L
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (mc != null) {
                                        Box(
                                            Modifier.size(6.dp)
                                                .clip(androidx.compose.foundation.shape.CircleShape)
                                                .background(
                                                    if (onlineNow) Color(0xFF2FBF71)
                                                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                                                )
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            if (onlineNow) "在线" else "离线",
                                            fontSize = 9.sp,
                                            color = if (onlineNow) Color(0xFF2FBF71)
                                            else MaterialTheme.colorScheme.outline
                                        )
                                        Spacer(Modifier.width(6.dp))
                                    }
                                    if (liveGroup.muted.contains(m.uid)) {
                                        Text("已禁言", fontSize = 9.sp, color = Color(0xFFC77E12))
                                    }
                                }
                            }
                                Text("›", fontSize = 16.sp,
                                    color = MaterialTheme.colorScheme.outline)
                            }
                        }
                    } else {
                        Text(
                            "确认把「${liveGroup.name}」的群主转让给 ${transferTarget?.name ?: ""}？",
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "转让后你将失去管理权限，且 24 小时内不能再次转让。",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val t = transferTarget
                    if (t == null) {
                        showTransfer = false
                    } else {
                        scope.launch {
                            repo.transferOwner(group.gid, t.uid)
                                .onSuccess { status = "群主已转让给 ${t.name}" }
                                .onFailure { status = "${it.message}" }
                            showTransfer = false
                            transferTarget = null
                        }
                    }
                }) { Text(if (transferTarget == null) "取消" else "确认转让") }
            },
            dismissButton = {
                if (transferTarget != null) {
                    TextButton(onClick = { transferTarget = null }) { Text("返回") }
                }
            }
        )
    }

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text("添加成员") },
            text = {
                Column {
                    if (addCandidates.isEmpty()) {
                        Text("没有可添加的联系人", fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.outline)
                    }
                    addCandidates.take(10).forEach { c ->
                        Row(Modifier.fillMaxWidth().clickable {
                            scope.launch {
                                repo.addGroupMember(group.gid, c.uid)
                                    .onSuccess { status = "已添加 ${repo.displayName(c)}"; showAdd = false }
                                    .onFailure { status = "失败：${it.message}" }
                            }
                        }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(repo.displayName(c), fontSize = 13.sp)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAdd = false }) { Text("关闭") } }
        )
    }
}

/**
 * 头像裁剪：正方形取景框 + 双指缩放 + 拖动，确定后按取景框区域裁剪。
 * 强制 1:1，超出部分自动裁掉。
 */
@Composable
private fun AvatarCropDialog(
    source: android.graphics.Bitmap,
    onCancel: () -> Unit,
    onConfirm: (android.graphics.Bitmap) -> Unit,
) {
    var scale by remember { mutableStateOf(1f) }
    var offsetX by remember { mutableStateOf(0f) }
    var offsetY by remember { mutableStateOf(0f) }
    var boxPx by remember { mutableStateOf(0f) }

    Dialog(onDismissRequest = onCancel) {
        Column(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("调整头像", fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            Text("双指缩放，拖动调整位置", fontSize = 10.sp,
                color = MaterialTheme.colorScheme.outline)
            Spacer(Modifier.height(12.dp))

            // 取景框：正方形，裁剪时按这个区域截取
            BoxWithConstraints(
                Modifier.fillMaxWidth().aspectRatio(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(androidx.compose.ui.graphics.Color.Black)
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(1f, 5f)
                            offsetX += pan.x
                            offsetY += pan.y
                        }
                    }
            ) {
                boxPx = constraints.maxWidth.toFloat()
                val side = constraints.maxWidth.toFloat()
                androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                    val bmpW = source.width.toFloat()
                    val bmpH = source.height.toFloat()
                    // 基准缩放：让短边刚好铺满取景框
                    val base = side / minOf(bmpW, bmpH)
                    val s = base * scale
                    val drawW = bmpW * s
                    val drawH = bmpH * s
                    // 居中 + 用户偏移，限制在不让图片露出空白
                    val maxOffX = ((drawW - side) / 2f).coerceAtLeast(0f)
                    val maxOffY = ((drawH - side) / 2f).coerceAtLeast(0f)
                    val ox = offsetX.coerceIn(-maxOffX, maxOffX)
                    val oy = offsetY.coerceIn(-maxOffY, maxOffY)
                    val left = (side - drawW) / 2f + ox
                    val top = (side - drawH) / 2f + oy
                    drawImage(
                        image = source.asImageBitmap(),
                        srcOffset = androidx.compose.ui.unit.IntOffset.Zero,
                        srcSize = androidx.compose.ui.unit.IntSize(source.width, source.height),
                        dstOffset = androidx.compose.ui.unit.IntOffset(
                            left.toInt(), top.toInt()
                        ),
                        dstSize = androidx.compose.ui.unit.IntSize(
                            drawW.toInt(), drawH.toInt()
                        ),
                        filterQuality = androidx.compose.ui.graphics.FilterQuality.High
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onCancel) { Text("取消") }
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    val side = boxPx
                    if (side <= 0f) { onCancel(); return@Button }
                    val bmpW = source.width.toFloat()
                    val bmpH = source.height.toFloat()
                    val base = side / minOf(bmpW, bmpH)
                    val s = base * scale
                    val drawW = bmpW * s
                    val drawH = bmpH * s
                    val maxOffX = ((drawW - side) / 2f).coerceAtLeast(0f)
                    val maxOffY = ((drawH - side) / 2f).coerceAtLeast(0f)
                    val ox = offsetX.coerceIn(-maxOffX, maxOffX)
                    val oy = offsetY.coerceIn(-maxOffY, maxOffY)
                    // 取景框左上角在图片坐标系里的位置
                    val srcX = ((maxOffX - ox) / s).coerceIn(0f, (bmpW - side / s).coerceAtLeast(0f))
                    val srcY = ((maxOffY - oy) / s).coerceIn(0f, (bmpH - side / s).coerceAtLeast(0f))
                    val srcSide = (side / s).coerceAtMost(minOf(bmpW, bmpH))
                    val x = srcX.toInt().coerceIn(0, (bmpW - srcSide).toInt().coerceAtLeast(0))
                    val y = srcY.toInt().coerceIn(0, (bmpH - srcSide).toInt().coerceAtLeast(0))
                    val sideInt = srcSide.toInt().coerceAtLeast(1)
                    val cropped = android.graphics.Bitmap.createBitmap(
                        source,
                        x.coerceAtMost(bmpW.toInt() - 1),
                        y.coerceAtMost(bmpH.toInt() - 1),
                        sideInt.coerceAtMost(bmpW.toInt() - x),
                        sideInt.coerceAtMost(bmpH.toInt() - y)
                    )
                    onConfirm(cropped)
                }) { Text("确定") }
            }
        }
    }
}

/**
 * 启动密码页。密码不落盘，只用来派生密钥；错误 5 次后延迟放大，防暴力试。
 */
private fun fmtSize(bytes: Long): String = when {
    bytes <= 0L -> "—"
    bytes < 1024 -> "${bytes}B"
    bytes < 1024 * 1024 -> "${bytes / 1024}KB"
    else -> String.format("%.1fMB", bytes / 1024.0 / 1024.0)
}

@Composable
private fun LockScreen(
    repo: Repo,
    onWiped: () -> Unit = {},
    onUnlocked: () -> Unit,
) {
    var pass by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    // 计数与冷却都从磁盘读：杀进程重开也逃不掉
    var fails by remember { mutableStateOf(AppLock.failCount(repo)) }
    var busy by remember { mutableStateOf(false) }
    var cooldownUntil by remember { mutableStateOf(AppLock.lockUntil(repo)) }

    // 冷却倒计时显示
    LaunchedEffect(cooldownUntil) {
        while (cooldownUntil > System.currentTimeMillis()) {
            val left = (cooldownUntil - System.currentTimeMillis() + 999) / 1000
            err = "请等 ${left} 秒后再试（已失败 $fails 次）"
            delay(500)
        }
    }

    fun submit() {
        if (System.currentTimeMillis() < AppLock.lockUntil(repo)) return
        if (busy || pass.length < 4) return
        busy = true
        val ok = AppLock.unlock(repo, pass)
        busy = false
        if (ok && AppLock.isDuress()) {
            // 应急密码 = 本地重置：立刻抹掉全部本地数据后重启
            pass = ""
            val wiped = AppLock.panicWipe(repo)
            android.util.Log.i("LCSCRYPT", "应急密码触发清理：$wiped")
            onWiped()
            return
        }
        if (ok) {
            pass = ""
            AppLock.clearFail(repo)
            onUnlocked()
        } else {
            fails = AppLock.bumpFail(repo)
            cooldownUntil = AppLock.lockUntil(repo)
            pass = ""
            err = "密码错误（第 $fails 次）"
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val lockCol = MaterialTheme.colorScheme.primary
            androidx.compose.foundation.Canvas(Modifier.size(72.dp)) {
                val w = size.width; val h = size.height
                val p0 = androidx.compose.ui.geometry.Offset(w * 0.30f, h * 0.68f)
                val p1 = androidx.compose.ui.geometry.Offset(w * 0.50f, h * 0.37f)
                val p2 = androidx.compose.ui.geometry.Offset(w * 0.70f, h * 0.68f)
                val col = lockCol
                drawLine(col, p0, p1, strokeWidth = w * 0.028f,
                    cap = androidx.compose.ui.graphics.StrokeCap.Round)
                drawLine(col, p1, p2, strokeWidth = w * 0.028f,
                    cap = androidx.compose.ui.graphics.StrokeCap.Round)
                drawCircle(col, w * 0.043f, p0)
                drawCircle(col, w * 0.043f, p2)
                drawCircle(col, w * 0.068f, p1)
            }
            Spacer(Modifier.height(20.dp))
            Text("Relay 已锁定", fontSize = 18.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            Text("输入启动密码", fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
            Spacer(Modifier.height(20.dp))
            OutlinedTextField(
                value = pass,
                onValueChange = { if (it.length <= 32) pass = it },
                singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Password
                ),
                modifier = Modifier.fillMaxWidth()
            )
            if (err.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(err, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = { submit() },
                enabled = !busy && pass.length >= 4,
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (busy) "解锁中…" else "解锁") }
        }
    }
}

/** 设置/修改启动密码与应急密码。 */
@Composable
private fun LockSetupDialog(repo: Repo, onClose: () -> Unit) {
    val enabled = AppLock.isEnabled(repo)
    var oldPass by remember { mutableStateOf("") }
    var p1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    var duress by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (enabled) "修改启动密码" else "设置启动密码") },
        text = {
            Column {
                Text(
                    "密码不保存在本机，只用来派生解密密钥。忘记后无法找回。",
                    fontSize = 10.sp, color = MaterialTheme.colorScheme.outline
                )
                Spacer(Modifier.height(10.dp))
                if (enabled) {
                    OutlinedTextField(
                        value = oldPass, onValueChange = { oldPass = it },
                        singleLine = true, label = { Text("当前密码") },
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                }
                OutlinedTextField(
                    value = p1, onValueChange = { p1 = it },
                    singleLine = true, label = { Text("新密码（≥4 位）") },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = p2, onValueChange = { p2 = it },
                    singleLine = true, label = { Text("再输一次") },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = duress, onValueChange = { duress = it },
                    singleLine = true, label = { Text("应急密码（可选）") },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "输入应急密码也能进入，但看到的是一个空应用。",
                    fontSize = 9.sp, color = MaterialTheme.colorScheme.outline
                )
                if (msg.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(msg, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                // 只约束新密码；登录仍接受 4 位，避免老用户被锁死
                if (p1.length < 6) { msg = "密码至少 6 位"; return@TextButton }
                if (p1 != p2) { msg = "两次输入不一致"; return@TextButton }
                if (duress.isNotBlank() && duress == p1) {
                    msg = "应急密码不能与正常密码相同"; return@TextButton
                }
                if (enabled && p1 == oldPass) {
                    msg = "新密码不能与当前密码相同"; return@TextButton
                }
                val ok = if (enabled) {
                    AppLock.changePassword(repo, oldPass, p1, duress)
                } else {
                    AppLock.setup(repo, p1, duress)
                }
                if (ok) {
                    onClose()
                    // 立刻回到锁屏，用户能马上看到效果并验证密码
                    if (repo.kvGetLong("lock.enabled") > 0L) {
                        MainActivity.lockRecheck = true
                    }
                } else msg = "操作失败，请检查当前密码"
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } }
    )
}
