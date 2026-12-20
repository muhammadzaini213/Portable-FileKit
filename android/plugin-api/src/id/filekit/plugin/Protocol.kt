package id.filekit.plugin

/**
 * The contract between FileKit and its plugins (spec/PLUGINS.md). Compiled into the core app
 * and into every plugin APK, so both sides agree on names and message codes.
 *
 * A plugin is an APK without a launcher and without permissions. It exports one service for
 * [ACTION], protected by [PERMISSION] (signature level: only apps signed with FileKit's key can
 * bind). FileKit talks to it through a Messenger with Bundle messages:
 *
 * ```
 * FileKit                              plugin
 *   DESCRIBE ──────────────────────────►
 *            ◄────────────────────────── DESCRIPTION (api, version, converters)
 *   RUN (job, input URI, formats,       ►
 *        output URI, options)
 *            ◄────────────────────────── PROGRESS (job, 0..1)   …repeated
 *   CANCEL (job) ──────────────────────►
 *            ◄────────────────────────── DONE (job) | ERROR (job, code, detail)
 * ```
 *
 * Files travel as content:// URIs with temporary read (input) and write (output) grants.
 */
object Protocol {
    /** Bumped when messages or keys change incompatibly; plugins with another value stay locked. */
    const val API = 1

    const val ACTION = "id.filekit.action.PLUGIN"
    const val PERMISSION = "id.filekit.permission.PLUGIN"
    const val PACKAGE_PREFIX = "id.filekit.app.plugin."

    /** Service meta-data: the plugin's API level (int). */
    const val META_API = "id.filekit.plugin.api"
    /** Service meta-data: an XML resource listing `<edge from="…" to="…"/>` converters. */
    const val META_CONVERTERS = "id.filekit.plugin.converters"

    const val MSG_DESCRIBE = 1
    const val MSG_DESCRIPTION = 2
    const val MSG_RUN = 3
    const val MSG_PROGRESS = 4
    const val MSG_CANCEL = 5
    const val MSG_DONE = 6
    const val MSG_ERROR = 7

    const val KEY_API = "api"
    const val KEY_VERSION = "version"
    /** String array of "from>to" edges, e.g. "hub:pcm>opus". */
    const val KEY_CONVERTERS = "converters"
    const val KEY_JOB = "job"
    const val KEY_INPUT = "input"
    const val KEY_INPUT_FORMAT = "input_format"
    const val KEY_OUTPUT = "output"
    const val KEY_OUTPUT_FORMAT = "output_format"
    /** Bundle of string options, e.g. "quality" → "90". */
    const val KEY_OPTIONS = "options"
    const val KEY_PROGRESS = "progress"
    const val KEY_CODE = "code"
    const val KEY_DETAIL = "detail"

    /** Error codes a plugin may send; FileKit shows each in plain words. */
    const val ERROR_UNSUPPORTED = "unsupported"
    const val ERROR_UNREADABLE = "unreadable"
    const val ERROR_FAILED = "failed"
    const val ERROR_CANCELLED = "cancelled"
    const val ERROR_BUSY = "busy"

    fun edge(from: String, to: String) = "$from>$to"
}
