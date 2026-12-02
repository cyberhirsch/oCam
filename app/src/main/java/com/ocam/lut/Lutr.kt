package com.ocam.lut

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

private const val TAG = "Lutr"

/** Where LUTr is published. Everything below is a file under it; nothing is sent there but the request. */
private const val LUTR_SITE = "https://cyberhirsch.github.io/LUTr/"

/** How long a copy of the catalog is taken as current before it is asked for again. */
private const val CATALOG_FRESH_MS = 24L * 60 * 60 * 1000

/** The small pictures of looks that are kept, so swiping back costs nothing. */
private const val MOST_ATLASES = 200

/** One look in LUTr's catalog, as far as this app needs to know it. */
class LutrLook(
    val id: String,
    val title: String,
    val collection: String,
    /** Whether it copies a film stock, as against being somebody's grade. */
    val film: Boolean,
    val license: String,
    /** Under the site: the cube, which is published gzipped, and the small picture of it. */
    val cubePath: String,
    val atlasPath: String,
    val atlasSize: Int,
) {
    /** What it is called once kept on the phone. */
    val fileName: String get() = lookFileName(title)
}

/** A title as a file name: nothing a file system minds, and still readable in the list. */
fun lookFileName(title: String): String {
    val clean = title.map { if (it.isLetterOrDigit() || it in " -_()+.") it else ' ' }
        .joinToString("")
        .replace(Regex("\\s+"), " ")
        .trim()
        .trim('.')
        .take(60)
        .trim()
    return clean.ifEmpty { "look" } + ".cube"
}

/**
 * Whether a look can be laid straight over a phone's picture. One made for a camera's log
 * recording expects something much flatter and would come out harsh; those stay on the site.
 */
fun usableOnAPhone(transformClass: String, cubeKind: String, inputGamut: String, inputTransfer: String): Boolean =
    (transformClass == "film-emulation" || transformClass == "creative-look") &&
        cubeKind == "3D" &&
        inputGamut == "rec709" &&
        (inputTransfer == "srgb" || inputTransfer == "rec709")

/** Film stocks first, then grades, each by name: the order they are swiped through in. */
fun parseLutrCatalog(json: String): List<LutrLook> {
    val entries = JSONObject(json).getJSONArray("luts")
    val looks = ArrayList<LutrLook>()
    for (i in 0 until entries.length()) {
        val entry = entries.optJSONObject(i) ?: continue
        val kind = entry.optString("transformClass")
        if (!usableOnAPhone(kind, entry.optString("cubeKind"), entry.optString("inputGamut"), entry.optString("inputTransfer"))) {
            continue
        }
        val cube = entry.optString("clientLut")
        val atlas = entry.optString("previewAtlas")
        if (cube.isEmpty() || atlas.isEmpty() || entry.isNull("clientLut") || entry.isNull("previewAtlas")) continue
        looks += LutrLook(
            id = entry.optString("id"),
            title = entry.optString("title").ifEmpty { entry.optString("id") },
            collection = entry.optString("collection"),
            film = kind == "film-emulation",
            license = entry.optString("license"),
            cubePath = cube,
            atlasPath = atlas,
            atlasSize = entry.optInt("previewAtlasSize", 33),
        )
    }
    return looks.sortedWith(compareByDescending<LutrLook> { it.film }.thenBy { it.title.lowercase() })
}

/**
 * LUTr as this phone sees it. The catalog and the small pictures of looks are kept in the cache,
 * which Android may empty; a look that is to stay is written into the LUT folder instead.
 */
class LutrRepo(context: Context) {

    private val cache = File(context.applicationContext.cacheDir, "lutr").apply { mkdirs() }
    private val atlases = File(cache, "atlas").apply { mkdirs() }
    private var looks: List<LutrLook>? = null

    /**
     * Every look that suits a phone. Asked of the site at most once a day; without a connection
     * the last copy does.
     *
     * @throws IOException when there is neither a connection nor a copy.
     */
    @Synchronized
    fun catalog(): List<LutrLook> {
        looks?.let { return it }
        val file = File(cache, "catalog.json")
        val stale = !file.exists() || System.currentTimeMillis() - file.lastModified() > CATALOG_FRESH_MS
        if (stale) {
            try {
                download("data/catalog.json", file, gzipped = false)
            } catch (e: Exception) {
                if (!file.exists()) throw IOException("LUTr cannot be reached", e)
                Log.w(TAG, "Using the kept catalog", e)
            }
        }
        val parsed = try {
            parseLutrCatalog(file.readText())
        } catch (e: Exception) {
            file.delete()
            throw IOException("LUTr's catalog cannot be read", e)
        }
        looks = parsed
        return parsed
    }

    /** The look, coarse but quick: twenty-odd kilobytes instead of a megabyte. */
    fun preview(look: LutrLook): CubeLut {
        val file = File(atlases, safe(look.id) + ".png")
        if (!file.exists()) {
            trim()
            download(look.atlasPath, file, gzipped = false)
        }
        val bitmap = BitmapFactory.decodeFile(file.path) ?: run {
            file.delete()
            throw IOException("${look.title} has no usable preview")
        }
        try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return cubeFromAtlas(look.title, look.atlasSize, pixels)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * The look in full, written to [destination]. It is read through before it is given its name,
     * so a broken download never becomes a file that is offered.
     */
    fun fetchCube(look: LutrLook, destination: File): CubeLut {
        val staged = File(destination.parentFile, ".fetching")
        try {
            download(look.cubePath + ".gz", staged, gzipped = true)
            val cube = staged.inputStream().use { CubeLut.parse(look.title, it) }
            destination.delete()
            if (!staged.renameTo(destination)) throw IOException("Cannot keep ${destination.name}")
            return cube
        } finally {
            staged.delete()
        }
    }

    /** A place for a cube that is only wanted once. */
    fun scratchFile(): File = File(cache, "once.cube")

    private fun trim() {
        val kept = atlases.listFiles() ?: return
        if (kept.size < MOST_ATLASES) return
        kept.sortedBy { it.lastModified() }.take(kept.size - MOST_ATLASES / 2).forEach { it.delete() }
    }

    private fun safe(id: String): String = id.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")

    private fun download(path: String, destination: File, gzipped: Boolean) {
        val connection = URL(LUTR_SITE + path).openConnection() as HttpURLConnection
        val staged = File(destination.parentFile, destination.name + ".part")
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 20_000
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("LUTr answered ${connection.responseCode} for $path")
            }
            connection.inputStream.use { raw ->
                val input = if (gzipped) GZIPInputStream(raw) else raw
                staged.outputStream().use { input.copyTo(it) }
            }
            destination.delete()
            if (!staged.renameTo(destination)) throw IOException("Cannot write ${destination.name}")
        } finally {
            staged.delete()
            connection.disconnect()
        }
    }
}
