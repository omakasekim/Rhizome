package dev.omakasekim.rhizome

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.Charset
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

/** Torrents that other programs make and that used to be refused as having the same file twice. */
class PaddingAndNamesTest {
    private val temp = ArrayList<Path>()
    private val closers = ArrayList<AutoCloseable>()

    private fun dir(): Path = Files.createTempDirectory("rhizome-padding").also { temp.add(it) }

    private fun client() = RhizomeClient(ClientConfig(allowPrivateAddresses = true)).also { closers.add(it) }

    @AfterTest
    fun cleanup() {
        for (c in closers.reversed()) runCatching { c.close() }
        for (t in temp) t.toFile().deleteRecursively()
    }

    private class Entry(val path: List<Any>, val data: ByteArray, val attr: String? = null)

    private fun torrent(entries: List<Entry>, pieceLength: Int = PIECE): ByteArray {
        val all = ByteArrayOutputStream()
        for (entry in entries) all.writeBytes(entry.data)
        val joined = all.toByteArray()
        val hashes = ByteArrayOutputStream()
        for (at in joined.indices step pieceLength) hashes.writeBytes(sha1(joined, at, minOf(pieceLength, joined.size - at)))
        val files = entries.map { entry ->
            buildMap<String, Any> {
                entry.attr?.let { put("attr", it) }
                put("length", entry.data.size)
                put("path", entry.path)
            }
        }
        val info = mapOf("files" to files, "name" to "t", "piece length" to pieceLength, "pieces" to hashes.toByteArray())
        return Bencode.encode(mapOf("info" to info))
    }

    private fun random(size: Int, seed: Long) = ByteArray(size).also { Random(seed).nextBytes(it) }

    private val first = random(PIECE + 100, 1)
    private val second = random(2 * PIECE - 100, 2)
    private val third = random(5_000, 3)

    /** Each file starts at a new piece. Both gaps are of the same size, so both have the same name. */
    private val padded = torrent(
        listOf(
            Entry(listOf("a.bin"), first),
            Entry(listOf(".pad", "${PIECE - 100}"), ByteArray(PIECE - 100), "p"),
            Entry(listOf("b.bin"), second),
            Entry(listOf(".pad", "100"), ByteArray(100), "p"),
            Entry(listOf("sub", "c.bin"), third, "x"),
            Entry(listOf(".pad", "${PIECE - 100}"), ByteArray(PIECE - 100), "p"),
        ),
    )

    private fun runCli(vararg args: String): Pair<Int, String> {
        val out = ByteArrayOutputStream()
        val code = Cli(PrintStream(out, true, Charsets.UTF_8), PrintStream(out, true, Charsets.UTF_8)).run(arrayOf(*args))
        return code to out.toString(Charsets.UTF_8)
    }

    @Test
    fun aTorrentWithPaddingFilesIsSharedAndLeavesNoPaddingOnDisk() = runBlocking {
        val meta = Metainfo.parse(padded)
        assertEquals(listOf(false, true, false, true, false, true), meta.files.map { it.isPadding })
        assertEquals(emptyList(), meta.renamedFiles)

        val source = dir()
        Files.createDirectories(source.resolve("t/sub"))
        Files.write(source.resolve("t/a.bin"), first)
        Files.write(source.resolve("t/b.bin"), second)
        Files.write(source.resolve("t/sub/c.bin"), third)
        val seeder = client()
        val seeding = seeder.add(meta, source)
        withTimeout(20_000) { seeding.awaitComplete() }

        val target = dir()
        val session = client().add(meta, target)
        session.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), seeder.port))
        withTimeout(20_000) { session.awaitComplete() }
        assertContentEquals(first, Files.readAllBytes(target.resolve("t/a.bin")))
        assertContentEquals(second, Files.readAllBytes(target.resolve("t/b.bin")))
        assertContentEquals(third, Files.readAllBytes(target.resolve("t/sub/c.bin")))
        assertFalse(Files.exists(target.resolve("t/.pad")), "padding holds nothing worth a file")

        val file = dir().resolve("padded.torrent")
        Files.write(file, padded)
        val (code, text) = runCli("verify", "$file", "--dir", "$target")
        assertEquals(0, code, text)
        assertFalse(".pad" in text, text)
        val (_, json) = runCli("verify", "$file", "--dir", "$target", "--json")
        assertTrue("\"padding\":true" in json, json)
        // In a copy, since the client still has these files open and Windows does not delete an open file.
        val copy = dir()
        target.toFile().copyRecursively(copy.toFile(), overwrite = true)
        assertEquals(0, runCli("verify", "$file", "--dir", "$copy").first)
        Files.delete(copy.resolve("t/b.bin"))
        assertEquals(1, runCli("verify", "$file", "--dir", "$copy").first)
    }

    @Test
    fun aTorrentOfNothingButPaddingIsRefused() {
        val error = assertFailsWith<InvalidTorrent> {
            Metainfo.parse(torrent(listOf(Entry(listOf(".pad", "10"), ByteArray(10), "p"))))
        }
        assertTrue("padding" in error.message.orEmpty(), error.message)
    }

    /** Old programs wrote names in the encoding of the computer, and none of their bytes need be UTF-8. */
    @Test
    fun namesInAnOldEncodingThatLookAlikeAsTextAreStillDifferentFiles() {
        val korean = Charset.forName("EUC-KR")
        val one = "가.txt".toByteArray(korean)
        val two = "나.txt".toByteArray(korean)
        assertEquals(String(one, Charsets.UTF_8), String(two, Charsets.UTF_8), "the names should look the same as text")
        val contents = listOf(random(10, 4), random(20, 5))
        val meta = Metainfo.parse(torrent(listOf(Entry(listOf(one), contents[0]), Entry(listOf(two), contents[1]))))
        assertEquals(2, meta.files.map { it.diskPath }.toSet().size, "each needs a place of its own")

        val root = dir()
        PieceStore(meta, root).use { it.write(0, contents[0] + contents[1]) }
        for ((file, data) in meta.files.zip(contents)) {
            assertContentEquals(data, Files.readAllBytes(file.diskPath.fold(root) { path, part -> path.resolve(part) }))
        }
    }

    @Test
    fun theSameNameTwiceIsStillRefused() {
        val twice = listOf(Entry(listOf("d", "a"), ByteArray(5)), Entry(listOf("d", "a"), ByteArray(5)))
        assertFailsWith<InvalidTorrent> { Metainfo.parse(torrent(twice)) }
        val fileAndFolder = listOf(Entry(listOf("d"), ByteArray(5)), Entry(listOf("d", "a"), ByteArray(5)))
        assertFailsWith<InvalidTorrent> { Metainfo.parse(torrent(fileAndFolder)) }
    }

    /** Blocks are read at their own place, whichever files of whatever size surround them. */
    @Test
    fun everyBlockComesFromTheRightFiles() {
        val random = Random(6)
        val contents = List(300) { random(listOf(0, 0, 1, 7, 100, 1_000)[random.nextInt(6)], it.toLong()) }
        val entries = contents.mapIndexed { i, data -> Entry(listOf("f$i"), data) }
        val meta = Metainfo.parse(torrent(entries, 512))
        val all = ByteArrayOutputStream().also { out -> contents.forEach(out::writeBytes) }.toByteArray()
        PieceStore(meta, dir()).use { store ->
            for (piece in 0 until meta.pieceCount) {
                store.write(piece, all.copyOfRange(piece * 512, piece * 512 + meta.pieceSize(piece)))
            }
            for (piece in 0 until meta.pieceCount) {
                val begin = random.nextInt(meta.pieceSize(piece))
                val length = 1 + random.nextInt(meta.pieceSize(piece) - begin)
                val from = piece * 512 + begin
                assertContentEquals(all.copyOfRange(from, from + length), store.read(piece, begin, length))
            }
            assertEquals(meta.pieceCount, store.verifyExisting().cardinality())
        }
    }

    private companion object {
        const val PIECE = 16 * 1024
    }
}
