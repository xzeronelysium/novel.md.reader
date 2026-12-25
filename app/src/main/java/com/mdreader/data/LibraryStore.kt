package com.mdreader.data

import android.content.Context
import com.mdreader.data.comics.writeAtomically
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The shelf lives in two small JSON files. Structure — novels, chapter lists, covers — changes
 * rarely and goes to `library.json`. Reading position and text size change constantly and go to
 * `progress.json`, a few hundred bytes, so a scroll never rewrites the whole library.
 *
 * Older versions kept both in `library.json`; the first load moves a legacy progress block into
 * `progress.json` and rewrites the library without it.
 */
class LibraryStore(private val filesDir: File) {

    constructor(context: Context) : this(context.filesDir)

    private val libraryFile = File(filesDir, "library.json")
    private val progressFile = File(filesDir, "progress.json")
    private val historyFile = File(filesDir, "history.json")
    private val projects = mutableListOf<Project>()
    private val progressById = mutableMapOf<String, Progress>()
    /** Insertion-ordered: the most recent reading session is the last one in. */
    private val historyById = LinkedHashMap<String, ReadingHistory>()
    /** Comics remember which view they were last read in: true = the zoom pager. */
    private val comicZoomById = mutableMapOf<String, Boolean>()
    /** The folder the user picked for saving comics to storage, once and for all. */
    private var storageRoot: String? = null
    private var storageRootName: String? = null
    private var loaded = false
    private var textSizeLevel = 1

    private companion object {
        const val MAX_PROGRESS_ENTRIES = 512
        const val MAX_HISTORY_ENTRIES = 30
    }

    @Synchronized
    fun load(): List<Project> {
        ensureLoaded()
        return projects.sortedByDescending { it.importedAt }
    }

    @Synchronized
    fun find(id: String): Project? {
        ensureLoaded()
        return projects.firstOrNull { it.id == id }
    }

    /** Adds a project, or updates the existing entry for the same folder. */
    @Synchronized
    fun addOrReplace(project: Project) {
        ensureLoaded()
        val index = projects.indexOfFirst {
            it.id == project.id || when (project.onlinePath) {
                null -> it.onlinePath == null && it.treeUri == project.treeUri
                else -> it.onlinePath == project.onlinePath
            }
        }
        if (index >= 0) {
            // Keep the original id so saved progress still points at this project.
            val previous = projects[index]
            projects[index] = project.copy(id = previous.id, importedAt = previous.importedAt)
        } else {
            projects += project
        }
        persistLibrary()
    }

    @Synchronized
    fun remove(id: String) {
        ensureLoaded()
        projects.removeAll { it.id == id }
        progressById.remove(id)
        comicZoomById.remove(id)
        persistLibrary()
        persistProgress()
    }

    @Synchronized
    fun progress(projectId: String): Progress? {
        ensureLoaded()
        return progressById[projectId]
    }

    /** Reader text size: 0 = small, 1 = medium (default), 2 = large. */
    @Synchronized
    fun textSizeLevel(): Int {
        ensureLoaded()
        return textSizeLevel
    }

    @Synchronized
    fun setTextSizeLevel(level: Int) {
        ensureLoaded()
        val clamped = level.coerceIn(0, 2)
        if (clamped == textSizeLevel) return
        textSizeLevel = clamped
        persistProgress()
    }

    @Synchronized
    fun setProgress(projectId: String, progress: Progress) {
        ensureLoaded()
        val existing = progressById[projectId]
        if (existing != null && existing.copy(updatedAt = 0) == progress.copy(updatedAt = 0)) return
        progressById[projectId] = progress.copy(updatedAt = System.currentTimeMillis())
        pruneProgress()
        persistProgress()
    }

    /** Every session ever read, newest last; shelf entries and search-reads alike. */
    @Synchronized
    fun history(): List<ReadingHistory> {
        ensureLoaded()
        return historyById.values.toList()
    }

    /** Upserts one reading session, newest last, and forgets all but the last thirty. */
    @Synchronized
    fun recordHistory(entry: ReadingHistory) {
        ensureLoaded()
        val existing = historyById[entry.id]
        if (
            existing != null &&
            existing.copy(updatedAt = 0) == entry.copy(updatedAt = 0) &&
            historyById.keys.lastOrNull() == entry.id
        ) return
        historyById.remove(entry.id)
        historyById[entry.id] = entry.copy(updatedAt = System.currentTimeMillis())
        while (historyById.size > MAX_HISTORY_ENTRIES) historyById.remove(historyById.keys.first())
        persistHistory()
    }

    @Synchronized
    fun clearHistory() {
        ensureLoaded()
        if (historyById.isEmpty()) return
        historyById.clear()
        persistHistory()
    }

    /** Whether a comic was last read in the zoom pager rather than the vertical strip. */
    @Synchronized
    fun comicZoomMode(projectId: String): Boolean {
        ensureLoaded()
        return comicZoomById[projectId] == true
    }

    @Synchronized
    fun setComicZoomMode(projectId: String, zoom: Boolean) {
        ensureLoaded()
        if (comicZoomById[projectId] == zoom) return
        if (zoom) {
            comicZoomById[projectId] = true
        } else {
            comicZoomById.remove(projectId)
        }
        persistProgress()
    }

    /** The picked storage folder for saving comics outside the app, or null before the first pick. */
    @Synchronized
    fun storageRoot(): String? {
        ensureLoaded()
        return storageRoot
    }

    @Synchronized
    fun storageRootName(): String? {
        ensureLoaded()
        return storageRootName
    }

    @Synchronized
    fun setStorageRoot(uri: String, name: String) {
        ensureLoaded()
        if (uri == storageRoot) return
        storageRoot = uri
        storageRootName = name
        persistProgress()
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true

        var legacyProgress: JSONObject? = null
        var legacyTextSize: Int? = null
        if (libraryFile.exists()) {
            runCatching {
                val root = JSONObject(libraryFile.readText())
                val projectArray = root.optJSONArray("projects") ?: JSONArray()
                for (i in 0 until projectArray.length()) {
                    // One bad entry must not wipe out the rest of the library.
                    runCatching { projects += readProject(projectArray.getJSONObject(i)) }
                }
                legacyProgress = root.optJSONObject("progress")
                if (root.has("textSize")) legacyTextSize = root.optInt("textSize", 1).coerceIn(0, 2)
            }.onFailure {
                // A corrupt file should not brick the app; start with an empty library.
                projects.clear()
                progressById.clear()
            }
        }

        val progressRoot = progressFile.takeIf { it.isFile }
            ?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }

        if (progressRoot != null) {
            readProgress(progressRoot.optJSONObject("progress") ?: JSONObject())
            textSizeLevel = progressRoot.optInt("textSize", 1).coerceIn(0, 2)
            val zoom = progressRoot.optJSONObject("comicZoom")
            if (zoom != null) {
                zoom.keys().forEach { id ->
                    if (zoom.optBoolean(id, false)) comicZoomById[id] = true
                }
            }
            storageRoot = progressRoot.optString("storageRoot").ifEmpty { null }
            storageRootName = progressRoot.optString("storageRootName").ifEmpty { null }
        } else {
            legacyProgress?.let(::readProgress)
            legacyTextSize?.let { textSizeLevel = it }
            if (legacyProgress != null || legacyTextSize != null) {
                // Write the new file first: a crash here leaves the legacy copy intact.
                val moved = runCatching { persistProgress() }.isSuccess && progressFile.isFile
                // Only then drop the old block, and only if the new one really is on disk.
                if (moved) runCatching { persistLibrary() }
            }
        }

        historyFile.takeIf { it.isFile }?.let { file ->
            runCatching {
                val root = JSONObject(file.readText())
                val entries = root.optJSONArray("history") ?: JSONArray()
                for (i in 0 until entries.length()) {
                    runCatching {
                        val item = entries.getJSONObject(i)
                        val entry = ReadingHistory(
                            id = item.getString("id"),
                            kind = parseProjectKind(item.optString("kind")),
                            sourceId = item.optString("sourceId").ifEmpty { null },
                            onlinePath = item.optString("onlinePath"),
                            title = item.optString("title"),
                            coverUrl = item.optString("coverUrl").ifEmpty { null },
                            totalChapters = item.optInt("totalChapters", 0),
                            chapterIndex = item.optInt("chapterIndex", 0),
                            chapterKey = item.optString("chapterKey").ifEmpty { null },
                            scrollIndex = item.optInt("scrollIndex", 0),
                            updatedAt = item.optLong("updatedAt", 0L),
                        )
                        if (entry.onlinePath.isNotEmpty() && entry.title.isNotEmpty()) {
                            historyById.remove(entry.id)
                            historyById[entry.id] = entry
                        }
                    }
                }
            }
        }
    }

    /** Reads a map of project id to position, as both `progress.json` and the legacy block hold it. */
    private fun readProgress(progressObject: JSONObject) {
        progressObject.keys().forEach { key ->
            runCatching {
                val value = progressObject.getJSONObject(key)
                progressById[key] = Progress(
                    chapterIndex = value.optInt("chapterIndex", 0),
                    scrollIndex = value.optInt("scrollIndex", 0),
                    scrollOffset = value.optInt("scrollOffset", 0),
                    chapterKey = value.optString("chapterKey").ifEmpty { null },
                    updatedAt = value.optLong("updatedAt", 0L),
                    rewritten = value.optBoolean("rewritten", false),
                    rewriteIndex = value.optInt("rewriteIndex", 0),
                    rewriteOffset = value.optInt("rewriteOffset", 0),
                    rewriteChapterIndex = value.optInt("rewriteChapterIndex", -1),
                )
            }
        }
        pruneProgress()
    }

    private fun pruneProgress() {
        while (progressById.size > MAX_PROGRESS_ENTRIES) {
            val eldest = progressById.minByOrNull { it.value.updatedAt }?.key ?: break
            progressById.remove(eldest)
        }
    }

    // Library files spell this "comic"; history files spell it "COMIC". Read either spelling,
    // but keep writing each file's established format.
    private fun parseProjectKind(raw: String): ProjectKind =
        if (raw.equals("COMIC", ignoreCase = true)) ProjectKind.COMIC else ProjectKind.NOVEL

    private fun readProject(item: JSONObject): Project {
        val chaptersArray = item.optJSONArray("chapters") ?: JSONArray()
        val chapters = buildList {
            for (c in 0 until chaptersArray.length()) {
                val chapter = chaptersArray.getJSONObject(c)
                add(
                    Chapter(
                        name = chapter.getString("name"),
                        uri = chapter.getString("uri"),
                        remote = chapter.optBoolean("remote", false),
                    )
                )
            }
        }
        return Project(
            id = item.getString("id"),
            name = item.optString("name", "Untitled"),
            treeUri = item.optString("treeUri"),
            chapters = chapters,
            importedAt = item.optLong("importedAt", 0L),
            onlinePath = item.optString("onlinePath").ifEmpty { null },
            totalChapters = if (item.has("totalChapters")) item.optInt("totalChapters") else null,
            newestFirst = item.optBoolean("newestFirst", false),
            coverUrl = item.optString("coverUrl").ifEmpty { null },
            updatedAt = item.optLong("updatedAt", 0L),
            newChapters = item.optInt("newChapters", 0),
            author = item.optString("author"),
            authorPath = item.optString("authorPath"),
            status = item.optString("status"),
            synopsis = item.optString("synopsis"),
            genres = item.optJSONArray("genres")?.let { array ->
                (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotEmpty) }
            }.orEmpty(),
            rating = item.optString("rating"),
            votes = item.optInt("votes", 0),
            summaryAt = item.optLong("summaryAt", 0L),
            kind = parseProjectKind(item.optString("kind")),
            sourceId = item.optString("sourceId").ifEmpty { null },
        )
    }

    /** Novels only: no reading position, so this runs only when the shelf changes. */
    private fun persistLibrary() {
        val projectArray = JSONArray()
        projects.forEach { project ->
            val chaptersArray = JSONArray()
            project.chapters.forEach { chapter ->
                chaptersArray.put(
                    JSONObject()
                        .put("name", chapter.name)
                        .put("uri", chapter.uri)
                        .apply { if (chapter.remote) put("remote", true) }
                )
            }
            projectArray.put(
                JSONObject()
                    .put("id", project.id)
                    .put("name", project.name)
                    .put("treeUri", project.treeUri)
                    .put("importedAt", project.importedAt)
                    .apply { project.onlinePath?.let { put("onlinePath", it) } }
                    .apply { project.totalChapters?.let { put("totalChapters", it) } }
                    .apply { if (project.newestFirst) put("newestFirst", true) }
                    .apply { project.coverUrl?.let { put("coverUrl", it) } }
                    .apply { if (project.updatedAt > 0) put("updatedAt", project.updatedAt) }
                    .apply { if (project.newChapters > 0) put("newChapters", project.newChapters) }
                    .apply { if (project.author.isNotEmpty()) put("author", project.author) }
                    .apply { if (project.authorPath.isNotEmpty()) put("authorPath", project.authorPath) }
                    .apply { if (project.status.isNotEmpty()) put("status", project.status) }
                    .apply { if (project.synopsis.isNotEmpty()) put("synopsis", project.synopsis) }
                    .apply { if (project.genres.isNotEmpty()) put("genres", JSONArray(project.genres)) }
                    .apply { if (project.rating.isNotEmpty()) put("rating", project.rating) }
                    .apply { if (project.votes > 0) put("votes", project.votes) }
                    .apply { if (project.summaryAt > 0) put("summaryAt", project.summaryAt) }
                    .apply { if (project.kind == ProjectKind.COMIC) put("kind", "comic") }
                    .apply { project.sourceId?.let { put("sourceId", it) } }
                    .put("chapters", chaptersArray)
            )
        }
        writeAtomically(
            libraryFile,
            JSONObject().put("projects", projectArray).toString().toByteArray(Charsets.UTF_8),
        )
    }

    /** Position and text size: small and written on every scroll pause. */
    private fun persistHistory() {
        val historyArray = JSONArray()
        historyById.values.forEach { entry ->
            historyArray.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("kind", if (entry.kind == ProjectKind.COMIC) "COMIC" else "NOVEL")
                    .apply { entry.sourceId?.let { put("sourceId", it) } }
                    .put("onlinePath", entry.onlinePath)
                    .put("title", entry.title)
                    .apply { entry.coverUrl?.let { put("coverUrl", it) } }
                    .put("totalChapters", entry.totalChapters)
                    .put("chapterIndex", entry.chapterIndex)
                    .apply { entry.chapterKey?.let { put("chapterKey", it) } }
                    .put("scrollIndex", entry.scrollIndex)
                    .put("updatedAt", entry.updatedAt),
            )
        }
        writeAtomically(
            historyFile,
            JSONObject().put("history", historyArray).toString().toByteArray(Charsets.UTF_8),
        )
    }

    private fun persistProgress() {
        val progressObject = JSONObject()
        progressById.forEach { (id, progress) ->
            progressObject.put(
                id,
                JSONObject()
                    .put("chapterIndex", progress.chapterIndex)
                    .put("scrollIndex", progress.scrollIndex)
                    .put("scrollOffset", progress.scrollOffset)
                    .apply { progress.chapterKey?.let { put("chapterKey", it) } }
                    .put("updatedAt", progress.updatedAt)
                    .put("rewritten", progress.rewritten)
                    .put("rewriteIndex", progress.rewriteIndex)
                    .put("rewriteOffset", progress.rewriteOffset)
                    .put("rewriteChapterIndex", progress.rewriteChapterIndex)
            )
        }
        val zoomObject = JSONObject()
        comicZoomById.forEach { (id, zoom) -> zoomObject.put(id, zoom) }
        val progressJson = JSONObject()
            .put("progress", progressObject)
            .put("textSize", textSizeLevel)
            .put("comicZoom", zoomObject)
        storageRoot?.let { progressJson.put("storageRoot", it) }
        storageRootName?.let { progressJson.put("storageRootName", it) }
        writeAtomically(progressFile, progressJson.toString().toByteArray(Charsets.UTF_8))
    }
}
