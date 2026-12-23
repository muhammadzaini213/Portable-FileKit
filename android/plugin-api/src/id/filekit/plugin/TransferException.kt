package id.filekit.plugin

import java.io.IOException

/** Why a transfer between two devices ended (spec/TRANSFER.md#errors). FileKit turns [code] into words. */
class TransferException(val code: String, detail: String? = null) : IOException(detail ?: code)
