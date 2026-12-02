package com.ocam.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ocam.edit.EditRenderer
import com.ocam.io.ReviewShot
import com.ocam.lut.CubeLut
import com.ocam.lut.LutFile
import com.ocam.lut.LutrLook
import com.ocam.lut.LutrRepo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** What review needs of the camera to keep a look and to shoot through one. */
class LutrHost(
    /** The looks kept on this phone, and the one the camera is shooting through, by file name. */
    val luts: List<LutFile>,
    val active: String?,
    val folder: File,
    /** A file was added to [folder]. */
    val onChanged: () -> Unit,
    val onCamera: (String?) -> Unit,
    val onDelete: (String) -> Unit,
)

/** Which looks a swipe goes through. */
enum class LookSet(val label: String) { FILM("FILM"), GRADES("GRADES"), FAVS("FAVORITES") }

/** One look in the list being swiped: LUTr's, or a file already here. */
class LookItem(val title: String, val detail: String, val fileName: String, val remote: LutrLook?)

/** Left where it was the next time review is opened, for as long as the app lives. */
private object LutrSession {
    var set = LookSet.FILM
    var index = 0
}

@Stable
class LutrState {
    var on by mutableStateOf(false)
    var set by mutableStateOf(LutrSession.set)
    var index by mutableIntStateOf(LutrSession.index)
    var catalog by mutableStateOf<List<LutrLook>?>(null)
    /** The look on screen, coarse; null while there is none or it is on its way. */
    var cube by mutableStateOf<CubeLut?>(null)
    var note by mutableStateOf("")
    var busy by mutableStateOf(false)

    fun step(by: Int, count: Int) {
        if (count <= 0 || busy) return
        index = (index + by).mod(count)
        LutrSession.index = index
        note = ""
    }

    fun choose(next: LookSet) {
        set = next
        index = 0
        LutrSession.set = next
        LutrSession.index = 0
        note = ""
    }
}

fun lookItems(state: LutrState, host: LutrHost): List<LookItem> = when (state.set) {
    LookSet.FAVS -> host.luts.map { LookItem(it.label, "On this phone", it.name, null) }
    else -> state.catalog.orEmpty()
        .filter { it.film == (state.set == LookSet.FILM) }
        .map { LookItem(it.title, listOf(it.collection, it.license).filter(String::isNotEmpty).joinToString(" · "), it.fileName, it) }
}

/** Fetches the catalog when LUTr is switched on and the look as each one is swiped to. */
@Composable
fun LutrLoader(state: LutrState, host: LutrHost, repo: LutrRepo, look: LookItem?) {
    LaunchedEffect(state.on) {
        if (!state.on || state.catalog != null) return@LaunchedEffect
        try {
            state.catalog = withContext(Dispatchers.IO) { repo.catalog() }
        } catch (e: Exception) {
            if (state.set != LookSet.FAVS) state.choose(LookSet.FAVS)
            state.note = "LUTr cannot be reached - showing favorites"
        }
    }
    LaunchedEffect(state.on, look?.fileName, look?.remote?.id) {
        if (!state.on || look == null) {
            state.cube = null
            return@LaunchedEffect
        }
        // A quick run of swipes passes over looks; only the one stopped on is fetched.
        delay(120)
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                look.remote?.let(repo::preview)
                    ?: File(host.folder, look.fileName).inputStream().use { CubeLut.parse(look.fileName, it) }
            }.getOrNull()
        }
        state.cube = loaded
        if (loaded == null) state.note = "Cannot load ${look.title}"
    }
}

/** The name of the look on screen and what can be done with it. */
@Composable
fun LutrBar(
    state: LutrState,
    host: LutrHost,
    repo: LutrRepo,
    items: List<LookItem>,
    look: LookItem?,
    shot: ReviewShot?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val kept = look != null && host.luts.any { it.name == look.fileName }
    val shooting = look != null && host.active == look.fileName

    /** The look in full: the file if it is kept, else fetched, into [into] or for this once. */
    fun full(item: LookItem, into: File?): CubeLut {
        val here = File(host.folder, item.fileName)
        if (here.exists()) return here.inputStream().use { CubeLut.parse(item.fileName, it) }
        val remote = item.remote ?: throw IllegalStateException("${item.fileName} is gone")
        return repo.fetchCube(remote, into ?: repo.scratchFile())
    }

    fun run(failed: String, work: suspend () -> String) {
        state.busy = true
        state.note = ""
        scope.launch {
            state.note = try {
                work()
            } catch (e: Exception) {
                failed
            }
            state.busy = false
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0x99000000), RoundedCornerShape(4.dp))
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = when {
                state.note.isNotEmpty() -> state.note
                look != null -> "${state.index.mod(items.size) + 1} of ${items.size} · ${look.title} · ${look.detail}"
                state.set == LookSet.FAVS -> "No favorites yet"
                state.catalog == null -> "Asking LUTr…"
                else -> "Nothing in this set"
            },
            color = Color.White,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FlatButton(
                label = state.set.label,
                active = false,
                enabled = !state.busy,
                onClick = { state.choose(LookSet.entries[(state.set.ordinal + 1) % LookSet.entries.size]) },
            )
            FlatButton(
                label = if (kept) "★ FAVORITE" else "☆ FAVORITE",
                active = kept,
                enabled = look != null && !state.busy,
                onClick = {
                    val item = look ?: return@FlatButton
                    if (kept) {
                        host.onDelete(item.fileName)
                        state.note = "Removed ${item.title}"
                    } else {
                        run("Could not fetch ${item.title}") {
                            withContext(Dispatchers.IO) { full(item, File(host.folder, item.fileName)) }
                            host.onChanged()
                            "Kept ${item.title} on this phone"
                        }
                    }
                },
            )
            FlatButton(
                label = "CAMERA",
                active = shooting,
                enabled = look != null && !state.busy,
                onClick = {
                    val item = look ?: return@FlatButton
                    if (shooting) {
                        host.onCamera(null)
                        state.note = "The camera shoots plain again"
                    } else {
                        // The camera reads the look off disk, so it is kept first.
                        run("Could not fetch ${item.title}") {
                            withContext(Dispatchers.IO) { full(item, File(host.folder, item.fileName)) }
                            host.onChanged()
                            host.onCamera(item.fileName)
                            "The camera now shoots ${item.title}"
                        }
                    }
                },
            )
            FlatButton(
                label = if (state.busy) "WORKING…" else "APPLY",
                active = false,
                enabled = look != null && shot != null && !shot.isVideo && !state.busy,
                onClick = {
                    val item = look ?: return@FlatButton
                    val picture = shot ?: return@FlatButton
                    run("Could not apply ${item.title}") {
                        val name = withContext(Dispatchers.IO) {
                            EditRenderer.saveGraded(context, picture.primary, picture.baseName, full(item, null))
                        }
                        if (name != null) "Saved $name" else "Could not apply ${item.title}"
                    }
                },
            )
        }
    }
}

@Composable
fun rememberLutrState(): LutrState = remember { LutrState() }
