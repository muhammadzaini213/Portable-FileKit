// The home grid, in the order of android/…/core/Tools.kt. `hint` says which files to pick for a
// tool; one without it is not on desktop yet. `since` is the version that brings it; null means
// after the desktop app has caught up with Android.
export const TOOLS = [
  { id: "convert", icon: "tool_convert", hint: "images_pick" },
  { id: "compress", icon: "tool_compress", hint: "files_pick" },
  { id: "images", icon: "tool_image", hint: "images_pick" },
  { id: "images_to_pdf", icon: "tool_pdf", hint: "images_pick" },
  { id: "merge_pdf", icon: "tool_merge", hint: "pdfs_pick" },
  { id: "split_pdf", icon: "tool_split", hint: "pdf_pick" },
  { id: "pdf_pages", icon: "tool_pdf", hint: "pdf_pick" },
  { id: "pdf_to_images", icon: "tool_image", hint: "pdf_pick" },
  { id: "zip", icon: "tool_archive", hint: "items_pick" },
  { id: "extract", icon: "tool_unarchive", hint: "archives_pick" },
  { id: "audio", icon: "tool_audio", hint: "audio_pick" },
  { id: "video", icon: "tool_video", hint: "video_pick" },
  { id: "protect_pdf", icon: "tool_lock", since: "1.7" },
  { id: "unlock_pdf", icon: "tool_unlock", since: "1.7" },
  { id: "metadata", icon: "tool_metadata", since: "1.7" },
  { id: "office_to_pdf", icon: "tool_office", since: null },
];
