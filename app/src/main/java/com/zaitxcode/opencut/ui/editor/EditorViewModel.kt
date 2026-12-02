
package com.zaitxcode.opencut.ui.editor

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zaitxcode.opencut.core.editor.EditorStore
import com.zaitxcode.opencut.core.editor.newProject
import com.zaitxcode.opencut.core.media.MediaKind
import com.zaitxcode.opencut.core.media.MediaProbe
import com.zaitxcode.opencut.core.model.Adjustment
import com.zaitxcode.opencut.core.model.FilterSpec
import com.zaitxcode.opencut.core.model.Canvas
import com.zaitxcode.opencut.core.model.Clip
import com.zaitxcode.opencut.core.model.KeyframeKind
import com.zaitxcode.opencut.core.model.Material
import com.zaitxcode.opencut.core.model.MaterialKind
import com.zaitxcode.opencut.core.model.Project
import com.zaitxcode.opencut.core.model.Segment
import com.zaitxcode.opencut.core.model.TransitionSpec
import com.zaitxcode.opencut.core.store.ProjectStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Holds the editing session of the open project.
 */
class EditorViewModel(application: Application) : AndroidViewModel(application) {

    private val projectStore: ProjectStore =
        (application as com.zaitxcode.opencut.OpenCutApp).projectStore

    private val _project = MutableStateFlow(newProject("Untitled"))
    val project: StateFlow<Project> = _project.asStateFlow()

    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _playheadUs = MutableStateFlow(0L)
    val playheadUs: StateFlow<Long> = _playheadUs.asStateFlow()

    private val _selectedSegmentId = MutableStateFlow<String?>(null)
    val selectedSegmentId: StateFlow<String?> = _selectedSegmentId.asStateFlow()

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    private val _exporting = MutableStateFlow(false)
    val exporting: StateFlow<Boolean> = _exporting.asStateFlow()

    private val _uris = MutableStateFlow<Map<String, Uri>>(emptyMap())
    val uris: StateFlow<Map<String, Uri>> = _uris.asStateFlow()

    private var store: EditorStore? = null

    val isOpen: Boolean get() = store != null

    val selectedSegment: Segment?
        get() = _selectedSegmentId.value?.let { id ->
            project.value.segment(id)?.second
        }

    fun open(project: Project) {
        if (store != null) return
        store = EditorStore(project)
        _project.value = project
    }

    fun load(projectId: String) {
        viewModelScope.launch {
            val loaded = projectStore.readProject(projectId)
            open(loaded ?: newProject("Untitled"))
        }
    }

    private fun session(): EditorStore =
        store ?: EditorStore(_project.value).also { store = it }

    private fun mutate(block: EditorStore.() -> Unit) {
        val active = session()
        active.apply(block)
        publish(active)
    }

    private fun publish(active: EditorStore) {
        _project.value = active.project
        _selectedSegmentId.value = active.selection.segmentId
        _playheadUs.value = active.playheadUs
        _canUndo.value = active.canUndo
        _canRedo.value = active.canRedo
        scheduleSave(active.project)
    }

    private var saveJob: Job? = null

    private fun scheduleSave(project: Project) {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(700)
            projectStore.writeProject(
                project.copy(updatedAt = System.currentTimeMillis())
            )
        }
    }

    fun select(segmentId: String?, trackId: String? = null) {
        val active = store ?: return
        active.select(segmentId, trackId)
        publish(active)
    }

    fun seek(timeUs: Long) {
        val active = store ?: return
        active.seek(timeUs)
        publish(active)
    }

    private var playJob: Job? = null

    fun setPlaying(value: Boolean) {
        if (_playing.value == value) return

        _playing.value = value
        playJob?.cancel()

        if (!value) return

        playJob = viewModelScope.launch {
            var last = System.nanoTime()

            while (isActive) {
                kotlinx.coroutines.delay(16)

                val now = System.nanoTime()
                val deltaUs = (now - last) / 1_000
                last = now

                val active = session()
                val total = active.project.durationUs

                if (total <= 0L) {
                    _playing.value = false
                    break
                }

                val next = active.playheadUs + deltaUs

                if (next >= total) {
                    active.seek(total)
                    _playheadUs.value = total
                    _playing.value = false
                    break
                }

                active.seek(next)
                _playheadUs.value = next
            }
        }
    }

    fun undo() = mutate { undo() }

    fun redo() = mutate { redo() }

    fun split() = mutate { splitAtPlayhead() }

    fun delete() = mutate { deleteSelected() }

    fun duplicate() = mutate { duplicateSelected() }

    fun moveSegment(segmentId: String, newStartUs: Long) =
        mutate { moveSegment(segmentId, newStartUs) }

    fun trimSegment(
        segmentId: String,
        startUs: Long,
        durationUs: Long
    ) = mutate {
        trimSegment(segmentId, startUs, durationUs)
    }

    fun setSpeed(speed: Float) =
        mutate { selectedSegment?.let { setSpeed(it.id, speed) } }

    fun setVolume(volume: Float) =
        mutate { selectedSegment?.let { setVolume(it.id, volume) } }

    fun setMuted(muted: Boolean) =
        mutate { selectedSegment?.let { setMuted(it.id, muted) } }

    fun updateClip(transform: (Clip) -> Clip) =
        mutate { selectedSegment?.let { updateClip(it.id, transform) } }

    fun applyAdjustment(block: (Adjustment) -> Adjustment) =
        mutate { selectedSegment?.let { applyAdjustment(it.id, block) } }

    fun addText(content: String) = mutate { addText(content) }

    fun addSticker(resourceId: String, name: String) =
        mutate { addSticker(resourceId, name) }

    fun addKeyframe(kind: KeyframeKind) =
        mutate { selectedSegment?.let { addKeyframe(it.id, kind) } }

    fun applyLook(lookId: String, intensity: Float = 1f) = mutate {
        val segment = selectedSegment ?: return@mutate

        val material = Material(
            id = UUID.randomUUID().toString(),
            kind = MaterialKind.FILTER,
            name = lookId.lowercase().replaceFirstChar(Char::uppercase),
            filter = FilterSpec(
                id = lookId.uppercase(),
                name = lookId,
                intensity = intensity
            ),
        )

        applyFilter(segment.id, material)
    }

    fun clearFilter() = mutate {
        selectedSegment?.let { clearFilter(it.id) }
    }

    fun applyTransition(name: String, durationUs: Long) = mutate {
        val segment = selectedSegment ?: return@mutate

        val material = Material(
            id = UUID.randomUUID().toString(),
            kind = MaterialKind.TRANSITION,
            name = name,
            transition = TransitionSpec(
                name = name,
                durationUs = durationUs
            ),
        )

        applyTransition(segment.id, material, durationUs)
    }

    fun clearTransition() = mutate {
        selectedSegment?.let { clearTransition(it.id) }
    }

    fun setCanvasRatio(ratio: String, width: Int, height: Int) =
        mutate {
            setCanvas(Canvas(width, height, ratio))
        }

    /**
     * Imports media and automatically adjusts the canvas
     * to match the orientation of the first visual media.
     *
     * Landscape media uses 16:9.
     * Portrait media uses 9:16.
     * Audio-only imports preserve the current canvas.
     */
    fun importMedia(uris: List<Uri>) {
        if (uris.isEmpty()) return

        viewModelScope.launch {
            val app = getApplication<Application>()

            val imported = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    val local = copyIntoStorage(app, uri)

                    val info = MediaProbe.probe(app, local)
                        ?: return@mapNotNull null

                    val kind = when (info.kind) {
                        MediaKind.IMAGE -> MaterialKind.IMAGE
                        MediaKind.AUDIO -> MaterialKind.AUDIO
                        MediaKind.VIDEO -> MaterialKind.VIDEO
                    }

                    Material(
                        id = UUID.randomUUID().toString(),
                        kind = kind,
                        path = local.toString(),
                        name = fileNameOf(uri),
                        durationUs = info.durationUs,
                        width = info.displayWidth,
                        height = info.displayHeight,
                        frameRate = info.frameRate,
                        hasAudio = info.hasAudio,
                    ) to local
                }
            }

            if (imported.isEmpty()) return@launch

            _uris.value = _uris.value +
                imported.associate { it.first.id to it.second }

            // Find the first imported image or video.
            // Audio files do not determine the canvas ratio.
            val firstVisual = imported.firstOrNull {
                it.first.kind == MaterialKind.VIDEO ||
                    it.first.kind == MaterialKind.IMAGE
            }?.first

            mutate {

                // Automatically select landscape or portrait canvas.
                firstVisual?.let { media ->

                    val width = media.width.coerceAtLeast(1)
                    val height = media.height.coerceAtLeast(1)

                    if (width >= height) {
                        setCanvas(Canvas(1920, 1080, "16:9"))
                    } else {
                        setCanvas(Canvas(1080, 1920, "9:16"))
                    }
                }

                // Add all imported media to the timeline.
                imported.forEach { (material, _) ->
                    addMedia(material)
                }
            }
        }
    }

    private fun copyIntoStorage(app: Application, uri: Uri): Uri =
        runCatching {
            val dir = File(app.filesDir, "media").apply {
                mkdirs()
            }

            val mime = app.contentResolver.getType(uri).orEmpty()

            val extension = extensionFor(mime)
                ?: uri.lastPathSegment
                    ?.substringAfterLast('.', "")
                    ?.takeIf { it.length in 1..5 }
                ?: "bin"

            val target = File(
                dir,
                UUID.randomUUID().toString() + "." + extension
            )

            app.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output)
                }
            } ?: return uri

            Uri.fromFile(target)
        }.getOrDefault(uri)

    private fun extensionFor(mime: String): String? = when {
        mime.startsWith("image/jpeg") -> "jpg"
        mime.startsWith("image/png") -> "png"
        mime.startsWith("image/webp") -> "webp"
        mime.startsWith("image/heic") ||
            mime.startsWith("image/heif") -> "heic"
        mime.startsWith("image/gif") -> "gif"
        mime.startsWith("video/mp4") -> "mp4"
        mime.startsWith("video/quicktime") -> "mov"
        mime.startsWith("video/webm") -> "webm"
        mime.startsWith("video/3gpp") -> "3gp"
        mime.startsWith("audio/mpeg") -> "mp3"
        mime.startsWith("audio/mp4") ||
            mime.startsWith("audio/aac") -> "m4a"
        mime.startsWith("audio/ogg") -> "ogg"
        mime.startsWith("audio/wav") ||
            mime.startsWith("audio/x-wav") -> "wav"
        mime.startsWith("audio/") -> "m4a"
        else -> null
    }

    private fun fileNameOf(uri: Uri): String {
        val raw = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }

        if (raw != null && '.' in raw) {
            return raw.substringBeforeLast('.')
        }

        return raw ?: "media"
    }

    fun save() {
        val active = store ?: return
        val snapshot = active.project

        viewModelScope.launch {
            projectStore.writeProject(
                snapshot.copy(updatedAt = System.currentTimeMillis())
            )
        }
    }

    suspend fun listProjects(): List<Project> =
        projectStore.listProjects()
}
