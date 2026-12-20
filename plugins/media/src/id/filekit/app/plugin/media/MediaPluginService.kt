package id.filekit.app.plugin.media

import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import id.filekit.plugin.Protocol
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * The plugin service FileKit binds (spec/PLUGINS.md#calling-a-plugin). One job at a time,
 * run on a worker thread; messages arrive on [thread]. Runs in this APK's own process, so a
 * crash here never takes FileKit down.
 */
class MediaPluginService : Service() {

    private lateinit var thread: HandlerThread
    private lateinit var messenger: Messenger
    private val worker = Executors.newSingleThreadExecutor()
    private val running = AtomicReference<String?>(null)
    private val cancelled = ConcurrentHashMap.newKeySet<String>()

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("filekit-media").apply { start() }
        messenger = Messenger(Handler(thread.looper) { handle(it); true })
        // Copies left by a run that died (crash, low memory): nothing is running yet.
        cacheDir.listFiles().orEmpty().forEach { it.deleteRecursively() }
    }

    override fun onBind(intent: Intent): IBinder = messenger.binder

    override fun onDestroy() {
        running.get()?.let(cancelled::add)
        worker.shutdown()
        thread.quitSafely()
        super.onDestroy()
    }

    private fun handle(msg: Message) {
        val reply = msg.replyTo ?: return
        val data = msg.data
        when (msg.what) {
            Protocol.MSG_DESCRIBE -> send(reply, Protocol.MSG_DESCRIPTION, Bundle().apply {
                putInt(Protocol.KEY_API, Protocol.API)
                putString(Protocol.KEY_VERSION, versionName())
                putStringArray(Protocol.KEY_CONVERTERS, converters().toTypedArray())
            })
            Protocol.MSG_RUN -> {
                val job = data.getString(Protocol.KEY_JOB) ?: return
                if (!running.compareAndSet(null, job)) return error(reply, job, Protocol.ERROR_BUSY, "")
                worker.execute { run(job, data, reply) }
            }
            Protocol.MSG_CANCEL -> data.getString(Protocol.KEY_JOB)?.let(cancelled::add)
        }
    }

    private fun run(job: String, data: Bundle, reply: Messenger) {
        try {
            @Suppress("DEPRECATION")
            val input = data.getParcelable<Uri>(Protocol.KEY_INPUT) ?: throw Unsupported("no input")
            @Suppress("DEPRECATION")
            val output = data.getParcelable<Uri>(Protocol.KEY_OUTPUT) ?: throw Unsupported("no output")
            val target = data.getString(Protocol.KEY_OUTPUT_FORMAT).orEmpty()
            val quality = data.getBundle(Protocol.KEY_OPTIONS)?.getString("quality")?.toIntOrNull() ?: 90
            val isCancelled = { job in cancelled }
            var lastSent = 0L
            val onProgress = { p: Float ->
                val now = System.currentTimeMillis()
                if (now - lastSent > 200) {
                    lastSent = now
                    send(reply, Protocol.MSG_PROGRESS, Bundle().apply {
                        putString(Protocol.KEY_JOB, job)
                        putFloat(Protocol.KEY_PROGRESS, p)
                    })
                }
            }
            // Opus and FLAC from anything Android can decode: its own codecs (checked bit-exact
            // for FLAC). Everything else, and sources Android cannot read (WMA, AIFF…): ffmpeg.
            val native = target in NATIVE_TARGETS && try {
                AudioTranscoder(contentResolver, input, output, target, isCancelled, onProgress).run()
                true
            } catch (e: Unreadable) {
                false
            } catch (e: Unsupported) {
                false
            }
            if (!native) {
                val level = when {
                    quality >= 85 -> 2
                    quality >= 60 -> 1
                    else -> 0
                }
                Ffmpeg(this).convert(input, output, target, level, isCancelled, onProgress)
            }
            send(reply, Protocol.MSG_DONE, Bundle().apply { putString(Protocol.KEY_JOB, job) })
        } catch (e: Cancelled) {
            error(reply, job, Protocol.ERROR_CANCELLED, "")
        } catch (e: Unsupported) {
            error(reply, job, Protocol.ERROR_UNSUPPORTED, e.message.orEmpty())
        } catch (e: Unreadable) {
            error(reply, job, Protocol.ERROR_UNREADABLE, e.message.orEmpty())
        } catch (e: Throwable) {
            error(reply, job, Protocol.ERROR_FAILED, e.message ?: e.javaClass.simpleName)
        } finally {
            cancelled.remove(job)
            running.set(null)
        }
    }

    private fun error(reply: Messenger, job: String, code: String, detail: String) =
        send(reply, Protocol.MSG_ERROR, Bundle().apply {
            putString(Protocol.KEY_JOB, job)
            putString(Protocol.KEY_CODE, code)
            putString(Protocol.KEY_DETAIL, detail)
        })

    private fun send(to: Messenger, what: Int, data: Bundle) {
        runCatching { to.send(Message.obtain(null, what).apply { this.data = data }) }
    }

    /** The edges in res/xml/converters.xml, the same list FileKit reads from the manifest. */
    private fun converters(): List<String> {
        val out = ArrayList<String>()
        resources.getXml(R.xml.converters).use { xml ->
            while (xml.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (xml.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && xml.name == "edge") {
                    out += Protocol.edge(xml.getAttributeValue(null, "from"), xml.getAttributeValue(null, "to"))
                }
            }
        }
        return out
    }

    private fun versionName(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty()

    companion object {
        private val NATIVE_TARGETS = setOf("opus", "flac")
    }
}

class Cancelled : RuntimeException()
class Unsupported(what: String) : RuntimeException(what)
class Unreadable(what: String) : RuntimeException(what)
