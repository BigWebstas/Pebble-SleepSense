package net.webstas.sleepsense

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.ZoneId

/** Pure helpers for packaging Markdown + noise clip exports. */
internal object HistoryExport {
    fun sanitizeFileName(name: String, fallback: String = "sleepsense-export.md"): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\').trim()
        return if (base.isEmpty() || base == "." || base == "..") fallback else base
    }

    /** Resolves requested clip names against real saved clips, preserving order and dropping unknowns/duplicates. */
    fun resolveClips(available: List<NoiseClip>, requestedNames: List<String>): List<NoiseClip> {
        val byName = available.associateBy { it.file.name }
        val seen = HashSet<String>()
        return requestedNames.mapNotNull { name ->
            if (!seen.add(name)) return@mapNotNull null
            byName[name]?.takeIf { it.file.isFile }
        }
    }

    /** Stages the Markdown file and WAV clips into [dir] under their export names for sharing. */
    fun stageFilesForShare(
        dir: File,
        filename: String,
        markdown: String,
        clips: List<NoiseClip>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<File> {
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }
        val mdFile = File(dir, sanitizeFileName(filename)).apply { writeText(markdown) }
        val out = ArrayList<File>(clips.size + 1)
        out += mdFile
        for (clip in clips) {
            val dest = File(dir, NoiseClips.exportFileName(clip, zone))
            clip.file.copyTo(dest, overwrite = true)
            out += dest
        }
        return out
    }
}

/**
 * Sleep history graphs and the Markdown export. The page is the settings-page code from the
 * watchapp (report-core.js, copied into assets at build time) running in a WebView, so the graphs
 * and the export are identical in both places.
 */
class HistoryActivity : AppCompatActivity() {
    private class PendingFolderExport(val filename: String, val markdown: String, val clipNames: List<String>)

    private lateinit var web: WebView
    private var pendingText: String? = null
    private var pendingFolderExport: PendingFolderExport? = null

    private val createDocument =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
            val text = pendingText
            pendingText = null
            val ok = uri != null && text != null && runCatching {
                contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) } != null
            }.getOrDefault(false)
            web.evaluateJavascript("window.onSaved($ok, null)", null)
        }

    private val openDocumentTree =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
            val pending = pendingFolderExport
            pendingFolderExport = null
            if (tree == null || pending == null) {
                web.evaluateJavascript("window.onSaved(false, null)", null)
                return@registerForActivityResult
            }
            Thread {
                val result = runCatching { writeFolderExport(tree, pending) }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val msg = result.getOrNull() ?: "Could not save files to that folder."
                    web.evaluateJavascript("window.onSaved(${result.isSuccess}, ${JSONObject.quote(msg)})", null)
                }
            }.start()
        }

    private fun writeFolderExport(tree: Uri, pending: PendingFolderExport): String {
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val clips = HistoryExport.resolveClips(NoiseClips.listParsed(this), pending.clipNames)
        val mdName = HistoryExport.sanitizeFileName(pending.filename)
        val mdMime = MimeTypeMap.getSingleton().getMimeTypeFromExtension("md") ?: "text/markdown"
        val wavMime = MimeTypeMap.getSingleton().getMimeTypeFromExtension("wav") ?: "audio/wav"

        val mdDoc = DocumentsContract.createDocument(contentResolver, folder, mdMime, mdName)
            ?: error("could not create $mdName")
        contentResolver.openOutputStream(mdDoc)?.use { it.write(pending.markdown.toByteArray()) }
            ?: error("could not write $mdName")

        for (clip in clips) {
            val wavName = NoiseClips.exportFileName(clip)
            val wavDoc = DocumentsContract.createDocument(contentResolver, folder, wavMime, wavName)
                ?: error("could not create $wavName")
            contentResolver.openOutputStream(wavDoc)?.use { out ->
                clip.file.inputStream().use { it.copyTo(out) }
            } ?: error("could not write $wavName")
        }

        return if (clips.isEmpty()) {
            "Saved $mdName."
        } else {
            val noun = if (clips.size == 1) "recording" else "recordings"
            "Saved $mdName and ${clips.size} $noun."
        }
    }

    private fun parseClipNames(json: String): List<String> = runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotEmpty) }
    }.getOrDefault(emptyList())

    // Called from the page's JavaScript on a background thread
    private inner class Bridge {
        @JavascriptInterface fun sessions(): String = SessionStore.loadWithOximeter(this@HistoryActivity)

        /** Whether the watch is tracking right now: that night can't be deleted, but a stuck one can. */
        @JavascriptInterface fun isTracking(): Boolean = WidgetState.tracking(this@HistoryActivity)

        @JavascriptInterface fun lastExport(): Long = SessionStore.lastExport(this@HistoryActivity)

        @JavascriptInterface fun markExported(at: Long) = SessionStore.markExported(this@HistoryActivity, at)

        // Asks first; the page hears the answer through window.onDeleted
        @JavascriptInterface fun deleteSession(start: Long, label: String) {
            runOnUiThread {
                MaterialAlertDialogBuilder(this@HistoryActivity)
                    .setTitle(R.string.delete_session_title)
                    .setMessage(getString(R.string.delete_session_message, label))
                    .setPositiveButton(R.string.delete_session_confirm) { _, _ ->
                        SessionStore.delete(this@HistoryActivity, start)
                        web.evaluateJavascript("window.onDeleted($start)", null)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }

        // Stars are saved at once; the page already shows them
        @JavascriptInterface fun rateSession(start: Long, stars: Int) =
            SessionStore.setRating(this@HistoryActivity, start, stars.coerceIn(0, 5))

        // The AI summary of a session: its text ("" if none), whether one can be asked for, and asking for it.
        // The page hears the answer through window.onSummary
        @JavascriptInterface fun summary(start: Long): String = SessionSummaries.get(this@HistoryActivity, start)?.first ?: ""

        @JavascriptInterface fun canSummarize(): Boolean =
            CoachPrefs.isEnabled(this@HistoryActivity) && CoachPrefs.apiKey(this@HistoryActivity) != null

        @JavascriptInterface fun summarize(start: Long) {
            Thread {
                val session = SleepCoach.finishedSessions(this@HistoryActivity).firstOrNull { it.optLong("start") == start }
                val outcome = runCatching {
                    val s = session ?: throw CoachException(getString(R.string.coach_no_data))
                    SleepCoach.summarizeSession(this@HistoryActivity, s).also { SessionSummaries.put(this@HistoryActivity, start, it) }
                }
                val text = outcome.getOrNull() ?: ((outcome.exceptionOrNull() as? CoachException)?.message ?: getString(R.string.coach_failed, outcome.exceptionOrNull()?.message ?: ""))
                runOnUiThread { web.evaluateJavascript("window.onSummary($start, ${outcome.isSuccess}, ${org.json.JSONObject.quote(text)})", null) }
            }.start()
        }

        @JavascriptInterface fun copy(text: String) {
            runOnUiThread {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("SleepSense export", text))
            }
        }

        // Opens the Android share sheet with the export as plain text (what Copy puts on the clipboard)
        @JavascriptInterface fun share(text: String) {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                putExtra(Intent.EXTRA_SUBJECT, "SleepSense export")
            }
            runOnUiThread { startActivity(Intent.createChooser(send, "Share sleep export")) }
        }

        // Shares the Markdown file alongside the selected noise recordings as multiple attachments
        @JavascriptInterface fun shareWithClips(filename: String, text: String, clipNamesJson: String) {
            Thread {
                val clips = HistoryExport.resolveClips(NoiseClips.listParsed(this@HistoryActivity), parseClipNames(clipNamesJson))
                if (clips.isEmpty()) {
                    share(text)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) web.evaluateJavascript("window.onShared(true, null)", null)
                    }
                    return@Thread
                }
                val outcome = runCatching {
                    val files = HistoryExport.stageFilesForShare(File(cacheDir, "shared"), filename, text, clips)
                    val uris = ArrayList<Uri>(files.size)
                    for (file in files) {
                        uris += FileProvider.getUriForFile(this@HistoryActivity, "$packageName.fileprovider", file)
                    }
                    Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "*/*"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                        putExtra(Intent.EXTRA_SUBJECT, "SleepSense export")
                        clipData = ClipData.newRawUri("SleepSense export", uris.first()).apply {
                            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                        }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val intent = outcome.getOrNull()
                    if (intent != null) {
                        startActivity(Intent.createChooser(intent, "Share sleep export"))
                        web.evaluateJavascript("window.onShared(true, null)", null)
                    } else {
                        web.evaluateJavascript("window.onShared(false, ${JSONObject.quote("Could not prepare files to share.")})", null)
                    }
                }
            }.start()
        }

        @JavascriptInterface fun save(filename: String, text: String) {
            runOnUiThread {
                pendingText = text
                createDocument.launch(filename)
            }
        }

        @JavascriptInterface fun saveToFolder(filename: String, text: String, clipNamesJson: String) {
            val names = parseClipNames(clipNamesJson)
            runOnUiThread {
                pendingFolderExport = PendingFolderExport(filename, text, names)
                openDocumentTree.launch(null)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            setBackgroundColor(android.graphics.Color.TRANSPARENT) // the theme's night sky shows until the page is up
            // Only our own bundled page is ever loaded here
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest) = true
            }
            addJavascriptInterface(Bridge(), "Android")
        }
        setContentView(FrameLayout(this).apply {
            addView(web)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        })

        val core = assets.open("report-core.js").bufferedReader().use { it.readText() }
        val page = assets.open("history.html").bufferedReader().use { it.readText() }
            .replace("<!--REPORT_CORE-->", "<script>var module = {};\n$core</script>")
        web.loadDataWithBaseURL("https://sleepsense.local/", page, "text/html", "utf-8", null)
    }
}
