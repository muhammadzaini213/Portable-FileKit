// Which files a tool can use. A selection may hold any mix: a tool takes the files that fit it,
// and its dialog says how many are skipped, and why.
import { t } from "./i18n.js";

const named = (pattern) => (file) => !file.is_dir && pattern.test(file.name);

export const isImage = named(/\.(jpe?g|png|webp|gif|bmp|tiff?|ico|svg|heic|heif|avif)$/i);
export const isCompressibleImage = named(/\.(jpe?g|png|webp)$/i);
export const isPdf = named(/\.pdf$/i);
export const isAudio = named(/\.(m4a|aac|mp3|ogg|oga|opus|flac|wav|amr|wma|aiff?)$/i);
export const isVideo = named(/\.(mp4|m4v|mkv|mov|webm|3gp|avi|flv)$/i);
export const isOffice = named(/\.(docx?|odt|rtf|xlsx?|ods|csv|pptx?|odp)$/i);
export const isCompressible = (file) => [isCompressibleImage, isPdf, isAudio, isVideo].some((is) => is(file));

/**
 * The files of a selection that fit a tool, and a note about the others. Nothing fits as long as
 * there is a folder in it; "Tools for files inside" is for those.
 */
export function fitting(files, fits, kind) {
  const mine = files.some((f) => f.is_dir) ? [] : files.filter(fits);
  const skipped = files.length - mine.length;
  return [mine, skipped > 0 && t(`skipped_${kind}`, skipped)];
}
