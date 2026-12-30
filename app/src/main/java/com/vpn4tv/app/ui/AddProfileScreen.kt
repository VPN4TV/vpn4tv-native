package com.vpn4tv.app.ui

import android.graphics.Bitmap
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import com.vpn4tv.app.R
import com.vpn4tv.app.billing.PlayBilling
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.vpn4tv.app.bg.BoxService
import com.vpn4tv.app.constant.Status
import com.vpn4tv.app.converter.ConfigGenerator
import com.vpn4tv.app.converter.ProxyParser
import com.vpn4tv.app.converter.TelegramProxy
import com.vpn4tv.app.database.Profile
import com.vpn4tv.app.database.ProfileManager
import com.vpn4tv.app.database.Settings
import com.vpn4tv.app.database.TypedProfile
import kotlinx.coroutines.*
import org.json.JSONObject
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import androidx.tv.material3.Text as TvText
import java.io.File
import java.net.URL
import java.util.UUID

/** The QR's colours: black modules on white, in both themes and on TV. */
internal const val QR_DARK = 0xFF000000.toInt()
internal const val QR_LIGHT = 0xFFFFFFFF.toInt()

@Composable
fun AddProfileScreen(
    onBack: () -> Unit,
    onProfileAdded: () -> Unit,
    onLanImport: () -> Unit = {},
    onConnect: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val connect by rememberUpdatedState(onConnect)
    val own = remember { OwnKey(context, scope) { connect() } }
    LaunchedEffect(own) { own.find() }
    // TV: the code in focus from the start, so TalkBack reads it at once; asked
    // again for a moment, a request during the enter transition is dropped.
    val codeFocus = remember { FocusRequester() }
    var codeFocused by remember { mutableStateOf(false) }
    if (Device.isTv) {
        LaunchedEffect(Unit) {
            repeat(10) {
                delay(200)
                if (codeFocused) return@LaunchedEffect
                runCatching { codeFocus.requestFocus() }
            }
        }
    }
    ScreenScaffold(
        title = stringResource(if (rememberBuysInPlay()) R.string.title_buy_or_add_key else R.string.title_add_subscription),
        onBack = onBack,
        // TV: beside the title. Above the code it took the height the code and the Play terms need, and the line
        // about the connection was off the screen (seen on the Mi Box, 2026-12-28).
        actions = { if (Device.isTv) OwnKeyHint(own) },
    ) { padding ->
        AddKeyContent(
            onProfileAdded = onProfileAdded,
            onLanImport = onLanImport,
            own = own,
            codeFocus = codeFocus,
            onCodeFocused = { codeFocused = true },
            // Phone and tablet: the bot button and the hints no wider than a
            // readable column on a wide window.
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)
                .padding(horizontal = if (Device.isTv) 0.dp else 24.dp).readableWidth(ContentWidth.button + 80.dp),
        )
    }
}

/**
 * A key of ours that is on the device already: whoever comes back after paying needs no second one, the same link
 * works again (a customer's TV, 2026-12-28). The add-key screen says so and refreshes and connects with one button.
 */
class OwnKey internal constructor(
    private val context: android.content.Context,
    private val scope: CoroutineScope,
    private val onConnect: () -> Unit,
) {
    var key by mutableStateOf<Profile?>(null)
        private set
    var renewing by mutableStateOf(false)
        private set

    /** Why the last try did not work; the line about the connection says it. */
    var problem by mutableStateOf<String?>(null)
        private set

    /** Another key is being added or is there: nothing more to say about this one. */
    var past by mutableStateOf(false)

    suspend fun find() {
        key = withContext(Dispatchers.IO) {
            runCatching {
                val own = ProfileManager.list().filter {
                    it.typed.type == TypedProfile.Type.Remote && com.vpn4tv.app.converter.HwidService.ownServer(it.typed.remoteURL)
                }
                own.firstOrNull { it.id == Settings.selectedProfile } ?: own.firstOrNull()
            }.getOrNull()
        }
    }

    fun renewAndConnect() {
        val key = key ?: return
        if (renewing || past) return
        renewing = true
        problem = null
        scope.launch {
            val why = withContext(Dispatchers.IO) {
                try {
                    val outcome = com.vpn4tv.app.converter.SubscriptionUpdater.update(
                        context, key, mirrorFirst = com.vpn4tv.app.converter.PairingPoller.byMirror,
                    )
                    val expire = outcome.userInfo?.expireEpochSec ?: 0
                    if (expire > 0 && expire * 1000 < System.currentTimeMillis()) {
                        return@withContext "${key.name}: ${context.getString(R.string.subscription_expired)}"
                    }
                    Settings.selectedProfile = key.id
                    // The VPN this screen has turned off may still be on its way down.
                    withTimeoutOrNull(30_000) { while (BoxService.globalStatus.value == Status.Stopping) delay(200) }
                    com.vpn4tv.app.converter.SubscriptionUpdater.applyToRunningService(key, outcome)
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("AddProfile", "the key was not refreshed: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
                    context.getString(R.string.error_key_update_failed)
                }
            }
            renewing = false
            if (why == null) onConnect() else problem = why
        }
    }
}

/** [OwnKey] in words, with its button: one row on TV, for the title's row; one under the other on a phone. */
@Composable
private fun OwnKeyHint(own: OwnKey) {
    if (own.key == null || own.past) return
    val hint = stringResource(R.string.add_key_already_here)
    val action = stringResource(R.string.action_refresh_and_connect)
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    if (Device.isTv) {
        val type = TvMaterialTheme.typography
        Row(
            Modifier.padding(start = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // What the title and the button leave: one line or two, of about the same length.
            TvText(
                hint, style = type.bodyMedium.copy(lineBreak = LineBreak.Heading), color = color,
                textAlign = TextAlign.End, modifier = Modifier.weight(1f, fill = false),
            )
            // TalkBack on a TV reads only what has the focus.
            TvOutlinedButton(
                onClick = { own.renewAndConnect() },
                modifier = Modifier.semantics { contentDescription = "$hint $action" },
                focusedScale = 1.03f,
            ) {
                if (own.renewing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else TvText(action, style = type.bodyMedium)
            }
        }
    } else {
        Text(hint, style = MaterialTheme.typography.bodyMedium, color = color, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = { own.renewAndConnect() }, enabled = !own.renewing) {
            if (own.renewing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(action)
        }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Adding a key through the bot: the code and the QR, the wait for the bot's
 * answer, the import. The add-key screen shows it, and on TV so does Home
 * while there is no key at all: the first screen is then also the last one
 * before the TV's home screen (Google's TV navigation, "Fixed start
 * destination"), with no empty Home under it.
 *
 * TV: the code with its instructions is one stop for the remote ([codeFocus]
 * asks for it, [onCodeFocused] says it has it), so TalkBack reads all of it,
 * the code digit by digit; the status line is read out as it changes.
 */
@Composable
fun AddKeyContent(
    onProfileAdded: () -> Unit,
    onLanImport: () -> Unit,
    own: OwnKey? = null,
    modifier: Modifier = Modifier,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    codeFocus: FocusRequester? = null,
    onCodeFocused: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // Saved with the screen: a turn, a theme change or the system dropping the
    // app while the user is in Telegram recreate the screen (a keyboard or a
    // box's remote waking up no longer does: configChanges in the manifest),
    // and the bot answers the code it was sent; a new code and uuid would leave
    // this screen waiting for ever.
    // The ids themselves outlive the screen: the same ones for half an hour (PairingCode).
    val uuid = rememberSaveable { com.vpn4tv.app.converter.PairingCode.current(context).uuid }
    val code10 = rememberSaveable { com.vpn4tv.app.converter.PairingCode.current(context).digits }
    val formattedCode = remember(code10) {
        "${code10[0]} ${code10.substring(1, 4)} ${code10.substring(4, 7)} ${code10.substring(7)}"
    }
    // Google Play country (5.8.0): outside Russia and India the key is bought in Play, and the bot opens with
    // the mark gp_ in front of the device's id (the bot then offers to set up, purchase only behind «Не хочу
    // разбираться», owner 2026-12-03). Where Play sells nothing (Iran) the mark is nb_ and the bot sells as in
    // Russia (5.8.3). The country kept from the last time is used until Play answers again. The app's version and
    // Android's follow the id.
    val playCountry by produceState(PlayBilling.knownCountry()) { value = PlayBilling.country() }
    val inPlay = PlayBilling.buysInPlay(playCountry)
    val botStart = remember(playCountry, uuid) { PlayBilling.botStart(playCountry, uuid) }

    // The Telegram name the bot sent is kept as well; the rest starts afresh
    // (an import cut off by the recreation is redone from the server's copy).
    var userName by rememberSaveable { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf(userName ?: "") }
    var isAdding by remember { mutableStateOf(false) }
    var isDone by remember { mutableStateOf(false) }
    // One import per screen: the server gives a key again for 3 minutes
    // (redeliver=1), and the resume poll and the loop's poll may both get it —
    // it must not be added twice. Cleared when an import fails, so the key
    // given again is tried again.
    val importStarted = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // A key whose import failed comes again from the server for 3 minutes: it
    // is tried twice more, then only a different key from the bot is taken
    // (as on the iPhone; no flicker of error and adding for 3 minutes).
    val failedConfigs = remember { java.util.concurrent.atomic.AtomicReference<List<String>?>(null) }
    val failedRepeats = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    fun mayImport(configs: List<String>): Boolean {
        if (isDone || !importStarted.compareAndSet(false, true)) return false
        if (configs == failedConfigs.get() && failedRepeats.getAndIncrement() >= 2) {
            importStarted.set(false)
            return false
        }
        return true
    }
    fun importFailed(configs: List<String>) {
        if (failedConfigs.getAndSet(configs) != configs) failedRepeats.set(0)
        importStarted.set(false)
    }
    // Retry progress shown in red while subscription fetch is timing out —
    // user sees "Попытка N/10 (через резервный сервер)" instead of a frozen UI.
    var retryInfo by remember { mutableStateOf<com.vpn4tv.app.converter.HwidService.RetryProgress?>(null) }
    val poller = remember {
        com.vpn4tv.app.converter.PairingPoller(
            ask = com.vpn4tv.app.converter.PairingPoller.Companion::request, addresses = ::pollAddresses, doors = PollDoors,
        )
    }
    val link by poller.link.collectAsState()
    // Our proxy for those whose Telegram does not open. A phone opens it at once; a TV shows the page with it instead
    // of the bot's QR: two codes side by side, and nobody knows which one is for what.
    val proxy by poller.proxy.collectAsState()
    var proxyOnTv by remember { mutableStateOf(false) }
    val proxyHere = proxy?.takeIf { proxyOnTv && !isAdding && !isDone }
    // The ids count as seen for as long as they are on the screen.
    LaunchedEffect(uuid) {
        while (true) {
            com.vpn4tv.app.converter.PairingCode.seen(context, com.vpn4tv.app.converter.PairingCode(uuid, code10))
            delay(60_000)
        }
    }
    // No connection to our server (the provider blocks it, no internet, a wrong date), or half a minute without an
    // answer of it: the import over the local network is offered, the only way in that needs no internet. It goes
    // when the connection is there, but not from under the remote's focus.
    var lanFocused by remember { mutableStateOf(false) }
    var showLanFallback by remember { mutableStateOf(false) }
    LaunchedEffect(link, lanFocused) {
        when (link) {
            com.vpn4tv.app.converter.PairingLink.Connected -> if (!lanFocused) showLanFallback = false
            com.vpn4tv.app.converter.PairingLink.NoConnection -> showLanFallback = true
            com.vpn4tv.app.converter.PairingLink.Connecting -> { delay(30_000); showLanFallback = true }
        }
    }

    // Disconnect any active session before we start polling. A user adding
    // a SECOND subscription was seeing "бесконечное ожидание" because the
    // VPN tunnel was routing api.vpn4tv.com through the old server — which
    // may block / rate-limit the bot API or just fail DNS for the control
    // plane. Tearing the tunnel down first makes /poll hit the underlying
    // network directly. No-op if nothing is running.
    LaunchedEffect(Unit) {
        if (BoxService.globalStatus.value == Status.Started) {
            BoxService.stop()
        }
    }

    // Asked anew when the app comes back (after Telegram on a phone): a question that was open while Android held
    // the app frozen is dead, and the server gives a key again for three minutes.
    var resumes by remember { mutableIntStateOf(0) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        var shown = false
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                if (shown) {
                    poller.startAnew()
                    resumes++
                }
                shown = true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun keyAdded() {
        com.vpn4tv.app.converter.PairingCode.used(context)
        isDone = true
        status = "done"
        scope.launch { delay(1000); onProfileAdded() }
    }

    SideEffect { own?.past = isAdding || isDone }
    LaunchedEffect(own?.problem) { own?.problem?.let { status = "error:$it" } }

    // Both ids at the same time: the QR's and the digits'. Not while a key is being added: a second key for the same
    // code would be taken from the server only to be dropped.
    LaunchedEffect(resumes, isDone, isAdding) {
        if (isDone || isAdding) return@LaunchedEffect
        // Not through a tunnel that is being taken down: a connection made there breaks a moment later.
        withTimeoutOrNull(5_000) { while (BoxService.globalStatus.value != Status.Stopped) delay(100) }
        val onConfigArrived: (List<String>) -> Unit = onConfigArrived@{ configs ->
            if (!mayImport(configs)) return@onConfigArrived
            isAdding = true
            status = "adding"
            // Not a child of the questions: the import goes on when they start anew.
            scope.launch(Dispatchers.IO) {
                var errorMsg = ""
                val added = processConfigs(
                    context, configs, userName,
                    onError = { errorMsg = it },
                    onProgress = { retryInfo = it },
                )
                withContext(Dispatchers.Main) {
                    retryInfo = null
                    if (added) {
                        keyAdded()
                    } else {
                        importFailed(configs)
                        isAdding = false
                        status = if (errorMsg.isNotEmpty()) "error:$errorMsg" else "failed"
                    }
                }
            }
        }
        for (id in listOf(uuid, code10)) {
            launch {
                poller.listen(id) { json ->
                    handlePollResponse(json, context, scope,
                        onUserInfo = { name -> userName = name; status = name },
                        onConfig = onConfigArrived)
                }
            }
        }
    }

    // QR encoding + ICU charset init can block main thread >5s on slow
    // TV SoCs (Xiaomi MiTV ANR, vc50307). Generate off-thread, in the screen's
    // own pixels (see QrImage).
    // TV beside the Play terms (5.8.0): a smaller QR, so both columns fit a 540 dp high screen.
    // 170 and 204, where it was 160 and 200: with the app's version in the link the code is 37 modules wide and no
    // longer 33, and at these sizes a module is as many pixels as before, on a 720p TV (5 and 6) as on a 1080p one
    // (7 and 9), so a phone reads the code from as far.
    val qrSize = if (Device.isTv) (if (inPlay) 170.dp else 204.dp) else 180.dp
    val qrPixels = with(LocalDensity.current) { qrSize.roundToPx() }
    val qrBitmap by produceState<Bitmap?>(initialValue = null, botStart, qrPixels) {
        value = withContext(Dispatchers.Default) {
            generateQrBitmap("https://telegram.me/VPN4TV_Bot?start=$botStart", qrPixels)
        }
    }
    val colors = MaterialTheme.colorScheme
    val state = com.vpn4tv.app.ui.theme.LocalStateColors.current
    var showQr by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = verticalArrangement,
    ) {
        val playHere = inPlay && !isDone
        // TV beside the Play terms: the screen is full to the last line, no height to spare.
        val tight = playHere && Device.isTv
        if (!tight) Spacer(Modifier.height(16.dp))
        if (!Device.isTv) own?.let { OwnKeyHint(it) }
        val statusText = when {
            status == "" -> stringResource(
                when (link) {
                    com.vpn4tv.app.converter.PairingLink.Connecting -> R.string.add_connecting
                    com.vpn4tv.app.converter.PairingLink.Connected -> R.string.add_waiting
                    com.vpn4tv.app.converter.PairingLink.NoConnection -> R.string.add_no_connection
                },
            )
            status == "adding" -> stringResource(R.string.add_adding)
            status == "done" -> stringResource(R.string.add_success)
            status == "failed" -> stringResource(R.string.add_failed)
            status.startsWith("error:") -> status.removePrefix("error:")
            else -> status // user name from Telegram
        }
        val statusColor = when {
            isDone -> state.connected
            status.startsWith("error:") || status == "failed" -> state.danger
            status == "" && link == com.vpn4tv.app.converter.PairingLink.NoConnection -> state.danger
            userName != null -> colors.primary
            else -> colors.onSurfaceVariant
        }
        // The connection to the server, then the import. Under everything else; [tight]: right under the code, where
        // the Play terms cannot push it off the screen, the spinner beside the words.
        val progress: @Composable () -> Unit = {
            // TalkBack says "Adding the key…", "Key added!" or the error
            // as it comes, wherever the focus is.
            val announced = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            val retry: @Composable () -> Unit = {
                retryInfo?.takeIf { isAdding && it.attempt > 1 }?.let { p ->
                    val src = if (p.mirror) stringResource(R.string.add_retry_mirror)
                              else stringResource(R.string.add_retry_primary)
                    val text = "${stringResource(R.string.add_retry_prefix)} ${p.attempt}/${p.maxAttempts} ($src)"
                    if (Device.isTv) {
                        TvText(text, style = TvMaterialTheme.typography.labelSmall, color = state.danger, textAlign = TextAlign.Center)
                    } else {
                        Text(text, fontSize = 14.sp, color = state.danger, textAlign = TextAlign.Center)
                    }
                    if (!tight) Spacer(Modifier.height(8.dp))
                }
            }
            if (tight) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (isAdding) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    TvText(statusText, style = TvMaterialTheme.typography.bodyMedium, color = statusColor,
                        textAlign = TextAlign.Center, modifier = announced)
                }
                retry()
            } else {
                if (isAdding) {
                    CircularProgressIndicator(modifier = Modifier.size(32.dp))
                    Spacer(Modifier.height(8.dp))
                }
                retry()
                if (Device.isTv) {
                    TvText(statusText, style = TvMaterialTheme.typography.bodyLarge, color = statusColor,
                        textAlign = TextAlign.Center, modifier = announced)
                } else {
                    Text(statusText, fontSize = 16.sp, color = statusColor, textAlign = TextAlign.Center, modifier = announced)
                }
            }
        }
        val purchase: @Composable (Modifier) -> Unit = { m ->
            PlayPurchaseSection(onKeyAdded = { keyAdded() }, modifier = m)
        }
        if (playHere && !Device.isTv) {
            purchase(Modifier)
            Spacer(Modifier.height(24.dp))
        }
        if (Device.isTv) {
            // TV: the code is typed in Telegram on a phone, or the QR is
            // scanned with it. One focus stop: TalkBack on
            // a TV reads only what has the focus, so the whole block is
            // said at once, the code digit by digit (Google's TV TalkBack
            // check: a code to enter on another device can be followed
            // character by character); the frame marks the code.
            // [stacked]: the QR above the code, in a column beside the Play terms.
            val tvCode: @Composable (Boolean, Modifier) -> Unit = { stacked, m ->
                var codeFocused by remember { mutableStateOf(false) }
                val sendCode = stringResource(R.string.add_send_code)
                val scanQr = stringResource(R.string.add_scan_qr)
                val enterOnWeb = stringResource(R.string.add_enter_on_web)
                val spoken = "$sendCode $BOT_NAME: ${spokenCode(formattedCode)}. " +
                    "${scanQr.replaceFirstChar { it.uppercase() }}, $enterOnWeb"
                val block = m
                    .then(if (codeFocus != null) Modifier.focusRequester(codeFocus) else Modifier)
                    .onFocusChanged {
                        codeFocused = it.hasFocus
                        if (it.hasFocus) onCodeFocused()
                    }
                    .focusable()
                    .clearAndSetSemantics { contentDescription = spoken }
                val type = TvMaterialTheme.typography
                val texts: @Composable () -> Unit = {
                    TvText(sendCode, style = type.titleMedium, color = colors.onBackground, textAlign = TextAlign.Center)
                    TvText(BOT_NAME, style = type.titleLarge, fontWeight = FontWeight.Bold, color = colors.primary)
                    Spacer(Modifier.height(16.dp))
                    CodeCard(formattedCode, 40.sp, Modifier.tvFocusMark(codeFocused, CodeCardShape, 1.05f))
                    Spacer(Modifier.height(12.dp))
                    TvText(scanQr, style = type.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                    TvText(enterOnWeb, style = type.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                }
                if (stacked) {
                    Column(block, horizontalAlignment = Alignment.CenterHorizontally) {
                        // Its place from the start: it is drawn a moment later, and the code would jump aside.
                        Box(Modifier.size(qrSize)) {
                            Box(Modifier.size(qrSize)) {
                            qrBitmap?.let { bmp -> QrImage(bmp, qrSize, stringResource(R.string.qr_bot_link)) }
                        }
                        }
                        // Little: the code brings a white margin of its own, and the screen is full to the last line.
                        Spacer(Modifier.height(6.dp))
                        texts()
                    }
                } else {
                    Row(block, horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        qrBitmap?.let { bmp -> QrImage(bmp, qrSize, stringResource(R.string.qr_bot_link)) }
                        Spacer(Modifier.width(48.dp))
                        Column(horizontalAlignment = Alignment.CenterHorizontally) { texts() }
                    }
                }
            }
            if (playHere) {
                // Beside each other: one under the other they are taller than the screen, and the code below
                // the terms was cut off (owner on the Mi Box, 2026-12-07: «оно на экран не убирается»).
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(32.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    purchase(Modifier.weight(1f))
                    // The wider column: the code in large digits is about 425 dp.
                    Column(Modifier.weight(1.15f), horizontalAlignment = Alignment.CenterHorizontally) {
                        tvCode(true, Modifier.fillMaxWidth())
                        Spacer(Modifier.height(12.dp))
                        progress()
                    }
                }
            } else if (proxyHere != null) {
                TvTelegramProxy(proxyHere.page(code10), qrSize, qrPixels, onBack = { proxyOnTv = false })
            } else {
                tvCode(false, Modifier.fillMaxWidth())
            }
        } else {
            // Phone: the bot opens right here; a QR on this very screen
            // could only be scanned by another device, so it waits behind
            // a button.
            Text(stringResource(R.string.add_send_code), style = MaterialTheme.typography.titleMedium,
                color = colors.onBackground, textAlign = TextAlign.Center)
            Text(BOT_NAME, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = colors.primary)
            Spacer(Modifier.height(16.dp))
            CodeCard(formattedCode, 28.sp)
            TextButton(onClick = {
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("VPN4TV", code10))
                // Android 13+ confirms a copy itself.
                if (android.os.Build.VERSION.SDK_INT < 33) AppMessages.post(AppMessage.CodeCopied)
            }) {
                Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_copy_code))
            }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { openTelegram(context, "VPN4TV_Bot", botStart) },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Text(stringResource(if (inPlay) R.string.play_setup_telegram else R.string.open_telegram_bot), fontSize = 16.sp)
            }
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.phone_add_hint), style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = { showQr = !showQr }) {
                Text(stringResource(if (showQr) R.string.action_hide_qr else R.string.action_show_qr))
            }
            if (showQr) {
                qrBitmap?.let { bmp ->
                    QrImage(bmp, qrSize, stringResource(R.string.qr_bot_link))
                }
                Text(stringResource(R.string.add_enter_on_web), style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
            }
        }

        if (!tight) {
            Spacer(Modifier.height(24.dp))
            progress()
        }

        // Under everything a finger or the remote may be on its way to: the server names the proxy some seconds after
        // the screen has opened.
        if (Device.isTv && !playHere) {
            val asked = remember { FocusRequester() }
            var wasOpen by remember { mutableStateOf(false) }
            LaunchedEffect(proxyOnTv) {
                if (wasOpen && !proxyOnTv) {
                    withFrameNanos { }
                    runCatching { asked.requestFocus() }
                }
                wasOpen = proxyOnTv
            }
            Spacer(Modifier.height(16.dp))
            // Its place is kept from the start: on Home all this stands in the middle of the screen, and the code
            // would move while a phone reads it.
            Box(Modifier.heightIn(min = 40.dp), contentAlignment = Alignment.Center) {
                if (proxy != null && !proxyOnTv && !isAdding && !isDone) {
                    TvOutlinedButton(
                        onClick = { proxyOnTv = true }, modifier = Modifier.focusRequester(asked), focusedScale = 1.03f,
                    ) {
                        TvText(stringResource(R.string.telegram_proxy_question), style = TvMaterialTheme.typography.bodyMedium)
                    }
                }
            }
        } else if (!Device.isTv && !isAdding && !isDone) {
            proxy?.let { p ->
                Spacer(Modifier.height(16.dp))
                OutlinedButton(onClick = { openTelegramProxy(context, p, code10) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.telegram_proxy_use), fontSize = 16.sp, textAlign = TextAlign.Center)
                }
            }
        }

        // LAN-import fallback: appears with the first sign of no connection to
        // our control server (ISP blocking the bot API / DNS). The Telegram
        // funnel stays primary; this is the escape hatch so a blocked user
        // isn't dead-ended on the very first screen.
        if (showLanFallback && !isAdding && !isDone) {
            Spacer(Modifier.height(24.dp))
            if (Device.isTv) {
                val type = TvMaterialTheme.typography
                TvText(
                    stringResource(R.string.add_lan_fallback_hint), style = type.labelSmall,
                    color = colors.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                TvOutlinedButton(
                    onClick = onLanImport,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp).onFocusChanged { lanFocused = it.hasFocus },
                    focusedScale = 1.03f,
                    fillWidth = true,
                ) {
                    TvText(stringResource(R.string.add_lan_fallback_button), style = type.bodyMedium)
                }
            } else {
                Text(
                    stringResource(R.string.add_lan_fallback_hint),
                    fontSize = 14.sp, color = colors.onSurfaceVariant, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onLanImport, modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp)) {
                    Text(stringResource(R.string.add_lan_fallback_button), fontSize = 16.sp)
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

private const val BOT_NAME = "@VPN4TV_Bot"

private val CodeCardShape = RoundedCornerShape(12.dp)

/**
 * The code for TalkBack: digit by digit, the groups apart as on the screen
 * ("1 234 567 890" is said "1, 2 3 4, 5 6 7, 8 9 0"), not as numbers in the
 * hundreds that nobody can type from.
 */
internal fun spokenCode(code: String): String =
    code.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        .joinToString(", ") { group -> group.toList().joinToString(" ") }

@Composable
private fun CodeCard(code: String, size: androidx.compose.ui.unit.TextUnit, modifier: Modifier = Modifier) {
    if (Device.isTv) {
        TvPanel(modifier = modifier, shape = CodeCardShape) {
            TvText(
                code, style = TvMaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace, textAlign = TextAlign.Center, letterSpacing = 2.sp,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                    .semantics { contentDescription = spokenCode(code) },
            )
        }
        return
    }
    Card(
        modifier = modifier,
        shape = CodeCardShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Text(
            code, fontSize = size, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center, letterSpacing = 2.sp,
            // TalkBack on a phone: the digits one by one, as on TV.
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                .semantics { contentDescription = spokenCode(code) },
        )
    }
}

/** On a TV, in the bot's place: the QR of the [page] with our proxy for Telegram, and what to do with it. */
@Composable
private fun TvTelegramProxy(page: String, qrSize: Dp, qrPixels: Int, onBack: () -> Unit) {
    val qr by produceState<Bitmap?>(initialValue = null, page, qrPixels) {
        value = withContext(Dispatchers.Default) { generateQrBitmap(page, qrPixels) }
    }
    val type = TvMaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val title = stringResource(R.string.telegram_proxy_title)
    val how = stringResource(R.string.telegram_proxy_scan)
    val back = stringResource(R.string.telegram_proxy_back)
    val backFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { backFocus.requestFocus() }
    }
    BackHandler(onBack = onBack)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(qrSize)) { qr?.let { QrImage(it, qrSize, stringResource(R.string.telegram_proxy_qr)) } }
        Spacer(Modifier.width(48.dp))
        Column(Modifier.width(380.dp)) {
            TvText(title, style = type.titleLarge, fontWeight = FontWeight.Bold, color = colors.onBackground)
            Spacer(Modifier.height(12.dp))
            TvText(how, style = type.bodyLarge, color = colors.onSurfaceVariant)
            Spacer(Modifier.height(20.dp))
            // TalkBack on a TV reads only what has the focus.
            TvOutlinedButton(
                onClick = onBack, focusedScale = 1.03f,
                modifier = Modifier.focusRequester(backFocus).semantics { contentDescription = "$title. $how $back" },
            ) {
                TvText(back, style = type.bodyMedium)
            }
        }
    }
}

/** The mirrors of the signed list for an id. Off the main thread: the list is read from storage, or fetched. */
private object PollDoors : com.vpn4tv.app.converter.PairingPoller.Doors {
    private fun path(id: String) = pollAddresses(id).first().removePrefix("https://api.vpn4tv.com")

    override suspend fun known(id: String): List<String> = withContext(Dispatchers.IO) {
        listOfNotNull(com.vpn4tv.app.converter.Mirrors.lastDoor()?.let { it.base + path(id) })
    }

    // Not a child of the question: fetching the list does not end when it is cancelled, and the question's answer
    // must not wait for that.
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    override suspend fun others(id: String): List<String> = kotlinx.coroutines.GlobalScope.async(Dispatchers.IO) {
        com.vpn4tv.app.converter.HwidService.refreshMirrors()
        com.vpn4tv.app.converter.Mirrors.addresses(path(id))
    }.await()

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    override fun answered(url: String) {
        kotlinx.coroutines.GlobalScope.launch(Dispatchers.IO) { com.vpn4tv.app.converter.Mirrors.worked(url) }
    }
}

/** Where an id is asked for: our server and its mirror. */
private fun pollAddresses(id: String): List<String> {
    // redeliver=1: the server keeps a key it handed out for 3 minutes and
    // gives it again to this id's next poll (an answer can be lost on the
    // way, as on a frozen iPhone app, 2026-11-08); safe with importStarted.
    // src=gp: this device buys in Play, so the bot shows its setup-first answer to the 10 digits typed by
    // hand as well (the head keeps the mark for a day); src=nb: Play sells nothing in its country, the bot
    // answers with its prices.
    val src = PlayBilling.pollSource(PlayBilling.knownCountry())
    return com.vpn4tv.app.converter.HwidService.endpointsWithMirror("https://api.vpn4tv.com/poll?uuid=$id&redeliver=1$src")
}

private fun handlePollResponse(
    data: JSONObject,
    context: android.content.Context,
    scope: CoroutineScope,
    onUserInfo: (String) -> Unit,
    onConfig: (List<String>) -> Unit,
) {
    when (data.optString("type")) {
        "user_info" -> {
            val userData = data.optJSONObject("data")
            val name = listOfNotNull(
                userData?.optString("first_name"),
                userData?.optString("last_name")
            ).joinToString(" ")
            onUserInfo(name)
        }
        "vpn_config_processed" -> {
            val configArray = data.optJSONArray("config") ?: return
            val configs = (0 until configArray.length()).map { configArray.getString(it) }
            onConfig(configs)
        }
    }
}

private suspend fun processConfigs(
    context: android.content.Context,
    configs: List<String>,
    userName: String?,
    onError: ((String) -> Unit)? = null,
    onProgress: ((com.vpn4tv.app.converter.HwidService.RetryProgress) -> Unit)? = null,
): Boolean {
    return try {
        // Configs can be URLs (https://...) or direct proxy links (vless://...)
        // Collect all proxy content. Also capture metadata from the first
        // subscription response: profile-title, update interval, support URL.
        // Hiddify-style subscription servers advertise these as HTTP headers.
        val allContent = StringBuilder()
        var remoteUrl = ""
        var headerTitle: String? = null
        var headerUpdateHours: Int? = null

        for (trimmed in configs.flatMap { com.vpn4tv.app.converter.KeyPage.unfold(it.trim()) }) {
            if (com.vpn4tv.app.converter.HwidService.isAddress(trimmed)) {
                val sub = com.vpn4tv.app.converter.HwidService.fetchSubscription(
                    context, trimmed, onProgress, mirrorFirst = com.vpn4tv.app.converter.PairingPoller.byMirror, adding = true,
                )
                // In base64 it would be lost beside the server links the bot may send with it.
                allContent.appendLine(ProxyParser.plainList(sub.body))
                if (remoteUrl.isEmpty()) {
                    remoteUrl = trimmed
                    headerTitle = sub.title
                    headerUpdateHours = sub.updateIntervalHours
                }
            } else {
                // Direct proxy link (vless://, ss://, etc.) or config
                allContent.appendLine(trimmed)
            }
        }

        val content = allContent.toString().trim()
        if (content.isEmpty()) return false

        val proxies = ProxyParser.parseSubscription(content)
        if (proxies.isEmpty()) {
            onError?.invoke("No valid proxies found")
            return false
        }

        val profilesDir = File(context.filesDir, "profiles")
        profilesDir.mkdirs()
        val nextId = ProfileManager.nextFileID()
        val configPath = File(profilesDir, "${nextId}.json").absolutePath

        val result = ConfigGenerator.generateFull(proxies)
        ConfigGenerator.writeAll(configPath, result)

        // Naming priority: HTTP `profile-title` header (the canonical Hiddify
        // convention — decoded from base64 if needed), then the legacy inline
        // `#profile-title:` marker, then the Telegram display name, then the
        // subscription URL host (xo.e0f.cx is a better fallback than a
        // random proxy tag), then the first proxy's tag, then its server host,
        // finally "Key". Deduped via uniqueName so repeat adds get
        // " 2", " 3", … suffixes.
        val inlineTitle = content.lines()
            .firstOrNull { it.startsWith("#profile-title:") }
            ?.substringAfter("#profile-title:")?.trim()
        val urlHost = if (remoteUrl.isNotEmpty()) {
            try { java.net.URL(remoteUrl).host } catch (_: Exception) { "" }
        } else ""
        val firstProxy = proxies.firstOrNull()
        val firstHost = firstProxy?.server?.trim().orEmpty()
        val firstTag = firstProxy?.tag?.trim().orEmpty()
        val baseName = when {
            !headerTitle.isNullOrBlank() -> headerTitle
            !inlineTitle.isNullOrBlank() -> inlineTitle
            !userName.isNullOrBlank() -> userName
            urlHost.isNotEmpty() -> urlHost
            firstTag.isNotEmpty() && !isGenericProxyTag(firstTag) -> firstTag
            firstHost.isNotEmpty() && firstTag.isNotEmpty() -> "$firstTag ($firstHost)"
            firstHost.isNotEmpty() -> firstHost
            firstTag.isNotEmpty() -> firstTag
            else -> "Key"
        }
        val profileName = ProfileManager.uniqueName(baseName)

        val profile = ProfileManager.create(
            Profile(name = profileName, userOrder = ProfileManager.nextOrder()).apply {
                typed.type = if (remoteUrl.isNotEmpty()) TypedProfile.Type.Remote else TypedProfile.Type.Local
                typed.remoteURL = remoteUrl
                typed.path = configPath
                typed.autoUpdate = remoteUrl.isNotEmpty()
                // profile-update-interval header is in hours; TypedProfile
                // stores it in minutes. Clamp to at least 10 minutes so a
                // misconfigured "0" header doesn't spin the updater.
                typed.autoUpdateInterval = headerUpdateHours
                    ?.let { (it.coerceAtLeast(1) * 60) }
                    ?: 60
                typed.lastUpdated = java.util.Date()
            }
        )

        // The key is there: its ids end now, whether or not the screen is still there to say so. The server gives
        // the same key again for three minutes, and a screen opened anew would add it twice.
        com.vpn4tv.app.converter.PairingCode.used(context)

        // Always switch the active profile to the freshly-added one. Users
        // who add a second subscription expect the TV to start using it
        // immediately — leaving the old profile selected made the "add
        // another key" flow look broken ("it says done but nothing changed").
        // The profile row exists now: a failed selection must not report the
        // import as failed, or the server's copy of the key would add it again.
        runCatching { Settings.selectedProfile = profile.id }
            .onFailure { Log.e("AddProfile", "Select the added profile failed", it) }

        Log.d("AddProfile", "Added ${profile.name}: ${proxies.size} proxies (selected)")
        true
    } catch (e: Exception) {
        Log.e("AddProfile", "Failed to process configs: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
        onError?.invoke("${e.javaClass.simpleName}: ${e.message}")
        false
    }
}

/**
 * A QR code as any scanner reads it, whatever the theme: dark modules on a
 * white square with its quiet zone (ZXing's default margin). White modules on
 * a transparent background vanished on the light theme (5.5.0). [size] is in
 * pixels: ZXing makes every module a whole number of them.
 */
internal fun generateQrBitmap(content: String, size: Int): Bitmap? {
    val pixels = qrPixels(content, size) ?: return null
    return try {
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply { setPixels(pixels, 0, size, 0, 0, size, size) }
    } catch (e: Exception) {
        Log.e("QR", "Failed to generate QR: ${e.message}")
        null
    }
}

/** The pixels of [generateQrBitmap], row by row: [QR_DARK] modules on [QR_LIGHT]. */
internal fun qrPixels(content: String, size: Int): IntArray? {
    return try {
        val bitMatrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        // Smaller than the code needs, ZXing returns its own larger matrix.
        if (bitMatrix.width != size || bitMatrix.height != size) return null
        IntArray(size * size) { i -> if (bitMatrix[i % size, i / size]) QR_DARK else QR_LIGHT }
    } catch (e: Exception) {
        Log.e("QR", "Failed to generate QR: ${e.message}")
        null
    }
}

/**
 * The QR as large on the screen as its picture is in pixels ([generateQrBitmap]
 * with the screen's pixels for [size]), drawn without smoothing: a 200 px
 * picture stretched to 200 dp had soft module edges, blown up four times on a
 * 4K TV, and a sharp code is read faster by a phone's camera (TV-4K).
 */
@Composable
internal fun QrImage(bitmap: Bitmap, size: Dp, contentDescription: String) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    Image(
        bitmap = image,
        contentDescription = contentDescription,
        modifier = Modifier.size(size),
        filterQuality = FilterQuality.None,
    )
}
