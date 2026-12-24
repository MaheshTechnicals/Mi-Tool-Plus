package com.maheshtechnicals.mitoolplus.universal.script

/**
 * Builds the name -> source lookup used by flash scripts (audit F12).
 *
 * Rules, independent of the order files are added:
 *  1. Every file's own names (file name and stem, any case) are exact keys and always win.
 *  2. A slot-less file may also answer to its slotted names (boot.img -> boot_a / boot_b).
 *  3. A slotted file (boot_a.img) never answers for the other slot, and answers for the bare name
 *     ("boot") only when it is the single variant. If both A and B exist the bare name is ambiguous and absent.
 */
class FileMapIndex<T> {
    private val entries = ArrayList<Pair<String, T>>()

    fun add(name: String, source: T) { entries += name to source }

    fun build(): Map<String, T> {
        val out = HashMap<String, T>()
        fun stem(n: String) = if (n.contains('.')) n.substringBeforeLast('.') else n
        fun clean(n: String) = stem(n).lowercase().removeSuffix("_a").removeSuffix("_b")
        fun isSlotted(n: String) = stem(n).lowercase().let { it.endsWith("_a") || it.endsWith("_b") }

        // 1. exact keys. Lower-case aliases go in first, in name order, so that for `Boot.img` next to `boot.img` the file
        //    whose own spelling matches a key always wins it, whatever order they were added (audit C23).
        for ((name, src) in entries.sortedBy { it.first }) {
            out.putIfAbsent(name.lowercase(), src); out.putIfAbsent(stem(name).lowercase(), src)
        }
        for ((name, src) in entries) {
            out[name] = src; out[stem(name)] = src
        }
        val byClean = entries.groupBy { clean(it.first) }
        for ((c, files) in byClean) {
            val plain = files.filter { !isSlotted(it.first) }
            val slotted = files.filter { isSlotted(it.first) }
            val bareKeys = listOf(c, "$c.img", "$c.bin")
            val slotKeys = listOf("${c}_a", "${c}_a.img", "${c}_b", "${c}_b.img")
            if (plain.size == 1) {
                bareKeys.forEach { out.putIfAbsent(it, plain[0].second) }
                slotKeys.forEach { out.putIfAbsent(it, plain[0].second) }
            } else if (plain.isEmpty() && slotted.size == 1) {
                bareKeys.forEach { out.putIfAbsent(it, slotted[0].second) }
            }
            if (c == "preloader_raw" || c.startsWith("preloader")) {
                val one = (plain.singleOrNull() ?: slotted.singleOrNull())?.second
                if (one != null) listOf("preloader", "preloader.img", "preloader_a", "preloader_a.img", "preloader_b", "preloader_b.img")
                    .forEach { out.putIfAbsent(it, one) }
            }
        }
        return out
    }
}

internal data class ScannedRomFile<T>(val path: String, val name: String, val size: Long, val source: T)

/**
 * The first two files that share a name but not their content. Whichever won would be flashed without the user knowing
 * which one it was (G-12), so a folder load is refused and names both.
 */
internal fun <T> findConflictingFiles(
    files: List<ScannedRomFile<T>>,
    isRelevant: (String) -> Boolean,
    sameContent: (T, T) -> Boolean
): Pair<ScannedRomFile<T>, ScannedRomFile<T>>? =
    files.filter { isRelevant(it.name) }.groupBy { it.name.lowercase() }.values.firstNotNullOfOrNull { group ->
        val first = group.first()
        group.drop(1).firstOrNull { it.size != first.size || !sameContent(first.source, it.source) }?.let { first to it }
    }

/** Byte-by-byte comparison of two streams; [checkActive] throws when the load was cancelled. */
internal fun sameStreamContent(first: java.io.InputStream, second: java.io.InputStream, checkActive: () -> Unit): Boolean {
    val left = ByteArray(64 * 1024)
    val right = ByteArray(left.size)
    fun fill(stream: java.io.InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val count = stream.read(buffer, offset, buffer.size - offset)
            if (count < 0) break
            offset += count
        }
        return offset
    }
    while (true) {
        checkActive()
        val count = fill(first, left)
        if (fill(second, right) != count) return false
        if (count == 0) return true
        for (i in 0 until count) if (left[i] != right[i]) return false
    }
}
