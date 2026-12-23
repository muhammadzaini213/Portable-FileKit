package id.filekit.app.plugin.transfer

import id.filekit.app.core.transfer.Inbox
import id.filekit.app.core.transfer.Item
import id.filekit.app.core.transfer.Offer
import id.filekit.app.core.transfer.Outbox
import id.filekit.app.core.transfer.Wire
import id.filekit.plugin.TransferException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/*
 * The Transfer plugin's protocol on this computer: with itself, and through "peer" with the desktop
 * side (desktop/wlan/examples/peer.rs).
 */

private var bad = 0
private fun check(name: String, body: () -> Unit) {
    try { body(); println("pass $name") } catch (e: Throwable) { bad++; println("FAIL $name: $e"); e.printStackTrace(System.out) }
}
private fun same(got: Any?, want: Any?) { if (got != want) throw AssertionError("got $got, want $want") }
private fun problem(body: () -> Unit): String = try { body(); "none" } catch (e: TransferException) { e.code }

private val here: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
private val anyone = { _: InetAddress -> true }
private val pool = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
private fun <T> later(body: () -> T): Future<T> = pool.submit(Callable { body() })
private fun <T> Future<T>.soon(): T = try { get(30, TimeUnit.SECONDS) } catch (e: java.util.concurrent.ExecutionException) { throw e.cause!! }

private class Files(device: String, val contents: List<ByteArray>) : Outbox {
    override var offer = Offer(device, contents.mapIndexed { i, c -> Item("folder/$i", c.size.toLong()) })
    override fun open(index: Int): InputStream? = ByteArrayInputStream(contents[index])
    override fun moved(bytes: Long) = Unit
}

private class Memory(val yes: Boolean = true) : Inbox {
    val got = mutableListOf<ByteArrayOutputStream>()
    val whole = mutableListOf<Boolean>()
    override fun accept(offer: Offer) = yes
    override fun create(index: Int): OutputStream = ByteArrayOutputStream().also { got += it }
    override fun finish(index: Int, whole: Boolean) { this.whole += whole }
    override fun moved(bytes: Long) = Unit
}

private fun codes() = check("codes: typed, copied, damaged") {
    val code = Code(true, listOf(byteArrayOf(192.toByte(), 168.toByte(), 1, 7), byteArrayOf(10, 0, 0, 2)), 40123,
        "0123456789ab".toByteArray(), byteArrayOf(1, 2, 3, -6, -5, -4))
    val text = code.toString()
    same(Code.parse(text)?.toString(), text)
    same(Code.parse(" " + text.removePrefix(Code.PREFIX).lowercase().chunked(4).joinToString("-"))?.toString(), text)
    same(Code.parse(text)!!.hosts().map { it.hostAddress }, listOf("192.168.1.7", "10.0.0.2"))
    for (no in listOf("", "FILEKIT:", "https://example.com", text.dropLast(2), text + "00", "é", "7".repeat(5000))) same(Code.parse(no), null)
}

private fun talks() {
    check("files arrive whole, a changed one is left out, the port closes") {
        val host = Host(listOf(here), true, anyone)
        val code = Code.parse(host.code.toString())!!
        val contents = listOf(ByteArray(0), "small".toByteArray(), ByteArray(3_000_000) { (it * 7 shr 3).toByte() })
        val from = Files("phone", contents)
        from.offer = Offer("phone", from.offer.items.mapIndexed { i, item -> if (i == 1) Item(item.path, 9) else item })
        val sent = later { host.await().use { Wire.send(it.input, it.output, from) } }
        val into = Memory()
        same(Guest.connect(code, anyone).use { Wire.receive(it.input, it.output, into) }, 2)
        same(sent.soon(), 2)
        same(into.whole, listOf(true, false, true))
        same(into.got[2].toByteArray().contentEquals(contents[2]), true)
        same(problem { Guest.connect(code, anyone) }, "not_reached")
    }
    check("the receiver may refuse") {
        val host = Host(listOf(here), true, anyone)
        val sent = later { problem { host.await().use { Wire.send(it.input, it.output, Files("x", listOf(ByteArray(1)))) } } }
        same(problem { Guest.connect(host.code, anyone).use { Wire.receive(it.input, it.output, Memory(yes = false)) } }, "refused_here")
        same(sent.soon(), "refused")
    }
    check("three wrong codes end it") {
        val host = Host(listOf(here), true, anyone)
        val waiting = later { problem { host.await() } }
        val c = host.code
        val wrong = Code(c.hostSends, c.addresses, c.port, c.fingerprint, c.secret.copyOf().also { it[5] = (it[5].toInt() xor 1).toByte() })
        repeat(3) { same(problem { Guest.connect(wrong, anyone) }, "code_refused") }
        same(waiting.soon(), "too_many_wrong")
        same(problem { Guest.connect(c, anyone) }, "not_reached")
    }
    check("a device in the middle is noticed") {
        val real = Host(listOf(here), true, anyone)
        val middle = Host(listOf(here), true, anyone)
        val c = real.code
        same(problem { Guest.connect(Code(true, c.addresses, middle.code.port, c.fingerprint, c.secret), anyone) }, "wrong_device")
        real.close(); middle.close()
    }
    check("strangers do not keep the door shut") {
        val host = Host(listOf(here), true, anyone)
        val waiting = later { host.await() }
        val silent = List(3) { Socket(here, host.code.port) }
        Socket(here, host.code.port).getOutputStream().write("GET / HTTP/1.1\r\n\r\n".toByteArray())
        Thread.sleep(500)
        Guest.connect(host.code, anyone).close()
        waiting.soon().close()
        silent.forEach { it.close() }
    }
    check("cancel, nobody, no network") {
        val host = Host(listOf(here), true, anyone)
        val waiting = later { problem { host.await() } }
        host.close()
        same(waiting.soon(), "cancelled")
        same(problem { Host(listOf(here), true, anyone).await(100) }, "nobody_came")
        same(problem { Host(emptyList(), true, anyone) }, "no_network")
    }
}

/** As on a phone: FileKit talks to the plugin through two pipes, and only the plugin has the connection. */
private fun relays() {
    class End(link: Link) {
        private val out = java.io.PipedOutputStream()
        val output = DataOutputStream(out)
        private val from = java.io.PipedInputStream(out, 64 * 1024)
        private val to = java.io.PipedOutputStream()
        val input = DataInputStream(java.io.PipedInputStream(to, 64 * 1024))
        val done = later { Relay(link, from, to).run() }
        fun close() { output.close(); input.close(); done.soon() }
    }
    check("through the plugin's relay: files arrive, the count comes back, both ends close") {
        val host = Host(listOf(here), false, anyone)
        val waiting = later { host.await() }
        val a = End(Guest.connect(host.code, anyone))
        val b = End(waiting.soon())
        val from = Files("phone", listOf("one".toByteArray(), ByteArray(2_000_000) { it.toByte() }))
        val into = Memory()
        val got = later { Wire.receive(b.input, b.output, into).also { b.close() } }
        same(Wire.send(a.input, a.output, from), 2)
        a.close()
        same(got.soon(), 2)
        same(into.got[1].toByteArray().contentEquals(from.contents[1]), true)
    }
    check("the relay ends when the connection is cut") {
        val host = Host(listOf(here), false, anyone)
        val waiting = later { host.await() }
        val link = Guest.connect(host.code, anyone)
        val b = End(waiting.soon())
        val reading = later { b.input.read() }
        link.abort()
        same(runCatching { reading.soon() }.getOrDefault(-1), -1)
        b.close()
    }
}

private fun network() = check("only the local network") {
    for ((address, local) in listOf("192.168.1.5" to true, "10.1.2.3" to true, "172.20.0.1" to true, "169.254.3.3" to true,
        "127.0.0.1" to false, "8.8.8.8" to false, "172.32.0.1" to false, "100.64.0.1" to false)) {
        same(address to Lan.isLocal(InetAddress.getByName(address)), address to local)
    }
    for (name in listOf("rmnet_data0", "ccmni1", "tun0", "lo", "docker0")) same(Lan.usable(name), false)
    for (name in listOf("wlan0", "ap0", "swlan0", "eth0", "usb0", "softap0")) same(Lan.usable(name), true)
    val far = Code(true, listOf(byteArrayOf(8, 8, 8, 8)), 443, ByteArray(12), ByteArray(6))
    same(problem { Guest.connect(far) }, "not_local")
}

private fun lies() = check("only what was agreed to is written") {
    fun offer(count: Int, vararg items: Pair<ByteArray, Long>) = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).run {
            writeShort(1); write('x'.code); writeInt(count)
            for ((path, size) in items) { writeShort(path.size); write(path); writeLong(size) }
        }
    }.toByteArray()
    fun read(bytes: ByteArray) = try { Wire.readOffer(DataInputStream(ByteArrayInputStream(bytes))); "fine" } catch (e: IOException) { "refused" }
    val a = "a".toByteArray()
    same(read(offer(1, a to 5L)), "fine")
    for (no in listOf(offer(0), offer(-1, a to 5L), offer(1, a to -1L), offer(2, a to Long.MAX_VALUE, a to 1L),
        offer(1, byteArrayOf(-1, -2) to 5L), offer(1, ByteArray(1025) { 97 } to 5L), offer(2, a to 5L))) same(read(no), "refused")

    val start = offer(1, a to 3L)
    fun run(vararg rest: ByteArray): Triple<String, List<Boolean>, String> {
        val into = Memory()
        val said = try {
            Wire.receive(DataInputStream(ByteArrayInputStream(rest.fold(start) { all, r -> all + r })), DataOutputStream(ByteArrayOutputStream()), into).toString()
        } catch (e: TransferException) { e.code } catch (e: IOException) { "broken" }
        return Triple(said, into.whole, into.got[0].toString())
    }
    val zero = ByteArray(4)
    same(run(byteArrayOf(0, 0, 0, 3), "abc".toByteArray(), zero, Code.sha256("abc".toByteArray())), Triple("1", listOf(true), "abc"))
    same(run(byteArrayOf(0, 0, 0, 3), "abd".toByteArray(), zero, Code.sha256("abc".toByteArray())), Triple("0", listOf(false), "abd"))
    same(run(byteArrayOf(0, 0, 0, 2), "ab".toByteArray(), zero, Code.sha256("ab".toByteArray())), Triple("0", listOf(false), "ab"))
    same(run(byteArrayOf(0, 0, 0, 2), "ab".toByteArray(), byteArrayOf(-1, -1, -1, -1)), Triple("0", listOf(false), "ab"))
    same(run(byteArrayOf(0, 0, 0, 4), "abcd".toByteArray()), Triple("protocol", listOf(false), ""))
    same(run(byteArrayOf(0, 0, 0, 3), a), Triple("broken", listOf(false), ""))
}

private class Folder(val dir: File) : Outbox, Inbox {
    override var offer = Offer("Kotlin", dir.listFiles().orEmpty().map { Item(it.name, it.length()) })
    override fun open(index: Int): InputStream? = File(dir, offer.items[index].path).inputStream()
    override fun accept(offer: Offer): Boolean { this.offer = offer; return true }
    override fun create(index: Int): OutputStream = File(dir, offer.items[index].path).outputStream()
    override fun finish(index: Int, whole: Boolean) = check(whole)
    override fun moved(bytes: Long) = Unit
}

/** Both ways and both roles with the desktop side. */
private fun withDesktop(peer: String) {
    val work = File(System.getProperty("java.io.tmpdir"), "filekit-transfer-${System.nanoTime()}")
    val files = File(work, "from").apply { mkdirs() }
    File(files, "empty").createNewFile()
    File(files, "hai dunia é.txt").writeText("halo")
    File(files, "big.bin").writeBytes(ByteArray(20_000_000) { (it * 31 shr 5).toByte() })
    fun arrived(dir: File) {
        same(dir.list()!!.sorted(), files.list()!!.sorted())
        for (f in files.listFiles()!!) same(f.name to File(dir, f.name).readBytes().contentEquals(f.readBytes()), f.name to true)
    }
    fun run(vararg args: String) = ProcessBuilder(peer, *args).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    for (tls in listOf("TLSv1.3", "TLSv1.2")) {
        for (phoneHosts in listOf(true, false)) for (phoneSends in listOf(true, false)) {
            check("$tls, the phone ${if (phoneHosts) "shows the code" else "reads the code"} and ${if (phoneSends) "sends" else "receives"}") {
                System.setProperty("filekit.tls", tls)
                val into = File(work, "$tls-$phoneHosts-$phoneSends").apply { mkdirs() }
                val mine = Folder(if (phoneSends) files else into)
                val theirs = (if (phoneSends) into else files).path
                val process: Process
                val link: Link
                if (phoneHosts) {
                    val host = Host(listOf(here), phoneSends, anyone)
                    process = run("guest", theirs, host.code.toString())
                    link = host.await(20_000)
                } else {
                    process = run(if (phoneSends) "host-receive" else "host-send", theirs)
                    val code = Code.parse(process.inputStream.bufferedReader().readLine())!!
                    same(code.hostSends, !phoneSends)
                    link = Guest.connect(code, anyone)
                }
                same(link.use { if (phoneSends) Wire.send(it.input, it.output, mine) else Wire.receive(it.input, it.output, mine) }, 3)
                same(process.waitFor(20, TimeUnit.SECONDS), true)
                same(process.exitValue(), 0)
                arrived(into)
            }
        }
    }
    work.deleteRecursively()
}

fun main(args: Array<String>) {
    codes()
    lies()
    network()
    talks()
    relays()
    args.firstOrNull()?.let(::withDesktop)
    println("RESULT bad=$bad")
    exitProcess(if (bad == 0) 0 else 1)
}
