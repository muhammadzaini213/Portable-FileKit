package id.filekit.plugin

/**
 * The contract between FileKit and its plugins (spec/PLUGINS.md). Compiled into the core app
 * and into every plugin APK, so both sides agree on names and message codes.
 *
 * A plugin is an APK without a launcher and without permissions (only Transfer has two, for the network). It exports one service for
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

    /**
     * The Transfer plugin (spec/TRANSFER.md): LINK (job, sends, text, from, to) asks for an encrypted
     * connection to another device. Without a text the plugin waits for one and answers CODE (text)
     * first; with a text it calls the device that shows that code. LINKED: from now on the plugin
     * carries bytes between the two pipes and the other device, and answers DONE when both ends
     * are closed. It never sees a file.
     */
    const val MSG_LINK = 8
    const val MSG_CODE = 9
    const val MSG_LINKED = 10

    /** Boolean: this device sends files. */
    const val KEY_SENDS = "sends"
    /** The code another device reads. */
    const val KEY_TEXT = "text"
    /** Pipe ends as ParcelFileDescriptor: what to send, and where to put what comes. */
    const val KEY_FROM = "from"
    const val KEY_TO = "to"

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

    /**
     * The Viewer plugin's screen (spec/VIEWER.md), started by its class name. The files are the
     * content:// URIs of the intent's ClipData, with a read grant.
     */
    const val VIEWER_ACTIVITY = "id.filekit.app.plugin.viewer.ViewerActivity"
    /** String array, one for each file: "image", "audio" or "video". */
    const val EXTRA_KINDS = "id.filekit.viewer.kinds"
    /** Int: the file to begin with. */
    const val EXTRA_INDEX = "id.filekit.viewer.index"
    /** FileKit's own settings, so that the plugin looks the same: a language tag, "light" or "dark"; absent: the phone's. */
    const val EXTRA_LANGUAGE = "id.filekit.viewer.language"
    const val EXTRA_THEME = "id.filekit.viewer.theme"

    /**
     * The Viewer plugin's screen for an EPUB, given as the intent's data with a read grant. Language
     * and theme as above. The plugin keeps nothing about the book: it begins at [EXTRA_SPOT] and tells
     * every turn of a page to [EXTRA_PLACE] with ContentResolver.update.
     */
    const val BOOK_ACTIVITY = "id.filekit.app.plugin.viewer.BookActivity"
    /** Int: the place in the book, counted in letters by the plugin; it does not depend on the screen. */
    const val EXTRA_SPOT = "id.filekit.viewer.spot"
    /** Int array: the bookmarks, each a place like [EXTRA_SPOT]. Absent: this FileKit cannot keep any. */
    const val EXTRA_MARKS = "id.filekit.viewer.marks"
    /** Uri: takes the values below, for this one book, with a write grant. */
    const val EXTRA_PLACE = "id.filekit.viewer.place"
    /** Ints: the page, from 0, and how many there are on this screen; and the place as in [EXTRA_SPOT]. */
    const val PLACE_PAGE = "page"
    const val PLACE_PAGES = "pages"
    const val PLACE_SPOT = "spot"
    /** By themselves: a place as an int, and a boolean, whether it has a bookmark from now on. */
    const val PLACE_MARK = "mark"
    const val PLACE_MARKED = "marked"
    /** Bytes: a small JPEG of the cover, by itself. */
    const val PLACE_COVER = "cover"

    /** Error codes a plugin may send; FileKit shows each in plain words. */
    const val ERROR_UNSUPPORTED = "unsupported"
    const val ERROR_UNREADABLE = "unreadable"
    const val ERROR_FAILED = "failed"
    const val ERROR_CANCELLED = "cancelled"
    const val ERROR_BUSY = "busy"

    fun edge(from: String, to: String) = "$from>$to"
}
