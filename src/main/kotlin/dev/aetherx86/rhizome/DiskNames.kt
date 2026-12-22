package dev.omakasekim.rhizome

import java.text.Normalizer

/**
 * Chooses where each file of a torrent is stored.
 *
 * Two kinds of names are written under a different name instead of being refused:
 * - names that cannot exist on Windows: reserved device names (`CON`, `nul.txt`, `COM1`), a
 *   trailing dot or space, and the characters `< > : " | ? *` or control characters;
 * - names that would land on the same file as an earlier entry, because they differ only in case
 *   (`A.txt` and `a.txt`) or in Unicode normalization (NFC and NFD spellings of `é`), which
 *   case-insensitive filesystems such as APFS and NTFS treat as one file.
 *
 * The rules are the same on every platform, so a torrent is laid out identically everywhere and a
 * copy made on Linux can be verified on macOS. Only names that could escape the download folder
 * (`.`, `..`, empty, or containing `/` or `\`) are still refused, by [isWritable].
 */
object DiskNames {
    private val WINDOWS_RESERVED = Regex("^(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])(\\..*)?$", RegexOption.IGNORE_CASE)
    private const val ILLEGAL = "<>:\"|?*"

    /** Whether a torrent may use this path element at all. Anything else is rewritten, not refused. */
    fun isWritable(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." && name.none { it == '/' || it == '\\' }

    /** Rewrites one path element into a name every common filesystem accepts. */
    fun sanitize(name: String): String {
        val chars = StringBuilder(name.length + 1)
        for (c in name) chars.append(if (c.code < 0x20 || c == '\u007F' || c in ILLEGAL) '_' else c)
        var end = chars.length
        while (end > 0 && (chars[end - 1] == '.' || chars[end - 1] == ' ')) {
            chars.setCharAt(end - 1, '_')
            end--
        }
        val text = chars.toString()
        if (!WINDOWS_RESERVED.matches(text)) return text
        val dot = text.indexOf('.')
        return if (dot < 0) text + "_" else text.substring(0, dot) + "_" + text.substring(dot)
    }

    /**
     * The key under which two names are the same file on a case-insensitive, normalization-
     * insensitive filesystem: NFC, then the per-character case folding `equalsIgnoreCase` uses.
     */
    fun collisionKey(name: String): String {
        val nfc = Normalizer.normalize(name, Normalizer.Form.NFC)
        val out = StringBuilder(nfc.length)
        var i = 0
        while (i < nfc.length) {
            val cp = nfc.codePointAt(i)
            out.appendCodePoint(Character.toLowerCase(Character.toUpperCase(cp)))
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    private class Folder {
        /** Collision key to the entry stored under it: its name on disk, and its contents if a folder. */
        val entries = HashMap<String, Pair<String, Folder?>>()
    }

    /** `a.txt` becomes `a (1).txt`, a folder or a name without an extension `a (1)`. */
    private fun numbered(name: String, n: Int, isFile: Boolean): String {
        val dot = if (isFile) name.lastIndexOf('.') else -1
        return if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
    }

    private fun claim(folder: Folder, wanted: String, isFile: Boolean): Pair<String, Folder?> {
        var candidate = wanted
        var n = 0
        while (collisionKey(candidate) in folder.entries) candidate = numbered(wanted, ++n, isFile)
        val entry = candidate to (if (isFile) null else Folder())
        folder.entries[collisionKey(candidate)] = entry
        return entry
    }

    /**
     * Returns the disk path of each file, the torrent [name] first. [relative] holds each file's
     * path inside the torrent folder, or is null for a single-file torrent.
     *
     * Files are placed in torrent order, so the first of two clashing names keeps its name and the
     * later one is numbered. Folders whose names clash are merged rather than numbered, since files
     * in them only clash if their own names do, and that is handled file by file.
     */
    fun assign(name: String, relative: List<List<String>>?): List<List<String>> {
        val top = sanitize(name)
        if (relative == null) return listOf(listOf(top))
        val root = Folder()
        return relative.map { parts ->
            val out = ArrayList<String>(parts.size + 1)
            out.add(top)
            var folder = root
            for ((i, part) in parts.withIndex()) {
                val wanted = sanitize(part)
                val isFile = i == parts.lastIndex
                val existing = folder.entries[collisionKey(wanted)]
                val entry = if (!isFile && existing?.second != null) existing else claim(folder, wanted, isFile)
                out.add(entry.first)
                entry.second?.let { folder = it }
            }
            out
        }
    }
}
