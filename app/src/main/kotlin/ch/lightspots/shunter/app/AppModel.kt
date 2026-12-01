package ch.lightspots.shunter.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ch.lightspots.shunter.core.AvailableUpdate
import ch.lightspots.shunter.core.ModManager
import ch.lightspots.shunter.core.ModwerkstattLogoutResult
import ch.lightspots.shunter.core.feed.FeedResult
import ch.lightspots.shunter.core.feed.FeedSignInException
import ch.lightspots.shunter.core.feed.FeedSource
import ch.lightspots.shunter.core.feed.RemoteFile
import ch.lightspots.shunter.core.feed.RemoteMod
import ch.lightspots.shunter.core.install.InstalledFolder
import ch.lightspots.shunter.core.mod.InstalledMod
import ch.lightspots.shunter.core.mod.ModLocation
import ch.lightspots.shunter.core.mod.ModScanner
import ch.lightspots.shunter.core.modio.ModIoAuthException
import ch.lightspots.shunter.core.modio.ModIoLogin
import ch.lightspots.shunter.core.modio.ModIoMod
import ch.lightspots.shunter.core.modio.ModIoSubscriptions
import ch.lightspots.shunter.core.modwerkstatt.ModwerkstattAuthException
import ch.lightspots.shunter.core.modwerkstatt.ModwerkstattLogin
import ch.lightspots.shunter.core.net.DownloadProgress
import ch.lightspots.shunter.core.readableMessage
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.isDirectory
import kotlin.io.path.name

private val logger = KotlinLogging.logger {}

enum class Screen(val label: String) { LIBRARY("Library"), BROWSE("Browse"), UPDATES("Updates"), SETTINGS("Settings") }

enum class Phase { WAITING, DOWNLOADING, INSTALLING, WORKING }

/** Something running for one mod: a download and install, a subscription change. Its state is observable. */
class Operation(val key: String, val title: String) {
    var phase by mutableStateOf(Phase.WAITING)
        internal set
    var downloaded by mutableLongStateOf(0L)
        internal set
    var total by mutableStateOf<Long?>(null)
        internal set
    internal var job: Job? = null

    fun cancel() {
        job?.cancel()
    }
}

data class Message(val id: Long, val text: String, val error: Boolean)

/** Which site the Browse screen shows. */
enum class BrowseSource(val label: String) {
    ALL("All"),
    TFNET("transportfever.net"),
    MODWERKSTATT("modwerkstatt.com"),
    MOD_IO("mod.io"),
    ;

    fun includes(source: FeedSource) = this == ALL || feed == source

    val feed: FeedSource?
        get() = when (this) {
            TFNET -> FeedSource.TFNET
            MODWERKSTATT -> FeedSource.MODWERKSTATT
            else -> null
        }

    val includesModIo: Boolean get() = this == ALL || this == MOD_IO
}

enum class BrowseSort(val label: String) { UPDATED("Recently updated"), NAME("Name") }

/**
 * The app's state and actions, on top of [ModManager]. State is Compose state, changed on the UI thread;
 * blocking work runs on [Dispatchers.IO].
 */
class AppModel(
    val manager: ModManager,
    val language: String,
    val logFile: Path?,
    private val settings: AppSettings,
    private val scope: CoroutineScope,
) {
    var screen by mutableStateOf(Screen.LIBRARY)
    var theme by mutableStateOf(settings.theme)
        private set

    var library by mutableStateOf(LibraryData())
        private set
    var scanning by mutableStateOf(false)
        private set
    var feeds by mutableStateOf<Map<FeedSource, FeedResult>>(emptyMap())
        private set
    var feedIssues by mutableStateOf<Map<FeedSource, FeedIssue>>(emptyMap())
        private set
    var feedsLoading by mutableStateOf(false)
        private set

    /** Feed loads under way; [feedsLoading] stays set until the last one ends. */
    private var feedLoads = 0
    var modIoIssue by mutableStateOf<String?>(null)
        private set

    /** Running operations by key: the feed reference for installs, `modio:<id>` for subscriptions. */
    val operations = mutableStateMapOf<String, Operation>()
    val messages = mutableStateListOf<Message>()
    private var nextMessageId = 0L

    var modIoLogin by mutableStateOf<ModIoLogin?>(null)
        private set
    var modwerkstattLogin by mutableStateOf<ModwerkstattLogin?>(null)
        private set

    /** The address a modwerkstatt.com code was mailed to; the Settings card then asks for the code. */
    var modwerkstattCodeSentTo by mutableStateOf<String?>(null)

    // Library screen
    var libraryFilter by mutableStateOf<ModLocation?>(null)
    var libraryQuery by mutableStateOf("")
    var selectedFolder by mutableStateOf<Path?>(null)

    // Browse screen
    var browseQuery by mutableStateOf("")
    var browseSource by mutableStateOf(BrowseSource.ALL)
    var browseSort by mutableStateOf(BrowseSort.UPDATED)
    var modIoResults by mutableStateOf<List<ModIoMod>>(emptyList())
        private set
    var modIoResultsTotal by mutableStateOf(0)
        private set
    var modIoSearching by mutableStateOf(false)
        private set
    var modIoSearchError by mutableStateOf<String?>(null)
        private set

    /** Installs change the mods folder and the install records; one at a time. */
    private val installLock = Mutex()
    private var libraryJob: Job? = null

    /** Counts scans, so only the latest one ends the scanning state. */
    private var scanGeneration = 0

    /** Changes with every modwerkstatt.com sign-in or sign-out; a mod list loaded before belongs to the old state. */
    private var modwerkstattGeneration = 0

    /** Counts mod.io subscription reads, so only the latest one publishes its answer. */
    private var modIoReadGeneration = 0

    /** Theme saves run in the order the user chose them. */
    private val themeLock = Mutex()

    /** Changes with every rescan, so pictures shown are read again. */
    var previewGeneration by mutableStateOf(0)
        private set

    /** Set when the window is closing: no new installs start, running ones are waited for. */
    var closing by mutableStateOf(false)
        private set

    val canInstall: Boolean get() = manager.gamePaths.localMods != null && !closing

    val feedsFetchedAt: Instant? get() = feeds.values.minOfOrNull { it.fetchedAt }

    val problems: List<Problem> get() = library.problems(feedIssues, modIoIssue, language)

    /** Updates plus problems that need the user, for the badge in the sidebar. */
    val attentionCount: Int get() = library.updates.size + problems.count { it.severity != Severity.INFO }

    fun start() {
        scope.launch {
            val (modIo, modwerkstatt) = withContext(Dispatchers.IO) { manager.modIoLogins.load() to manager.modwerkstattLogin() }
            modIoLogin = modIo
            modwerkstattLogin = modwerkstatt
            refreshLibrary()
            launch { loadFeeds(force = false) }
            launch { loadModIoSubscriptions() }
            launch { checkModwerkstattAccount() }
            launch(Dispatchers.IO) { manager.images.prune() }
        }
    }

    fun updateTheme(choice: ThemeChoice) {
        theme = choice
        scope.launch { themeLock.withLock { withContext(Dispatchers.IO) { settings.updateTheme(choice) } } }
    }

    // ---- Library ----

    fun rescan() {
        Previews.clear()
        previewGeneration++
        scope.launch {
            refreshLibrary()
            loadModIoSubscriptions()
        }
    }

    private suspend fun refreshLibrary() {
        libraryJob?.cancel()
        val generation = ++scanGeneration
        val job = scope.launch {
            scanning = true
            try {
                val feedList = feeds.values.toList()
                val data = withContext(Dispatchers.IO) { scanLibrary(feedList) }
                library = data.copy(modIo = library.modIo?.let { ModIoSubscriptions(it.subscribed, data.modIoMods()) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(e) { "Could not scan the mod folders" }
                showError("Could not scan the mod folders: ${e.readableMessage()}")
            } finally {
                if (generation == scanGeneration) scanning = false
            }
        }
        libraryJob = job
        // A newer scan cancels this one; wait for it, so callers see a library scanned after they asked
        var waitingFor = job
        waitingFor.join()
        while (libraryJob !== waitingFor) {
            waitingFor = libraryJob ?: break
            waitingFor.join()
        }
    }

    private fun scanLibrary(feeds: List<FeedResult>): LibraryData {
        val mods = manager.scan()
        val local = manager.gamePaths.localMods
        val records = local?.let { manager.registry.records(it) }.orEmpty()
        return LibraryData(
            mods = mods,
            records = records,
            updates = if (local != null && feeds.isNotEmpty()) manager.availableUpdates(feeds) else emptyList(),
            changedOutside = if (local != null) manager.changedOutside() else emptyList(),
            missing = manager.missingDependencies(mods, mods),
            duplicates = manager.duplicateModIds(mods),
            checkedSources = feeds.map { it.source }.toSet(),
        )
    }

    private fun LibraryData.modIoMods() = mods.filter { it.location == ModLocation.MOD_IO }

    private fun InstalledMod.isSameVersion(other: InstalledMod) = modId == other.modId && manifest?.revision == other.manifest?.revision

    /** Removes a local mod. Tracked as an operation, so [shutdown] waits for the folder to be moved. */
    fun remove(mod: InstalledMod) {
        val key = removeKey(mod.folderName)
        if (key in operations || refuseWhileClosing()) return
        val name = library.displayName(mod, language)
        val op = Operation(key, name)
        operations[key] = op
        op.job = scope.launch {
            try {
                val backup = installLock.withLock {
                    op.phase = Phase.WORKING
                    withContext(Dispatchers.IO) {
                        // An install while this waited may have replaced the folder: remove only what the user chose
                        if (mod.folder.isDirectory() && !ModScanner.read(mod.folder, ModLocation.LOCAL).isSameVersion(mod)) {
                            null
                        } else {
                            manager.uninstall(mod.folderName)
                        }
                    }
                }
                if (backup == null) {
                    showError("$name was replaced before it could be removed, so it was kept. Check it and remove it again if needed.")
                } else {
                    showInfo("Removed $name. It was moved to the backups (${backup.name}).")
                    if (selectedFolder == mod.folder) selectedFolder = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(e) { "Could not remove ${mod.folderName}" }
                showError("Could not remove $name: ${e.readableMessage()}")
            } finally {
                operations.remove(key)
            }
            refreshLibrary()
        }
    }

    fun installArchive(archive: Path) {
        val key = "archive:$archive"
        if (key in operations || refuseWhileClosing()) return
        val op = Operation(key, archive.name)
        operations[key] = op
        op.job = scope.launch {
            try {
                val installed = installLock.withLock {
                    op.phase = Phase.INSTALLING
                    withContext(Dispatchers.IO) { manager.installArchive(archive) }
                }
                afterInstall(archive.name, installed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(e) { "Could not install $archive" }
                showError("Could not install ${archive.name}: ${e.readableMessage()}")
                // Mods of the archive installed before the failure stay
                refreshLibrary()
            } finally {
                operations.remove(key)
            }
        }
    }

    // ---- Feeds, installs and updates ----

    fun refreshFeeds() {
        scope.launch {
            loadFeeds(force = true)
            loadModIoSubscriptions()
        }
    }

    private suspend fun loadFeeds(force: Boolean, sources: Collection<FeedSource> = FeedSource.entries) {
        feedLoads++
        feedsLoading = true
        val maxAge = if (force) Duration.ZERO else Duration.ofHours(1)
        val modwerkstattAtStart = modwerkstattGeneration
        try {
            val results = coroutineScope {
                sources.map { source -> async { source to loadFeed(source, maxAge) } }.awaitAll()
            }
            val newFeeds = feeds.toMutableMap()
            val newIssues = feedIssues.toMutableMap()
            for ((source, outcome) in results) {
                // Loaded signed in and signed out meanwhile (or the other way round): drop it
                if (source == FeedSource.MODWERKSTATT && modwerkstattGeneration != modwerkstattAtStart) continue
                outcome.result?.let { newFeeds[source] = it }
                if (outcome.issue != null) newIssues[source] = outcome.issue else newIssues.remove(source)
            }
            feeds = newFeeds
            feedIssues = newIssues
        } finally {
            feedsLoading = --feedLoads > 0
        }
        refreshLibrary()
    }

    private class FeedOutcome(val result: FeedResult?, val issue: FeedIssue?)

    private suspend fun loadFeed(source: FeedSource, maxAge: Duration): FeedOutcome = try {
        val result = manager.feeds.load(source, maxAge)
        FeedOutcome(
            result,
            result.error?.let {
                FeedIssue("Showing the copy from ${date(result.fetchedAt.epochSecond)}: $it", result.signInRefused)
            },
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: FeedSignInException) {
        logger.warn(e) { "Could not load ${source.label}" }
        FeedOutcome(null, FeedIssue(e.message ?: "Sign-in refused", signInRefused = true))
    } catch (e: Exception) {
        logger.warn(e) { "Could not load ${source.label}" }
        FeedOutcome(null, FeedIssue(e.readableMessage()))
    }

    fun findRemote(ref: String): RemoteMod? {
        val source = FeedSource.byId(ref.substringBefore(':')) ?: return null
        return feeds[source]?.mods?.firstOrNull { it.id == ref.substringAfter(':') }
    }

    fun install(remote: RemoteMod, files: List<RemoteFile> = remote.files) = startInstall(remote, files) { file, progress, onInstalling ->
        manager.installRemoteFile(remote, file, progress, onInstalling = onInstalling)
    }

    fun update(update: AvailableUpdate) = updateEntry(listOf(update))

    fun updateAll() = library.updates.groupBy { it.remote.ref }.values.forEach(::updateEntry)

    /**
     * Installs [updates], all of one feed entry. Folders from one archive share its file, which is installed once;
     * folders of it changed by hand are left alone.
     */
    fun updateEntry(updates: List<AvailableUpdate>) {
        val byFile = updates.distinctBy { it.file.id }
        if (byFile.isEmpty()) return
        startInstall(byFile.first().remote, byFile.map { it.file }) { file, progress, onInstalling ->
            manager.installUpdate(byFile.first { it.file == file }, progress, onInstalling)
        }
    }

    private fun refuseWhileClosing(): Boolean {
        if (closing) showError("Shunter is closing, so it starts no new installs.")
        return closing
    }

    private fun startInstall(
        remote: RemoteMod,
        files: List<RemoteFile>,
        installFile: suspend (RemoteFile, DownloadProgress, onInstalling: () -> Unit) -> List<InstalledFolder>,
    ) {
        val key = remote.ref
        if (key in operations || refuseWhileClosing()) return
        if (files.isEmpty()) {
            showError("${remote.name} has no file to download on ${remote.source.label} yet.")
            return
        }
        val op = Operation(key, remote.name)
        operations[key] = op
        val installed = mutableListOf<InstalledFolder>()
        op.job = scope.launch {
            try {
                installLock.withLock {
                    for (file in files) {
                        op.phase = Phase.DOWNLOADING
                        op.downloaded = 0
                        op.total = file.size
                        // The download is done: set without waiting for a byte count, which may have no total
                        val onInstalling: () -> Unit = { scope.launch(Dispatchers.Main) { op.phase = Phase.INSTALLING } }
                        installed += installFile(file, progressOf(op), onInstalling)
                    }
                }
                afterInstall(remote.name, installed)
            } catch (e: CancellationException) {
                logger.info { "Cancelled installing ${remote.ref}" }
                // Files installed before the cancel stay; this coroutine is cancelled, so report and refresh in a new one
                scope.launch {
                    if (installed.isEmpty()) {
                        showInfo("Cancelled installing ${remote.name}.")
                        refreshLibrary()
                    } else {
                        showInfo("Cancelled installing ${remote.name}. What was installed before stays.")
                        afterInstall(remote.name, installed)
                    }
                }
                throw e
            } catch (e: Exception) {
                logger.error(e) { "Could not install ${remote.ref}" }
                showError("Could not install ${remote.name}: ${e.readableMessage()}")
                refreshLibrary()
            } finally {
                operations.remove(key)
            }
        }
    }

    fun reinstall(ref: String) {
        val remote = findRemote(ref)
        if (remote == null) showError("$ref is not in the mod list of the site any more.") else install(remote)
    }

    /**
     * Progress arrives on an IO thread, many times a second. Only the latest values are kept and handed to the UI
     * thread, one update at a time.
     */
    private fun progressOf(op: Operation): DownloadProgress {
        val latest = AtomicReference<Pair<Long, Long?>>()
        val pending = AtomicBoolean(false)
        return DownloadProgress { downloaded, total ->
            latest.set(downloaded to total)
            if (pending.compareAndSet(false, true)) {
                scope.launch(Dispatchers.Main) {
                    pending.set(false)
                    val (d, t) = latest.get()
                    op.downloaded = d
                    if (t != null) op.total = t
                    val expected = t ?: op.total
                    if (expected != null && d >= expected) op.phase = Phase.INSTALLING
                }
            }
        }
    }

    private suspend fun afterInstall(name: String, installed: List<InstalledFolder>) {
        val folders = installed.joinToString { it.folderName }
        val backup = if (installed.any { it.backup != null }) " The previous version is in the backups." else ""
        showInfo("Installed $name ($folders).$backup")
        // Same folders, new pictures
        Previews.evict(installed.map { it.target })
        previewGeneration++
        refreshLibrary()
        val installedMods = withContext(Dispatchers.IO) { installed.map { ModScanner.read(it.target, ModLocation.LOCAL) } }
        val missing = manager.missingDependencies(installedMods, library.mods)
        if (missing.isNotEmpty()) {
            showError(missing.joinToString(" ") { "${library.displayName(it.mod, language)}: ${LibraryData.missingText(it)}" })
        }
    }

    // ---- mod.io ----

    private suspend fun loadModIoSubscriptions() {
        val generation = ++modIoReadGeneration
        if (modIoLogin == null) {
            library = library.copy(modIo = null)
            modIoIssue = null
            return
        }
        // Signed out or in as someone else meanwhile, or a newer read started: the answer is out of date
        val login = modIoLogin
        fun latest() = modIoLogin === login && generation == modIoReadGeneration
        try {
            val subscriptions = manager.modIoSubscriptions(language, library.modIoMods())
                ?: return
            if (!latest()) return
            library = library.copy(modIo = ModIoSubscriptions(subscriptions.subscribed, library.modIoMods()))
            modIoIssue = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModIoAuthException) {
            logger.warn(e) { "Could not load mod.io subscriptions" }
            if (latest()) modIoIssue = "${e.message} Sign in to mod.io again in Settings."
        } catch (e: Exception) {
            logger.warn(e) { "Could not load mod.io subscriptions" }
            if (latest()) modIoIssue = e.readableMessage()
        }
    }

    /** Searches mod.io for the Browse screen; empty results when not signed in. */
    suspend fun searchModIo(query: String) {
        val client = manager.modIo(language)
        if (client == null) {
            modIoResults = emptyList()
            modIoResultsTotal = 0
            return
        }
        val login = modIoLogin
        modIoSearching = true
        try {
            val page = client.searchMods(query.ifBlank { null }, limit = 100)
            if (modIoLogin !== login) return
            modIoResults = page.mods
            modIoResultsTotal = page.total
            modIoSearchError = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "mod.io search failed" }
            if (modIoLogin !== login) return
            // The results of the previous query do not match this one
            modIoResults = emptyList()
            modIoResultsTotal = 0
            modIoSearchError = if (e is ModIoAuthException) "${e.message} Sign in again in Settings." else e.readableMessage()
        } finally {
            modIoSearching = false
        }
    }

    fun subscribe(mod: ModIoMod) = changeSubscription(mod.id, mod.name, subscribe = true)

    fun unsubscribe(modIoId: Long, name: String) = changeSubscription(modIoId, name, subscribe = false)

    private fun changeSubscription(modIoId: Long, name: String, subscribe: Boolean) {
        val key = "modio:$modIoId"
        if (key in operations) return
        val client = manager.modIo(language) ?: run {
            showError("Sign in to mod.io in Settings first.")
            return
        }
        val op = Operation(key, name).apply { phase = Phase.WORKING }
        operations[key] = op
        op.job = scope.launch {
            try {
                if (subscribe) {
                    val result = client.subscribe(modIoId)
                    showInfo(
                        if (result.alreadySubscribed) {
                            "You were already subscribed to $name."
                        } else {
                            "Subscribed to $name. The game downloads it on its next start."
                        },
                    )
                } else {
                    val was = client.unsubscribe(modIoId)
                    showInfo(
                        if (was) "Unsubscribed from $name. The game removes it on its next start." else "You were not subscribed to $name.",
                    )
                }
                loadModIoSubscriptions()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(e) { "Could not change the subscription to $modIoId" }
                showError("Could not ${if (subscribe) "subscribe to" else "unsubscribe from"} $name: ${e.readableMessage()}")
            } finally {
                operations.remove(key)
            }
        }
    }

    /** Returns an error message, null on success. */
    suspend fun modIoSignIn(token: String): String? = try {
        val user = manager.modIoLogin(token)
        modIoLogin = withContext(Dispatchers.IO) { manager.modIoLogins.load() }
        showInfo("Signed in to mod.io as ${user.username}.")
        loadModIoSubscriptions()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn(e) { "mod.io sign-in failed" }
        e.readableMessage()
    }

    fun modIoSignOut() {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { manager.modIoLogout() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(e) { "Could not delete the mod.io token" }
                showError(
                    "Could not delete the mod.io token (${e.readableMessage()}). You are still signed in. " +
                        "Delete ${manager.modIoLogins.file} by hand, or revoke the token on mod.io.",
                )
                return@launch
            }
            modIoLogin = null
            modIoResults = emptyList()
            modIoResultsTotal = 0
            modIoSearchError = null
            loadModIoSubscriptions()
            showInfo("Signed out of mod.io. The token is deleted on this computer.")
        }
    }

    // ---- modwerkstatt.com ----

    private suspend fun checkModwerkstattAccount() {
        if (modwerkstattLogin == null) return
        // Signed out or in again while modwerkstatt.com answered: that wins
        val generation = modwerkstattGeneration
        try {
            val account = manager.modwerkstattAccount()
            if (generation == modwerkstattGeneration) modwerkstattLogin = account
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModwerkstattAuthException) {
            logger.info { "modwerkstatt.com sign-in no longer valid: ${e.message}" }
            if (generation != modwerkstattGeneration) return
            modwerkstattGeneration++
            modwerkstattLogin = null
            dropModwerkstattFeed()
            showError("${e.message} Sign in again in Settings to see mods that are not public yet.")
            loadFeeds(force = true, listOf(FeedSource.MODWERKSTATT))
        } catch (e: Exception) {
            // Offline or the site is down; the stored sign-in stays
            logger.warn(e) { "Could not check the modwerkstatt.com account" }
        }
    }

    suspend fun modwerkstattRequestCode(email: String): String? = try {
        manager.modwerkstattRequestCode(email.trim())
        modwerkstattCodeSentTo = email.trim()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn(e) { "modwerkstatt.com code request failed" }
        e.readableMessage()
    }

    suspend fun modwerkstattConfirm(code: String): String? {
        val email = modwerkstattCodeSentTo ?: return "Ask for a code first."
        return try {
            val login = manager.modwerkstattConfirm(email, code.trim())
            modwerkstattGeneration++
            modwerkstattLogin = login
            modwerkstattCodeSentTo = null
            showInfo("Signed in to modwerkstatt.com${login.name?.let { " as $it" }.orEmpty()}.")
            scope.launch { loadFeeds(force = true, listOf(FeedSource.MODWERKSTATT)) }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "modwerkstatt.com sign-in failed" }
            e.readableMessage()
        }
    }

    fun modwerkstattSignOut() {
        scope.launch {
            val result = try {
                manager.modwerkstattLogout()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(e) { "modwerkstatt.com sign-out failed" }
                showError("Could not sign out of modwerkstatt.com: ${e.readableMessage()}")
                return@launch
            }
            modwerkstattGeneration++
            modwerkstattLogin = null
            dropModwerkstattFeed()
            showInfo(
                when (result) {
                    ModwerkstattLogoutResult.FORGOTTEN_LOCALLY ->
                        "Signed out on this computer. modwerkstatt.com could not be reached, so sign out on the website to end the session there."

                    else -> "Signed out of modwerkstatt.com."
                },
            )
            loadFeeds(force = true, listOf(FeedSource.MODWERKSTATT))
        }
    }

    /**
     * Forgets the signed-in modwerkstatt.com mod list and the updates found in it: it held mods that are not public,
     * and must not stay when the public one cannot be loaded.
     */
    private fun dropModwerkstattFeed() {
        feeds = feeds - FeedSource.MODWERKSTATT
        library = library.copy(
            updates = library.updates.filter { it.remote.source != FeedSource.MODWERKSTATT },
            checkedSources = library.checkedSources - FeedSource.MODWERKSTATT,
        )
        // A scan under way still uses the old list; this one replaces it
        scope.launch { refreshLibrary() }
    }

    // ---- Messages ----

    fun showInfo(text: String) {
        messages += Message(nextMessageId++, text, error = false)
    }

    fun showError(text: String) {
        messages += Message(nextMessageId++, text, error = true)
    }

    fun dismiss(message: Message) {
        messages.remove(message)
    }

    /** Opens the Browse screen searching for [query]. */
    fun find(query: String) {
        browseQuery = query
        browseSource = BrowseSource.ALL
        screen = Screen.BROWSE
    }

    fun openFolder(path: Path) {
        Launcher.openFolder(path) { scope.launch(Dispatchers.Main) { showError("Could not open $path. Is xdg-open installed?") } }
    }

    fun openUrl(url: String) {
        Launcher.openUrl(url) { scope.launch(Dispatchers.Main) { showError("Could not open $url.") } }
    }

    /**
     * Before the app exits: cancels downloads and waits for running installs to finish, so no mod folder is left
     * half moved or without its install record.
     */
    suspend fun shutdown() {
        // Before taking the list: both run on the UI thread, so no install can start in between
        closing = true
        val jobs = operations.values.mapNotNull { it.job }
        operations.values.forEach { if (it.phase == Phase.WAITING || it.phase == Phase.DOWNLOADING) it.cancel() }
        jobs.joinAll()
    }

    companion object {
        /** Key in [operations] of removing the local mod folder [folderName]. */
        fun removeKey(folderName: String) = "remove:$folderName"
    }
}
