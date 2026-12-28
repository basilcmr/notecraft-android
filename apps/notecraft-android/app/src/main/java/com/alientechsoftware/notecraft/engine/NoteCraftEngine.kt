package com.alientechsoftware.notecraft.engine

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import com.alientechsoftware.notecraft.BuildConfig
import com.alientechsoftware.notecraft.core.CoreException
import com.alientechsoftware.notecraft.core.LinkTarget
import com.alientechsoftware.notecraft.core.NoteCraftCore
import com.alientechsoftware.notecraft.core.TreeIndex
import java.io.File
import org.json.JSONObject

/**
 * The app's way into NoteCraft: the native session (crates/bridge) behind plain Kotlin calls.
 * Every call can be slow (it reads and writes files), so callers run it off the main thread.
 * A failure is a [EngineException] with a message for the person using the app.
 */
class NoteCraftEngine private constructor(
    private val core: NoteCraftCore,
    /** Whether this engine is using a user-configured external notebooks folder. */
    val usingCustomFolder: Boolean = false,
    /** Non-null when a saved custom folder could not be opened and startup fell back to default. */
    val fallbackNotice: String? = null,
) {
    class EngineException(message: String) : Exception(message)

    private inline fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: CoreException) {
        throw EngineException(e.message?.takeIf { it.isNotBlank() } ?: "Something went wrong.")
    }

    val notebooksFolder: String get() = core.notebooksFolder()

    /** Tells the engine the phone's clock, for the date a new page is stamped with. */
    fun followClock() = core.setLocalOffset(java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000)

    /**
     * The notebooks as last read. A notebooks folder that can't be listed at all (its storage
     * away) is an error, not an empty list: the engine reads it as empty, and the app would take
     * every notebook for gone.
     */
    /** The structure of the tree the last [tree] call read: which notebook holds a node, and its parent (Rust). */
    var index: TreeIndex? = null
        private set

    fun tree(): List<TreeNode> {
        if (File(notebooksFolder).list() == null) throw EngineException("The notebooks folder can't be read right now.")
        val json = core.treeJson()
        index = TreeIndex(json)
        return TreeNode.parseList(json)
    }

    fun refresh() = core.refresh()

    /** Runs an engine command (docs/commands.md) and answers its JSON output. */
    fun run(command: String, params: Map<String, String> = emptyMap()): String =
        call { core.run(command, JSONObject(params as Map<*, *>).toString()) }

    fun openPage(path: String): PageDoc = call { PageDoc.parse(path, core.openPage(path)) }

    /**
     * Saves [blocks] into the page at [doc]'s path. [boxes] are written only when the page keeps
     * its boxes in its text; [columns] (the tables' looks) and [justify] (the alignment), when
     * given, in the same write. Answers the page's text now, for the next save's check.
     */
    fun savePage(doc: PageDoc, expectedBody: String, blocks: List<Block>, boxes: List<PageBox>?, columns: String? = null, justify: String? = null): String = call {
        val boxesJson = if (doc.boxesInText && boxes != null) org.json.JSONArray(boxes.map { it.toJson() }).toString() else "null"
        core.savePage(doc.path, doc.format, Block.listToJson(blocks), boxesJson, expectedBody, columns, justify)
    }

    /** The page's ink (its `ink.svg`). */
    fun openInk(path: String): InkPage = call { InkPage.parse(core.inkOpen(path)) }

    /**
     * Writes [strokes] as the page's ink, or removes the file when there are none. [expected] is
     * the file's text as last read or written. Answers its text now.
     */
    fun saveInk(path: String, strokes: List<InkStroke>, expected: String?): String? = call { core.inkSave(path, InkStroke.listToJson(strokes), expected) }

    /**
     * Keeps the pictures of a printout's [pages] (drawn by the app, in order) in the page's folder
     * as the printout of its file [link], under the desktop's names. Answers their links.
     */
    fun storePrintout(path: String, link: String, pages: List<String>): List<String> = call {
        val links = org.json.JSONArray(core.printoutStore(path, link, org.json.JSONArray(pages).toString()))
        List(links.length()) { links.getString(it) }
    }

    /** A stroke as the pen lifts: settled, with the outline to paint. */
    fun finishStroke(stroke: InkStroke): InkStroke? =
        runCatching { JSONObject(core.inkStroke(stroke.toJson().toString())) }.getOrNull()?.let(InkStroke::parse)

    /** A Mermaid diagram drawn in [paletteJson]'s colours at [scale] pixels a point, as PNG bytes, or null. */
    fun diagramPng(source: String, paletteJson: String, scale: Float): ByteArray? =
        runCatching { core.diagramPng(source, paletteJson, scale) }.getOrNull()

    /** A drawing's picture (an SVG file of the page) at [scale] pixels a point, as PNG, or null. */
    fun drawingPng(path: String, scale: Float): ByteArray? =
        runCatching { core.drawingPng(path, scale) }.getOrNull()

    /** [tex] typeset at [size] pixels to the em ([display] for a display equation), or null. */
    fun mathLayout(tex: String, size: Float, display: Boolean): MathLayout? =
        runCatching { MathLayout.parse(core.mathLayout(tex, size, display)) }.getOrNull()

    /** The new node's path, from a command that answers one. */
    fun runForPath(command: String, params: Map<String, String>): String {
        val out = run(command, params)
        return runCatching { org.json.JSONTokener(out).nextValue() as? String }.getOrNull() ?: ""
    }

    /** A `notecraft:` link to the page or section at [path], or "" when there is none. */
    fun linkTo(path: String): String = core.linkTo(path)

    /** The path of the page, section or notebook a `notecraft:` link names, or null. */
    fun followLink(link: String): String? = core.followLink(link)

    /** Where [href], a link on the page at [page], leads (Open Link). */
    fun resolveLink(page: String, href: String): LinkTarget = core.resolveLink(page, href)

    fun search(query: String): List<SearchHit> = SearchHit.parseList(run("search.query", mapOf("q" to query, "limit" to "100")))

    /**
     * Unpacks the Welcome notebook asset once per app version (into the app's own storage), so
     * [installWelcome] can copy an edition into the notebooks folder.
     */
    fun prepareWelcome(context: Context) = call {
        val version = BuildConfig.VERSION_NAME
        if (core.welcomePayloadCurrent(version)) return@call
        val copy = File(context.cacheDir, "welcome-to-notecraft.zip")
        // A copy cut short (the cache full) is removed too, not only one the engine has unpacked.
        try {
            context.assets.open("welcome-to-notecraft.zip").use { input -> copy.outputStream().use { input.copyTo(it) } }
            core.refreshWelcome(copy.absolutePath, version)
        } finally {
            copy.delete()
        }
    }

    /** Copies the Welcome notebook in [format] (`html` or `cmgfm`) into the notebooks folder. */
    fun installWelcome(format: String): String = call { core.installWelcome(format) }

    companion object {
        private const val TAG = "NoteCraft"
        const val PREFS_NAME = "notecraft"
        const val PREF_CUSTOM_NOTEBOOKS_FOLDER = "customNotebooksFolder"
        const val DEFAULT_CUSTOM_FOLDER = "/storage/emulated/0/NoteCraft-Sync"
        private const val BRIDGE_NOTEBOOKS_SUBDIR = "NoteCraft"

        /**
         * Returns true when this app can read/write arbitrary folders in shared storage.
         * On Android 11+ (API 30+) this requires `MANAGE_EXTERNAL_STORAGE`.
         */
        fun hasAllFilesAccess(): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

        /** Returns the user-configured custom folder path, if any. */
        fun savedCustomFolder(context: Context): String? =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_CUSTOM_NOTEBOOKS_FOLDER, null)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

        /** Persists (or clears when null) the custom notebooks folder path. */
        fun setCustomFolder(context: Context, path: String?) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            val cleaned = path?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned != null) prefs.putString(PREF_CUSTOM_NOTEBOOKS_FOLDER, cleaned) else prefs.remove(PREF_CUSTOM_NOTEBOOKS_FOLDER)
            prefs.apply()
        }

        /**
         * Maps a user-chosen folder to the `external` argument expected by
         * `NoteCraftCore.open(internal, external)`, which always appends `/NoteCraft`
         * (`crates/bridge/src/storage.rs`). If the chosen folder is already named `NoteCraft`,
         * its parent is passed so Rust opens that exact folder.
         */
        fun externalArgFor(folder: File): String =
            if (folder.name == BRIDGE_NOTEBOOKS_SUBDIR && folder.parentFile != null) {
                folder.parentFile!!.absolutePath
            } else {
                folder.absolutePath
            }

        /** The exact notebooks folder path that Rust will open for [folder]. */
        fun resolvedNotebooksPath(folder: File): String =
            if (folder.name == BRIDGE_NOTEBOOKS_SUBDIR && folder.parentFile != null) {
                folder.absolutePath
            } else {
                File(folder, BRIDGE_NOTEBOOKS_SUBDIR).absolutePath
            }

        /**
         * Converts an `OpenDocumentTree` URI on primary shared storage to a real filesystem path,
         * or null for unsupported providers/volumes.
         */
        fun documentTreeToPath(uri: Uri): String? {
            if (uri.authority != "com.android.externalstorage.documents") return null
            val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
            val parts = docId.split(':', limit = 2)
            val volume = parts.getOrNull(0) ?: return null
            val relative = parts.getOrNull(1).orEmpty()
            if (!volume.equals("primary", ignoreCase = true)) return null
            val root = Environment.getExternalStorageDirectory()
            return if (relative.isEmpty()) root.absolutePath else File(root, relative).absolutePath
        }

        /**
         * Opens NoteCraft using the persisted custom folder when configured, accessible, and valid;
         * otherwise falls back safely to the app's default storage folder with [fallbackNotice].
         */
        fun open(context: Context): NoteCraftEngine {
            val saved = savedCustomFolder(context)
            if (saved != null) {
                val customDir = File(saved)
                val fallbackReason = when {
                    !hasAllFilesAccess() ->
                        "All files access is not granted; opened default notebooks folder instead."
                    !customDir.isAbsolute || !customDir.exists() || !customDir.isDirectory || !customDir.canRead() ->
                        "Custom notebooks folder \"$saved\" is unavailable; opened default folder instead."
                    else -> null
                }
                if (fallbackReason != null) {
                    Log.w(TAG, fallbackReason)
                    return openDefault(context, fallbackNotice = fallbackReason)
                }
                val internal = context.filesDir.absolutePath
                return try {
                    NoteCraftEngine(
                        NoteCraftCore.open(internal, externalArgFor(customDir)),
                        usingCustomFolder = true,
                    )
                } catch (e: CoreException) {
                    val notice = "Could not open \"$saved\"; opened default notebooks folder instead."
                    Log.w(TAG, notice, e)
                    openDefault(context, fallbackNotice = notice)
                }
            }
            return openDefault(context)
        }

        /** Opens NoteCraft explicitly at [folder] (no silent fallback on failure). */
        fun openAt(context: Context, folder: File): NoteCraftEngine {
            if (!hasAllFilesAccess()) {
                throw EngineException("All files access is required to use a custom notebooks folder.")
            }
            if (!folder.isAbsolute) {
                throw EngineException("Enter an absolute folder path (for example $DEFAULT_CUSTOM_FOLDER).")
            }
            if (!folder.exists() && !folder.mkdirs()) {
                throw EngineException("Could not create folder \"${folder.absolutePath}\".")
            }
            if (!folder.isDirectory || !folder.canRead() || !folder.canWrite()) {
                throw EngineException("Folder \"${folder.absolutePath}\" is not readable and writable.")
            }
            val internal = context.filesDir.absolutePath
            return try {
                NoteCraftEngine(
                    NoteCraftCore.open(internal, externalArgFor(folder)),
                    usingCustomFolder = true,
                )
            } catch (e: CoreException) {
                throw EngineException(e.message ?: "NoteCraft could not open \"${folder.absolutePath}\".")
            }
        }

        /** Opens NoteCraft in the app's default storage location (`getExternalFilesDir` / `filesDir`). */
        fun openDefault(context: Context, fallbackNotice: String? = null): NoteCraftEngine {
            val internal = context.filesDir.absolutePath
            val external = context.getExternalFilesDir(null)?.absolutePath
            return try {
                NoteCraftEngine(
                    NoteCraftCore.open(internal, external),
                    usingCustomFolder = false,
                    fallbackNotice = fallbackNotice,
                )
            } catch (e: CoreException) {
                throw EngineException(e.message ?: "NoteCraft could not open its notebooks folder.")
            }
        }
    }
}
