package id.filekit.app.plugin.viewer

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import id.filekit.plugin.Protocol

/**
 * Lets FileKit find the plugin (spec/PLUGINS.md#discovery-and-versions). It runs no jobs: looking
 * at files happens in [ViewerActivity].
 */
class ViewerPluginService : Service() {

    private val messenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.what == Protocol.MSG_DESCRIBE) runCatching {
            msg.replyTo?.send(Message.obtain(null, Protocol.MSG_DESCRIPTION).apply {
                data = Bundle().apply {
                    putInt(Protocol.KEY_API, Protocol.API)
                    putString(Protocol.KEY_VERSION, packageManager.getPackageInfo(packageName, 0).versionName)
                    putStringArray(Protocol.KEY_CONVERTERS, emptyArray())
                }
            })
        }
        true
    })

    override fun onBind(intent: Intent): IBinder = messenger.binder
}
