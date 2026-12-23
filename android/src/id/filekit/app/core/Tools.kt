package id.filekit.app.core

import id.filekit.app.R

/**
 * One entry in the home grid. [since] is the milestone that ships it (spec/ROADMAP.md);
 * a tool is usable once [available] is true. Until then the tile says when it arrives.
 */
data class Tool(
    val id: String,
    val name: Int,
    val icon: Int,
    val since: String,
    val available: Boolean = false,
)

object Tools {
    /** "after-1.0" marks tools planned after v1.0 (Office plugin). */
    const val AFTER_V1 = "after-1.0"

    val all: List<Tool> = listOf(
        Tool("convert", R.string.tool_convert, R.drawable.ic_tool_convert, "0.3", available = true),
        Tool("compress", R.string.tool_compress, R.drawable.ic_tool_compress, "0.3", available = true),
        Tool("images", R.string.tool_images, R.drawable.ic_tool_image, "0.3", available = true),
        Tool("images_to_pdf", R.string.tool_images_to_pdf, R.drawable.ic_tool_pdf, "0.4", available = true),
        Tool("merge_pdf", R.string.tool_merge_pdf, R.drawable.ic_tool_merge, "0.4", available = true),
        Tool("split_pdf", R.string.tool_split_pdf, R.drawable.ic_tool_split, "0.4", available = true),
        Tool("pdf_pages", R.string.tool_pdf_pages, R.drawable.ic_tool_pdf, "0.4", available = true),
        Tool("pdf_to_images", R.string.tool_pdf_to_images, R.drawable.ic_tool_image, "0.4", available = true),
        Tool("zip", R.string.tool_zip, R.drawable.ic_tool_archive, "0.5", available = true),
        Tool("extract", R.string.tool_extract, R.drawable.ic_tool_unarchive, "0.5", available = true),
        Tool("audio", R.string.tool_audio, R.drawable.ic_tool_audio, "0.6", available = true),
        Tool("video", R.string.tool_video, R.drawable.ic_tool_video, "0.6", available = true),
        Tool("frames", R.string.tool_frames, R.drawable.ic_tool_frames, "1.17", available = true),
        Tool("slideshow", R.string.tool_slideshow, R.drawable.ic_tool_slideshow, "1.17", available = true),
        Tool("protect_pdf", R.string.tool_protect_pdf, R.drawable.ic_tool_lock, "0.8", available = true),
        Tool("unlock_pdf", R.string.tool_unlock_pdf, R.drawable.ic_tool_unlock, "0.8", available = true),
        Tool("number_pdf", R.string.tool_number_pdf, R.drawable.ic_tool_number, "1.13", available = true),
        Tool("watermark_pdf", R.string.tool_watermark_pdf, R.drawable.ic_tool_watermark, "1.13", available = true),
        Tool("redact_pdf", R.string.tool_redact_pdf, R.drawable.ic_tool_redact, "1.19", available = true),
        Tool("sign_pdf", R.string.tool_sign_pdf, R.drawable.ic_tool_sign, "1.19", available = true),
        Tool("metadata", R.string.tool_metadata, R.drawable.ic_tool_metadata, "0.8", available = true),
        Tool("ocr", R.string.tool_ocr, R.drawable.ic_tool_ocr, "1.14", available = true),
        Tool("scan", R.string.tool_scan, R.drawable.ic_tool_scan, "1.16", available = true),
        Tool("scan_code", R.string.tool_scan_code, R.drawable.ic_tool_qr, "1.18", available = true),
        Tool("create_code", R.string.tool_create_code, R.drawable.ic_tool_qr, "1.18", available = true),
        Tool("transfer", R.string.tool_transfer, R.drawable.ic_tool_transfer, "1.23", available = true),
        Tool("books", R.string.tool_books, R.drawable.ic_tool_book, "1.25", available = true),
        Tool("office_to_pdf", R.string.tool_office_to_pdf, R.drawable.ic_tool_office, AFTER_V1),
    )
}
