package dev.omakasekim.rhizome

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** File names that collide on case-insensitive filesystems, or are not valid on Windows. */
class DiskNamesTest {
    private val temp = ArrayList<Path>()
    private val closers = ArrayList<AutoCloseable>()

    @AfterTest
    fun cleanup() {
        for (c in closers.reversed()) runCatching { c.close() }
        for (t in temp) t.toFile().deleteRecursively()
    }

    private fun dir(): Path = Files.createTempDirectory("rhizome-names").also { temp.add(it) }

    private fun bytes(size: Int, seed: Long) = ByteArray(size).also { Random(seed).nextBytes(it) }

    private fun diskFile(root: Path, file: TorrentFile): Path {
        var path = root
        for (part in file.diskPath) path = path.resolve(part)
        return path
    }

    private val nfc = "caf\u00e9.txt"
    private val nfd = "cafe\u0301.txt"

    /** Torrent order matters: the first of two clashing names keeps its name. */
    private val paths = listOf(
        listOf("A.txt"),
        listOf("a.txt"),
        listOf(nfc),
        listOf(nfd),
        listOf("Dir", "one.bin"),
        listOf("dir", "ONE.bin"),
        listOf("f"),
        listOf("F", "inner"),
        listOf("CON"),
        listOf("nul.txt"),
        listOf("what?.txt"),
        listOf("trailing."),
        listOf("a (1).txt"),
    )

    @Test
    fun collidingNamesAreRenamedDeterministically() {
        val meta = Metainfo.parse(Metainfo.create("multi", paths.map { it to ByteArray(1) }, 16 * 1024, singleFile = false))
        val stored = meta.files.map { it.diskPath.drop(1).joinToString("/") }
        assertEquals(
            listOf(
                "A.txt", "a (1).txt", nfc, "cafe\u0301 (1).txt", "Dir/one.bin", "Dir/ONE (1).bin", "f", "F (1)/inner",
                "CON_", "nul_.txt", "what_.txt", "trailing_", "a (1) (1).txt",
            ),
            stored,
        )
        assertEquals(paths, meta.files.map { it.path.drop(1) }, "the torrent's own names are kept")
        val keys = meta.files.map { file -> file.diskPath.joinToString("/") { DiskNames.collisionKey(it) } }
        assertEquals(keys.size, keys.toSet().size, "no two files may share a path on a case-insensitive disk")
        assertEquals(
            listOf("a.txt", nfd, "dir/ONE.bin", "F/inner", "CON", "nul.txt", "what?.txt", "trailing.", "a (1).txt"),
            meta.renamedFiles.map { it.path.drop(1).joinToString("/") },
        )
        assertEquals(meta.renamedFiles.size, meta.renameWarnings().size)
        // Offsets stay those of the torrent, so pieces still map onto the same bytes.
        assertEquals((paths.indices).map { it.toLong() }, meta.files.map { it.offset })
    }

    @Test
    fun ordinaryTorrentsAreNotRenamed() {
        val meta = Metainfo.parse(
            Metainfo.create("multi", listOf(listOf("a.txt"), listOf("b", "a.txt"), listOf("한글.txt")).map { it to ByteArray(3) }, 16 * 1024, singleFile = false),
        )
        assertTrue(meta.renamedFiles.isEmpty())
        assertTrue(meta.renameWarnings().isEmpty())
    }

    @Test
    fun aSingleFileTorrentWithAnInvalidNameIsStoredUnderAValidOne() {
        val meta = Metainfo.parse(Metainfo.create("aux.log", listOf(listOf("aux.log") to ByteArray(9)), 16 * 1024))
        assertEquals(listOf("aux_.log"), meta.files.single().diskPath)
        assertEquals("aux.log", meta.name)
    }

    @Test
    fun namesThatCouldEscapeTheFolderAreStillRefused() {
        for (bad in listOf("..", ".", "", "a/b", "a\\b", "C:\\x")) {
            assertFailsWith<InvalidTorrent>(bad) {
                Metainfo.parse(Metainfo.create("multi", listOf(listOf(bad) to ByteArray(1)), 16 * 1024, singleFile = false))
            }
        }
    }

    @Test
    fun bothCollidingFilesKeepTheirExactBytesAfterDownload() = runBlocking {
        // Sizes straddle piece boundaries, so a wrong file mapping would fail the hash checks.
        val contents = paths.mapIndexed { i, _ -> bytes(7_000 + i * 3_331, i.toLong() + 10) }
        val meta = Metainfo.parse(Metainfo.create("multi", paths.zip(contents), 16 * 1024, singleFile = false))
        val seedRoot = dir()
        for ((file, data) in meta.files.zip(contents)) {
            val path = diskFile(seedRoot, file)
            Files.createDirectories(path.parent)
            Files.write(path, data)
        }
        val seeder = RhizomeClient(ClientConfig(allowPrivateAddresses = true)).also { closers.add(it) }
        val seed = seeder.add(meta, seedRoot)
        withTimeout(60_000) { seed.awaitComplete() }

        val target = dir()
        val leecher = RhizomeClient(ClientConfig(allowPrivateAddresses = true)).also { closers.add(it) }
        val leech = leecher.add(meta, target)
        leech.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), seeder.port))
        withTimeout(60_000) { leech.awaitComplete() }
        leecher.close()

        for ((file, data) in meta.files.zip(contents)) {
            assertContentEquals(data, Files.readAllBytes(diskFile(target, file)), "contents of ${file.path}")
        }
        val onDisk = Files.walk(target).use { stream -> stream.filter { Files.isRegularFile(it) }.count() }
        assertEquals(paths.size.toLong(), onDisk, "every file is its own file on disk")
        PieceStore(meta, target, readOnly = true).use { store ->
            assertEquals(meta.pieceCount, store.verifyExisting().cardinality())
        }
    }

    @Test
    fun theCommandLineWarnsAndShowsWhereFilesAreStored() {
        val torrent = dir().resolve("t.torrent")
        Files.write(torrent, Metainfo.create("multi", listOf(listOf("A.txt"), listOf("a.txt")).map { it to ByteArray(2) }, 16 * 1024, singleFile = false))
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = Cli(PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8))
            .run(arrayOf("verify", torrent.toString(), "--dir", dir().toString()))
        assertEquals(1, code)
        val warning = err.toString(Charsets.UTF_8)
        assertTrue("warning: \"multi/a.txt\" is stored as \"multi/a (1).txt\"" in warning, warning)
        val info = ByteArrayOutputStream()
        Cli(PrintStream(info, true, Charsets.UTF_8), PrintStream(ByteArrayOutputStream())).run(arrayOf("info", torrent.toString()))
        assertTrue("stored as multi/a (1).txt" in info.toString(Charsets.UTF_8), info.toString(Charsets.UTF_8))
        assertFalse("stored as" in info.toString(Charsets.UTF_8).lines().first { "A.txt" in it })
    }
}
