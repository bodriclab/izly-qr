package fr.izly.qrhelper

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.content.ActivityNotFoundException
import android.provider.MediaStore
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.ui.viewinterop.AndroidView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) // pas de captures dans le multitâche
        val store = AccountStore(this)
        val balances = BalanceStore(this)
        val qrs = QrStore(this)
        val hist = HistoryStore(this)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF00897B), secondary = Color(0xFF1565C0))) {
                App(store, balances, qrs, hist)
            }
        }
    }
}

private sealed interface QrState
private object Idle : QrState
private data class Loading(val account: Account) : QrState
private data class Shown(val account: Account, val bmp: Bitmap, val bytes: ByteArray, val expiry: String) : QrState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App(store: AccountStore, balanceStore: BalanceStore, qrStore: QrStore, historyStore: HistoryStore) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var accounts by remember { mutableStateOf(store.load()) }
    var editing by remember { mutableStateOf<Account?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Account?>(null) }
    var state by remember { mutableStateOf<QrState>(Idle) }
    var error by remember { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }

    // ---- Balance (v1.3): cached value shown immediately, refreshed in background on resume ----
    val balances = remember { mutableStateMapOf<String, CachedBalance>().apply { putAll(balanceStore.all(accounts.map { it.id })) } }
    val refreshing = remember { mutableStateMapOf<String, Boolean>() }
    val balanceErrors = remember { mutableStateMapOf<String, String>() }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    var lastAutoRefresh by remember { mutableStateOf(0L) }
    LaunchedEffect(Unit) { while (true) { delay(30_000); now = System.currentTimeMillis() } }

    // ---- QR cache (v1.5): QRs are pre-generated in the background, in the SAME login as the balance ----
    val qrReady = remember { mutableStateMapOf<String, Long>().apply { putAll(qrStore.validUntilAll(accounts.map { it.id })) } }
    // One IzlyClient per account: the logged-in session of a QR / balance sync is reused by the history screen.
    val clients = remember { mutableMapOf<String, IzlyClient>() }
    fun clientFor(id: String): IzlyClient = clients.getOrPut(id) { IzlyClient() }
    val syncJobs = remember { mutableMapOf<String, Job>() } // main thread only: one session per account at a time

    /** One login → balance (+ QR when [wantQr]). Returns the running job if a sync is already in flight. */
    fun sync(a: Account, wantQr: Boolean, force: Boolean = false): Job {
        syncJobs[a.id]?.takeIf { it.isActive }?.let { return it }
        val job = scope.launch {
            if (!force && balanceStore.isAuthBlocked(a.id)) { balanceErrors[a.id] = "code refusé — vérifie le compte"; return@launch }
            refreshing[a.id] = true
            if (wantQr) qrStore.markPrefetch(a.id)
            try {
                val r = withContext(Dispatchers.IO) { clientFor(a.id).fetchSession(a.username, a.pin, wantBalance = true, wantQr = wantQr) }
                val at = System.currentTimeMillis()
                val bal = r.balance
                if (bal != null) {
                    withContext(Dispatchers.IO) { balanceStore.put(a.id, bal.cents, at) }
                    balances[a.id] = CachedBalance(bal.cents, at)
                    balanceErrors.remove(a.id)
                } else balanceErrors[a.id] = "actualisation impossible"
                val qr = r.qr
                if (qr != null) {
                    val until = QrPolicy.parseValidity(qr.expiry)
                    if (until != null) { // unparsable validity: cannot judge it later, so do not cache
                        withContext(Dispatchers.IO) { qrStore.put(a.id, qr.imageBytes, qr.expiry.orEmpty(), until) }
                        qrReady[a.id] = until
                    }
                }
            } catch (e: IzlyAuthException) {
                balanceStore.setAuthBlocked(a.id, true)
                balanceErrors[a.id] = "code refusé — vérifie le compte"
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                balanceErrors[a.id] = "actualisation impossible" // silent: old balance / QR cache are kept
            } finally {
                refreshing.remove(a.id)
                now = System.currentTimeMillis()
            }
        }
        syncJobs[a.id] = job
        job.invokeOnCompletion { if (syncJobs[a.id] === job) syncJobs.remove(a.id) }
        return job
    }
    fun refreshAll(force: Boolean = false) {
        lastAutoRefresh = System.currentTimeMillis()
        val list = accounts.toList()
        scope.launch {
            // Sequential, with a pause between logins (rate limit friendly).
            for ((i, a) in list.withIndex()) {
                if (i > 0) delay(800)
                val t = System.currentTimeMillis()
                val shownHere = (state as? Shown)?.account?.id == a.id // never mint a new QR under the one on screen
                val wantQr = !shownHere && QrPolicy.shouldPrefetch(
                    qrStore.get(a.id)?.validUntil, qrStore.lastPrefetchAt(a.id), balanceStore.isAuthBlocked(a.id), t
                )
                sync(a, wantQr, force).join()
            }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) {
                now = System.currentTimeMillis()
                // Avoid re-login storms when coming back from the share sheet / gallery.
                if (now - lastAutoRefresh > 60_000) refreshAll()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // ---- In-app updates (v1.4): GitHub releases of bodriclab/izly-qr ----
    val updater = remember { Updater(ctx.applicationContext) }
    var update by remember { mutableStateOf<ReleaseInfo?>(null) }
    var downloadProgress by remember { mutableStateOf<Float?>(null) } // null = not downloading, <0 = indeterminate
    var menuOpen by remember { mutableStateOf(false) }

    fun checkUpdates(manual: Boolean) {
        scope.launch {
            when (val r = withContext(Dispatchers.IO) { updater.check(manual) }) {
                is Updater.Check.Available -> update = r.release
                Updater.Check.UpToDate -> if (manual) snackbar.showSnackbar("Izly QR est à jour (${BuildConfig.VERSION_NAME}).")
                Updater.Check.Failed -> if (manual) snackbar.showSnackbar("Impossible de vérifier les mises à jour.")
            }
        }
    }
    fun fallbackToBrowser(r: ReleaseInfo?) { updater.openInBrowser(r?.htmlUrl ?: Updater.RELEASES_PAGE) }
    fun install(apk: File, r: ReleaseInfo?) {
        try {
            if (updater.canInstall()) { updater.pendingInstallPath = null; updater.launchInstaller(apk) }
            else {
                updater.pendingInstallPath = apk.absolutePath
                try { ctx.startActivity(updater.unknownSourcesIntent()) }
                catch (e: ActivityNotFoundException) { updater.pendingInstallPath = null; fallbackToBrowser(r) }
            }
        } catch (e: Exception) { updater.pendingInstallPath = null; fallbackToBrowser(r) }
    }
    fun startUpdate(r: ReleaseInfo) {
        if (r.apkUrl == null) { update = null; fallbackToBrowser(r); return }
        downloadProgress = -1f
        scope.launch {
            try {
                val apk = withContext(Dispatchers.IO) { updater.download(r) { p -> scope.launch { downloadProgress = p } } }
                update = null; downloadProgress = null
                install(apk, r)
            } catch (e: Exception) {
                update = null; downloadProgress = null
                fallbackToBrowser(r)
            }
        }
    }
    LaunchedEffect(Unit) { if (updater.shouldAutoCheck()) checkUpdates(manual = false) }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) {
                // Back from "Installer des applis inconnues": resume the pending install.
                updater.pendingInstallPath?.let { path ->
                    updater.pendingInstallPath = null
                    val f = File(path)
                    if (updater.canInstall() && f.exists()) install(f, null)
                    else scope.launch { snackbar.showSnackbar("Autorise l'installation d'applis pour mettre à jour, ou télécharge l'APK depuis GitHub.") }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    fun persist(l: List<Account>) {
        val old = accounts.associateBy { it.id }
        accounts = l; store.save(l)
        val ids = l.map { it.id }.toSet()
        old.keys.filter { it !in ids }.forEach { id -> balanceStore.remove(id); balances.remove(id); balanceErrors.remove(id); qrStore.remove(id); qrReady.remove(id); historyStore.remove(id); clients.remove(id) }
        l.forEach { a ->
            val o = old[a.id]
            if (o != null && o != a) { qrStore.remove(a.id); qrReady.remove(a.id); historyStore.remove(a.id); clients.remove(a.id) }
            if (o == null || o.username != a.username || o.pin != a.pin) {
                if (o != null && o.username != a.username) { balanceStore.remove(a.id); balances.remove(a.id) }
                balanceStore.setAuthBlocked(a.id, false); balanceErrors.remove(a.id)
                sync(a, wantQr = true)
            }
        }
    }
    // ---- Recharger (v1.8): the portal's own top-up page in a WebView, logged in with the account's session ----
    var rechargeFor by remember { mutableStateOf<Account?>(null) }
    var rechargeUi by remember { mutableStateOf(RechargeUi()) }
    fun openRecharge(a: Account) {
        rechargeFor = a
        if (balanceStore.isAuthBlocked(a.id)) { // never retry a refused code (lockout risk)
            rechargeUi = RechargeUi(error = "Code refusé par Izly — corrige le compte (bouton Modifier) avant de recharger.")
            return
        }
        rechargeUi = RechargeUi(loading = true)
        scope.launch {
            fun apply(u: (RechargeUi) -> RechargeUi) { if (rechargeFor?.id == a.id) rechargeUi = u(rechargeUi) }
            try {
                syncJobs[a.id]?.takeIf { it.isActive }?.join() // reuse the session of a running sync
                val ps = withContext(Dispatchers.IO) { clientFor(a.id).openPortalSession(a.username, a.pin) }
                if (rechargeFor?.id != a.id) return@launch // closed meanwhile
                WebCookies.inject(ps.homeUrl, ps.cookies)
                if (rechargeFor?.id != a.id) { WebCookies.wipe(); return@launch }
                apply { it.copy(loading = false, session = ps) }
            } catch (e: IzlyAuthException) {
                balanceStore.setAuthBlocked(a.id, true); balanceErrors[a.id] = "code refusé — vérifie le compte"
                apply { it.copy(loading = false, error = "Identifiant ou code secret refusé par Izly. Corrige le compte avant de recharger.") }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: IzlyException) {
                apply { it.copy(loading = false, error = "Connexion à Izly impossible : ${e.message ?: "erreur inconnue"}") }
            } catch (e: Exception) {
                apply { it.copy(loading = false, error = "Connexion à Izly impossible. Réessaie dans un instant.") }
            }
        }
    }
    fun closeRecharge() {
        val a = rechargeFor ?: return
        rechargeFor = null; rechargeUi = RechargeUi()
        scope.launch {
            WebCookies.wipe()            // no portal / bank cookie survives the payment screen
            historyStore.remove(a.id)    // the history is stale after a top-up
            sync(a, wantQr = false)      // refresh this account's balance (skipped if the code is flagged refused)
        }
    }

    // ---- History (v1.7): fetched only when the user opens it, never in background prefetch ----
    var historyFor by remember { mutableStateOf<Account?>(null) }
    var historyUi by remember { mutableStateOf(HistoryUi()) }
    fun openHistory(a: Account) {
        val c = historyStore.get(a.id)
        historyFor = a
        historyUi = HistoryUi(items = c?.items, at = c?.fetchedAt, loading = true, balance = balances[a.id])
        scope.launch {
            fun apply(u: (HistoryUi) -> HistoryUi) { if (historyFor?.id == a.id) historyUi = u(historyUi) }
            try {
                if (balanceStore.isAuthBlocked(a.id)) { // never retry a refused code (lockout risk)
                    apply { it.copy(loading = false, error = "code refusé — vérifie le compte") }
                    return@launch
                }
                syncJobs[a.id]?.takeIf { it.isActive }?.join() // reuse the session of a running QR / balance sync
                val r = withContext(Dispatchers.IO) { clientFor(a.id).fetchHistory(a.username, a.pin) }
                val at = System.currentTimeMillis()
                r.balance?.let { b ->
                    withContext(Dispatchers.IO) { balanceStore.put(a.id, b.cents, at) }
                    balances[a.id] = CachedBalance(b.cents, at); balanceErrors.remove(a.id)
                }
                // A partial answer must not overwrite a complete cache.
                if (!r.partial || historyStore.get(a.id) == null) withContext(Dispatchers.IO) { historyStore.put(a.id, r.items, at) }
                apply { it.copy(items = r.items, at = at, loading = false, error = null, partial = r.partial, balance = balances[a.id]) }
            } catch (e: IzlyAuthException) {
                balanceStore.setAuthBlocked(a.id, true); balanceErrors[a.id] = "code refusé — vérifie le compte"
                apply { it.copy(loading = false, error = "code refusé — vérifie le compte") }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                apply { it.copy(loading = false, error = "Historique indisponible pour le moment") }
            } finally {
                now = System.currentTimeMillis()
            }
        }
    }

    fun generate(a: Account, useCache: Boolean = true) {
        state = Loading(a)
        scope.launch {
            try {
                // A background prefetch for this account is running: wait for it instead of a 2nd login.
                syncJobs[a.id]?.takeIf { it.isActive }?.join()
                if (useCache) {
                    val c = withContext(Dispatchers.IO) { qrStore.get(a.id) }
                    if (c != null && QrPolicy.canShow(c.validUntil, System.currentTimeMillis())) {
                        val bmp = BitmapFactory.decodeByteArray(c.bytes, 0, c.bytes.size)
                        // v1.6: displayed QRs stay in the cache and are reused while they keep > 60 s of validity.
                        if (bmp != null) {
                            state = Shown(a, bmp, c.bytes, c.rawValidity)
                            return@launch
                        }
                    } else if (c != null) { withContext(Dispatchers.IO) { qrStore.dropQr(a.id) }; qrReady.remove(a.id) } // expired / < 60 s
                }
                val sr = withContext(Dispatchers.IO) { clientFor(a.id).fetchSession(a.username, a.pin, wantBalance = true, wantQr = true) }
                sr.balance?.let { b ->
                    val at = System.currentTimeMillis()
                    withContext(Dispatchers.IO) { balanceStore.put(a.id, b.cents, at) }
                    balances[a.id] = CachedBalance(b.cents, at); balanceErrors.remove(a.id)
                }
                val r = sr.qr ?: throw IzlyException(sr.qrError ?: "Izly n'a renvoyé aucun QR code.")
                val bmp = BitmapFactory.decodeByteArray(r.imageBytes, 0, r.imageBytes.size)
                    ?: throw IzlyException("Image QR invalide.")
                val fallback = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.FRANCE).format(Date(System.currentTimeMillis() + 5 * 60_000))
                state = Shown(a, bmp, r.imageBytes, r.expiry ?: "≈ $fallback (estimation)")
                // v1.6: a QR generated on tap is cached too (only if its validity could be parsed).
                val until = QrPolicy.parseValidity(r.expiry)
                withContext(Dispatchers.IO) { if (until != null) qrStore.put(a.id, r.imageBytes, r.expiry.orEmpty(), until) else qrStore.dropQr(a.id) }
                if (until != null) qrReady[a.id] = until else qrReady.remove(a.id)
                if (balanceStore.isAuthBlocked(a.id)) { balanceStore.setAuthBlocked(a.id, false); balanceErrors.remove(a.id) }
            } catch (e: IzlyAuthException) {
                balanceStore.setAuthBlocked(a.id, true); balanceErrors[a.id] = "code refusé — vérifie le compte"
                state = Idle; error = e.message
            } catch (e: IzlyException) { state = Idle; error = e.message
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { state = Idle; error = "Erreur inattendue : ${e.javaClass.simpleName}" }
        }
    }

    rechargeFor?.let { a ->
        RechargeScreen(a, rechargeUi, onClose = { closeRecharge() }, onRetry = { openRecharge(a) })
        return
    }
    historyFor?.let { h ->
        HistoryScreen(h, historyUi, now, onBack = { historyFor = null }, onRefresh = { if (!historyUi.loading) openHistory(h) },
            onRecharge = { historyFor = null; openRecharge(h) })
        return
    }
    when (val s = state) {
        is Shown -> { QrScreen(s, onBack = { state = Idle }, onRegenerate = { generate(s.account, useCache = false) }); return }
        else -> {}
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Izly QR")
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "v${BuildConfig.VERSION_NAME.removePrefix("v")}",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White.copy(alpha = 0.85f)
                        )
                    }
                },
                actions = {
                    if (accounts.isNotEmpty()) IconButton(onClick = { refreshAll(force = true) }) {
                        Icon(Icons.Default.Refresh, "Actualiser les soldes", tint = Color.White)
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) { Icon(Icons.Default.MoreVert, "Menu", tint = Color.White) }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(text = { Text("Vérifier les mises à jour") },
                                leadingIcon = { Icon(Icons.Default.SystemUpdate, null) },
                                onClick = { menuOpen = false; checkUpdates(manual = true) })
                            DropdownMenuItem(text = { Text("Page du projet (GitHub)") },
                                leadingIcon = { Icon(Icons.Default.Info, null) },
                                onClick = { menuOpen = false; updater.openInBrowser("https://github.com/${Updater.REPO}") })
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = Color.White
                )
            )
        },
        floatingActionButton = { ExtendedFloatingActionButton(onClick = { adding = true }, icon = { Icon(Icons.Default.Add, null) }, text = { Text("Ajouter un compte") }) },
        snackbarHost = { SnackbarHost(snackbar) }
    ) { pad ->
        if (accounts.isEmpty()) {
            Box(Modifier.padding(pad).fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                Text("Aucun compte. Appuie sur « Ajouter un compte » pour enregistrer ton identifiant Izly et ton code secret.")
            }
        } else LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(12.dp)) {
            items(accounts, key = { it.id }) { a ->
                Card(Modifier.fillMaxWidth().padding(vertical = 6.dp).clickable(enabled = state is Idle) { generate(a) }) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.QrCode2, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(a.label, style = MaterialTheme.typography.titleMedium)
                            Text(a.username, style = MaterialTheme.typography.bodySmall)
                            BalanceLine(balances[a.id], refreshing[a.id] == true, balanceErrors[a.id], now)
                            qrReady[a.id]?.takeIf { it - now > QrPolicy.MIN_SHOW_MS }?.let { QrReadyLine(it) }
                        }
                        if ((state as? Loading)?.account?.id == a.id) CircularProgressIndicator(Modifier.size(24.dp))
                        else {
                            IconButton(onClick = { openRecharge(a) }) { Icon(Icons.Default.CreditCard, "Recharger") }
                            IconButton(onClick = { openHistory(a) }) { Icon(Icons.Default.History, "Historique") }
                            var cardMenu by remember { mutableStateOf(false) }
                            Box {
                                IconButton(onClick = { cardMenu = true }) { Icon(Icons.Default.MoreVert, "Plus d'actions") }
                                DropdownMenu(expanded = cardMenu, onDismissRequest = { cardMenu = false }) {
                                    DropdownMenuItem(text = { Text("Modifier") }, leadingIcon = { Icon(Icons.Default.Edit, null) },
                                        onClick = { cardMenu = false; editing = a })
                                    DropdownMenuItem(text = { Text("Supprimer") }, leadingIcon = { Icon(Icons.Default.Delete, null) },
                                        onClick = { cardMenu = false; deleting = a })
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (adding || editing != null) AccountDialog(editing, onDismiss = { adding = false; editing = null }) { acc ->
        persist(if (accounts.any { it.id == acc.id }) accounts.map { if (it.id == acc.id) acc else it } else accounts + acc)
        adding = false; editing = null
    }
    deleting?.let { d ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Supprimer « ${d.label} » ?") },
            text = { Text("Le compte et son code seront effacés de ce téléphone.") },
            confirmButton = { TextButton(onClick = { persist(accounts.filter { it.id != d.id }); deleting = null }) { Text("Supprimer") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Annuler") } })
    }
    update?.let { r ->
        UpdateDialog(r, downloadProgress,
            onUpdate = { startUpdate(r) },
            onLater = { update = null },
            onIgnore = { updater.ignore(r.tag); update = null })
    }
    error?.let { e ->
        AlertDialog(onDismissRequest = { error = null }, title = { Text("Impossible de générer le QR") }, text = { Text(e) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("OK") } })
    }
}

@Composable
private fun UpdateDialog(r: ReleaseInfo, progress: Float?, onUpdate: () -> Unit, onLater: () -> Unit, onIgnore: () -> Unit) {
    val downloading = progress != null
    AlertDialog(
        onDismissRequest = { if (!downloading) onLater() },
        title = { Text("Mise à jour disponible (${r.tag})") },
        text = {
            Column {
                Text("Version installée : ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelMedium, color = Color.Gray)
                Spacer(Modifier.height(8.dp))
                Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                    Text(Updater.changelog(r.body), style = MaterialTheme.typography.bodyMedium)
                }
                if (downloading) {
                    Spacer(Modifier.height(12.dp))
                    if (progress!! < 0f) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else {
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        Text("Téléchargement… ${(progress * 100).toInt()} %", style = MaterialTheme.typography.labelSmall)
                    }
                }
                Text("Tes comptes enregistrés sont conservés.", style = MaterialTheme.typography.labelSmall,
                    color = Color.Gray, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = { TextButton(enabled = !downloading, onClick = onUpdate) { Text("Mettre à jour") } },
        dismissButton = {
            Row {
                TextButton(enabled = !downloading, onClick = onIgnore) { Text("Ignorer cette version") }
                TextButton(enabled = !downloading, onClick = onLater) { Text("Plus tard") }
            }
        })
}

private data class HistoryUi(
    val items: List<Transaction>? = null, val at: Long? = null, val loading: Boolean = false,
    val error: String? = null, val partial: Boolean = false, val balance: CachedBalance? = null
)

private val txFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.FRANCE).apply { timeZone = QrPolicy.PARIS }
private val RedPay = Color(0xFFC62828)
private val GreenTopUp = Color(0xFF2E7D32)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistoryScreen(a: Account, ui: HistoryUi, now: Long, onBack: () -> Unit, onRefresh: () -> Unit, onRecharge: () -> Unit) {
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Historique · ${a.label}") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "Retour", tint = Color.White) } },
                actions = {
                    IconButton(onClick = onRecharge) { Icon(Icons.Default.CreditCard, "Recharger", tint = Color.White) }
                    IconButton(onClick = onRefresh, enabled = !ui.loading) { Icon(Icons.Default.Refresh, "Actualiser", tint = Color.White) }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = Color.White
                )
            )
        }
    ) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
            item {
                Text("Solde actuel", style = MaterialTheme.typography.labelMedium, color = Color.Gray)
                Text(ui.balance?.let { BalanceStore.formatEuros(it.cents) } ?: "—",
                    style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary)
                Row(Modifier.padding(top = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when {
                            ui.loading && ui.at != null -> "Mis à jour ${BalanceStore.relative(ui.at, now)} · actualisation…"
                            ui.loading -> "Chargement…"
                            ui.at != null -> "Mis à jour ${BalanceStore.relative(ui.at, now)}"
                            else -> ""
                        },
                        style = MaterialTheme.typography.labelSmall, color = Color.Gray
                    )
                    if (ui.loading) {
                        Spacer(Modifier.width(6.dp))
                        CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
                    }
                }
                if (!ui.loading && ui.error != null) {
                    Text(
                        if (ui.error.startsWith("code refusé")) "Code refusé — vérifie le compte." else ui.error,
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium
                    )
                    if (ui.items != null) Text("Dernier historique connu ci-dessous.", style = MaterialTheme.typography.labelSmall, color = Color.Gray)
                    if (!ui.error.startsWith("code refusé")) TextButton(onClick = onRefresh) { Text("Réessayer") }
                }
                if (!ui.loading && ui.error == null && ui.partial) {
                    Text("Historique partiel (une des listes n'a pas pu être lue).", style = MaterialTheme.typography.labelSmall, color = Color.Gray)
                }
                if (!ui.loading && ui.error == null && ui.items != null && ui.items.isEmpty()) {
                    Text("Aucune opération récente.", style = MaterialTheme.typography.bodyMedium)
                }
                HorizontalDivider()
            }
            items(ui.items.orEmpty()) { t ->
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(t.label, style = MaterialTheme.typography.bodyLarge)
                        val failed = t.status != null && !t.status.contains("succ", ignoreCase = true)
                        Text(txFormat.format(Date(t.at)) + if (failed) " · ${t.status}" else "",
                            style = MaterialTheme.typography.labelSmall, color = Color.Gray)
                    }
                    Text((if (t.cents > 0) "+" else "") + BalanceStore.formatEuros(t.cents),
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                        color = if (t.cents < 0) RedPay else GreenTopUp)
                }
                HorizontalDivider(color = Color.LightGray.copy(alpha = 0.5f))
            }
        }
    }
}

private data class RechargeUi(val loading: Boolean = false, val error: String? = null, val session: PortalSession? = null)

/** Releases everything the payment pages may have left behind (cookies are wiped by the caller). */
private fun wipeWebView(w: WebView?) {
    if (w == null) return
    try {
        w.stopLoading(); w.clearCache(true); w.clearHistory(); w.clearFormData()
        WebStorage.getInstance().deleteAllData()
        w.removeAllViews(); w.destroy()
    } catch (_: Exception) {}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RechargeScreen(a: Account, ui: RechargeUi, onClose: () -> Unit, onRetry: () -> Unit) {
    val ctx = LocalContext.current
    var web by remember { mutableStateOf<WebView?>(null) }
    var progress by remember { mutableStateOf(0) }
    BackHandler {
        val w = web
        if (w != null && w.canGoBack()) w.goBack() else onClose()
    }
    DisposableEffect(Unit) { onDispose { wipeWebView(web); web = null } }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Recharger · ${a.label}") },
                navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Fermer", tint = Color.White) } },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = Color.White
                )
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            val session = ui.session
            when {
                ui.loading -> Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text("Connexion à Izly…")
                }
                ui.error != null || session == null -> Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Text(ui.error ?: "Connexion à Izly impossible.", color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (ui.error?.startsWith("Code refusé") != true && ui.error?.startsWith("Identifiant") != true)
                            Button(onClick = onRetry) { Text("Réessayer") }
                        TextButton(onClick = onClose) { Text("Retour") }
                    }
                }
                else -> {
                    if (progress in 1..99) LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                    Text(
                        "Paiement sur le site officiel d'Izly. L'appli ne lit et ne conserve aucune donnée bancaire.",
                        style = MaterialTheme.typography.labelSmall, color = Color.Gray,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { c ->
                            WebView(c).apply {
                                var fellBack = false
                                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                settings.setSupportMultipleWindows(false) // pop-ups open in this same view
                                settings.javaScriptCanOpenWindowsAutomatically = true
                                android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, true) // 3-D Secure frames
                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) { progress = newProgress }
                                }
                                webViewClient = object : WebViewClient() {
                                    // https only; http, intent:, file:, javascript: … are refused. TLS errors keep the default (cancel).
                                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                        val u = request.url.toString()
                                        if (PortalPolicy.isAllowed(u)) return false
                                        if (!PortalPolicy.isIgnorable(u)) Toast.makeText(ctx, "Lien non sécurisé bloqué", Toast.LENGTH_SHORT).show()
                                        return true
                                    }
                                    private fun fallback(view: WebView, request: WebResourceRequest) {
                                        if (!fellBack && request.isForMainFrame && request.url.toString() == session.startUrl && session.startUrl != session.homeUrl) {
                                            fellBack = true; view.loadUrl(session.homeUrl)
                                        }
                                    }
                                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) = fallback(view, request)
                                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                                        if (errorResponse.statusCode >= 400) fallback(view, request)
                                    }
                                }
                                web = this
                                loadUrl(session.startUrl)
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun QrReadyLine(validUntil: Long) {
    Text("QR prêt · valable jusqu'à ${SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date(validUntil))}",
        style = MaterialTheme.typography.labelSmall, color = Color.Gray, modifier = Modifier.padding(top = 2.dp))
}

@Composable
private fun BalanceLine(b: CachedBalance?, loading: Boolean, err: String?, now: Long) {
    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (b != null) {
            Text(BalanceStore.formatEuros(b.cents), style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            Text(" · mis à jour ${BalanceStore.relative(b.fetchedAt, now)}",
                style = MaterialTheme.typography.labelSmall, color = Color.Gray)
        } else {
            Text(if (loading) "Solde : chargement…" else "Solde inconnu",
                style = MaterialTheme.typography.labelSmall, color = Color.Gray)
        }
        if (loading) {
            Spacer(Modifier.width(6.dp))
            CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
        }
    }
    if (!loading && err != null) {
        Text("⚠ $err", style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error.copy(alpha = 0.75f))
    }
}

@Composable
private fun AccountDialog(initial: Account?, onDismiss: () -> Unit, onSave: (Account) -> Unit) {
    var label by remember { mutableStateOf(initial?.label ?: "") }
    var user by remember { mutableStateOf(initial?.username ?: "") }
    var pin by remember { mutableStateOf(initial?.pin ?: "") }
    val valid = user.isNotBlank() && pin.length == 6
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Nouveau compte" else "Modifier le compte") },
        text = {
            Column {
                OutlinedTextField(label, { label = it }, label = { Text("Nom (ex. Moi, Léa…)") }, singleLine = true)
                OutlinedTextField(user, { user = it }, label = { Text("Identifiant (e-mail ou téléphone)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
                OutlinedTextField(pin, { v -> if (v.length <= 6 && v.all { it.isDigit() }) pin = v }, label = { Text("Code secret (6 chiffres)") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = {
            val l = label.ifBlank { user.trim() }
            onSave(initial?.copy(label = l, username = user.trim(), pin = pin) ?: Account(label = l, username = user.trim(), pin = pin))
        }) { Text("Enregistrer") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } })
}

@Composable
private fun QrScreen(s: Shown, onBack: () -> Unit, onRegenerate: () -> Unit) {
    val ctx = LocalContext.current
    BackHandler(onBack = onBack)
    DisposableEffect(Unit) {
        val w = (ctx as ComponentActivity).window
        val lp = w.attributes; val old = lp.screenBrightness
        lp.screenBrightness = 1f; w.attributes = lp
        onDispose { lp.screenBrightness = old; w.attributes = lp }
    }
    Column(Modifier.fillMaxSize().background(Color.White).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(s.account.label, style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(16.dp))
        Image(s.bmp.asImageBitmap(), "QR code Izly", Modifier.fillMaxWidth().aspectRatio(1f), filterQuality = FilterQuality.None)
        Spacer(Modifier.height(16.dp))
        Text("Valable jusqu'à : ${s.expiry}", style = MaterialTheme.typography.bodyMedium)
        Text("Usage unique — génère un nouveau QR à chaque paiement.", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { saveToGallery(ctx, s.bytes) }) { Icon(Icons.Default.Download, null); Text(" Galerie") }
            OutlinedButton(onClick = { share(ctx, s.bytes) }) { Icon(Icons.Default.Share, null); Text(" Partager") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onRegenerate) { Icon(Icons.Default.Refresh, null); Text(" Nouveau QR") }
            TextButton(onClick = onBack) { Text("Retour") }
        }
    }
}

private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.FRANCE).format(Date())

private fun saveToGallery(ctx: Context, bytes: ByteArray) {
    try {
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "izly_qr_${stamp()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/IzlyQR")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: error("insert")
        ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        Toast.makeText(ctx, "QR enregistré dans Images/IzlyQR", Toast.LENGTH_SHORT).show()
    } catch (e: Exception) { Toast.makeText(ctx, "Échec de l'enregistrement", Toast.LENGTH_SHORT).show() }
}

private fun share(ctx: Context, bytes: ByteArray) {
    val dir = File(ctx.cacheDir, "qr").apply { mkdirs() }
    val f = File(dir, "izly_qr.png").apply { writeBytes(bytes) }
    val uri = FileProvider.getUriForFile(ctx, "fr.izly.qrhelper.files", f)
    ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/png")
        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Partager le QR"))
}
