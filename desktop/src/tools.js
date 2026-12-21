// The home grid, in the order of android/…/core/Tools.kt. `since` is the desktop version that
// brings a tool that is not `ready`; null means after the desktop app has caught up with Android.
export const TOOLS = [
  { id: "convert", icon: "tool_convert", ready: true },
  { id: "compress", icon: "tool_compress", ready: true },
  { id: "images", icon: "tool_image", ready: true },
  { id: "images_to_pdf", icon: "tool_pdf", since: "1.3" },
  { id: "merge_pdf", icon: "tool_merge", since: "1.3" },
  { id: "split_pdf", icon: "tool_split", since: "1.3" },
  { id: "pdf_pages", icon: "tool_pdf", since: "1.3" },
  { id: "pdf_to_images", icon: "tool_image", since: "1.3" },
  { id: "zip", icon: "tool_archive", since: "1.4" },
  { id: "extract", icon: "tool_unarchive", since: "1.4" },
  { id: "audio", icon: "tool_audio", since: "1.5" },
  { id: "video", icon: "tool_video", since: "1.5" },
  { id: "protect_pdf", icon: "tool_lock", since: "1.7" },
  { id: "unlock_pdf", icon: "tool_unlock", since: "1.7" },
  { id: "metadata", icon: "tool_metadata", since: "1.7" },
  { id: "office_to_pdf", icon: "tool_office", since: null },
];
