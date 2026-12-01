package ch.lightspots.shunter.app

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import io.github.oshai.kotlinlogging.KotlinLogging
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.io.IOException
import java.net.URI
import java.nio.file.Path
import java.util.Properties
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.inputStream
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes

private val logger = KotlinLogging.logger {}

/** Opening folders and web pages with the desktop's default applications. */
object Launcher {
    /**
     * Opens [path] in the file manager. [onFailure] runs when no application could open it, possibly later and on
     * another thread: xdg-open reports a missing handler only when it exits.
     */
    fun openFolder(path: Path, onFailure: () -> Unit) = open(path.toString(), onFailure) { Desktop.getDesktop().open(path.toFile()) }

    fun openUrl(url: String, onFailure: () -> Unit) {
        // Only web pages: URLs come from feeds and mod files
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            logger.warn { "Not opening $url, not a web address" }
            onFailure()
            return
        }
        open(url, onFailure) { Desktop.getDesktop().browse(URI(url)) }
    }

    // xdg-open first: AWT's Desktop needs GNOME libraries and is missing on many Linux desktops
    private fun open(target: String, onFailure: () -> Unit, awt: () -> Unit) {
        try {
            val process = ProcessBuilder(
                "xdg-open",
                target,
            ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            // Without blocking: xdg-open may run as long as the application it started
            process.onExit().thenAccept {
                if (it.exitValue() != 0) {
                    logger.warn { "xdg-open $target exited with ${it.exitValue()}" }
                    onFailure()
                }
            }
            return
        } catch (e: IOException) {
            logger.info { "xdg-open not available (${e.message}), trying AWT" }
        }
        try {
            if (!Desktop.isDesktopSupported()) return onFailure()
            awt()
        } catch (e: Exception) {
            logger.warn(e) { "Could not open $target" }
            onFailure()
        }
    }

    /** Asks for a mod archive. Null when the dialog was cancelled. */
    fun chooseArchive(parent: Frame?): Path? {
        val dialog = FileDialog(parent, "Install mod archive", FileDialog.LOAD).apply {
            setFilenameFilter { _, name -> ARCHIVE_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) } }
            directory = Path(System.getProperty("user.home"), "Downloads").takeIf { it.exists() }?.toString()
        }
        val selected = try {
            // Modal: returns when the dialog is closed
            dialog.isVisible = true
            dialog.file?.let { Path(dialog.directory ?: "", it) }
        } finally {
            dialog.dispose()
        }
        return selected?.takeIf { it.isRegularFile() }
    }

    val ARCHIVE_EXTENSIONS = listOf(".zip", ".7z")
}

/** Mod preview images (`_metadata/0.png`), scaled down so a long list does not hold full-size pictures. */
object Previews {
    private const val MAX_ENTRIES = 400

    /** Counts [clear] and [evict] calls; guarded by `cache`. */
    private var clears = 0

    /** Larger pictures are not decoded: a small compressed file can unpack to gigabytes (8K × 5K is 40 M pixels). */
    private const val MAX_PIXELS = 40_000_000L
    private val cache = object : LinkedHashMap<Pair<Path, Int>, ImageBitmap?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Path, Int>, ImageBitmap?>?) = size > MAX_ENTRIES
    }

    fun cached(path: Path, maxWidth: Int): ImageBitmap? = synchronized(cache) { cache[path to maxWidth] }

    /** Reads and scales the image; blocking, call it off the UI thread. Null when there is none or it is broken. */
    fun load(path: Path, maxWidth: Int): ImageBitmap? {
        val key = path to maxWidth
        val startedIn = synchronized(cache) {
            if (cache.containsKey(key)) return cache[key]
            clears
        }
        val bitmap = try {
            if (path.isRegularFile()) decode(path.readBytes(), maxWidth) else null
        } catch (e: Exception) {
            logger.debug(e) { "Cannot read preview $path" }
            null
        }
        // A load that started before a clear (a rescan) may have read the old picture; it must not refill the cache
        synchronized(cache) { if (clears == startedIn) cache[key] = bitmap }
        return bitmap
    }

    fun clear() = synchronized(cache) {
        cache.clear()
        clears++
    }

    /** Forgets the pictures in [folders], e.g. after an install replaced them. */
    fun evict(folders: Collection<Path>) = synchronized(cache) {
        cache.keys.removeAll { (path, _) -> folders.any { path.startsWith(it) } }
        clears++
    }

    /** Reads the size from the header first and decodes only pictures up to [MAX_PIXELS]. */
    internal fun decode(bytes: ByteArray, maxWidth: Int): ImageBitmap? {
        val (width, height) = Codec.makeFromData(Data.makeFromBytes(bytes)).use { it.width to it.height }
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PIXELS) {
            logger.debug { "Not decoding a $width × $height picture" }
            return null
        }
        return Image.makeFromEncoded(bytes).use { scaled(it, maxWidth) }
    }

    /** Fits the picture into a [maxSize] square, so a very tall picture cannot become a huge bitmap either. */
    private fun scaled(image: Image, maxSize: Int): ImageBitmap {
        if (image.width <= maxSize && image.height <= maxSize) return image.toComposeImageBitmap()
        val scale = minOf(maxSize.toDouble() / image.width, maxSize.toDouble() / image.height)
        val width = (image.width * scale).toInt().coerceAtLeast(1)
        val height = (image.height * scale).toInt().coerceAtLeast(1)
        Surface.makeRasterN32Premul(width, height).use { surface ->
            surface.canvas.drawImageRect(image, Rect.makeWH(width.toFloat(), height.toFloat()))
            return surface.makeImageSnapshot().toComposeImageBitmap()
        }
    }
}

enum class ThemeChoice(val label: String) { SYSTEM("System"), LIGHT("Light"), DARK("Dark") }

/** The app's own settings, in `app.properties` next to the sign-ins. */
class AppSettings(private val file: Path) {
    var theme: ThemeChoice = ThemeChoice.SYSTEM
        private set

    init {
        try {
            if (file.isRegularFile()) {
                val props = Properties().apply { file.inputStream().use { load(it) } }
                theme =
                    ThemeChoice.entries.firstOrNull { it.name.equals(props.getProperty("theme"), ignoreCase = true) } ?: ThemeChoice.SYSTEM
            }
        } catch (e: Exception) {
            logger.warn(e) { "Cannot read $file, using the defaults" }
        }
    }

    fun updateTheme(choice: ThemeChoice) {
        theme = choice
        try {
            file.parent.createDirectories()
            file.outputStream().use { Properties().apply { setProperty("theme", choice.name.lowercase()) }.store(it, "shunter app") }
        } catch (e: IOException) {
            logger.warn(e) { "Cannot save $file" }
        }
    }
}
