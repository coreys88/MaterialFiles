/*
 * Files+: how big thumbnails are in the file list.
 */

package me.zhanghai.android.files.filelist

import androidx.annotation.StringRes
import me.zhanghai.android.files.R

/**
 * @param listSizeDp Width and height of a thumbnail in list view.
 * @param gridColumnWidthDp Narrowest column in grid view; a wider one means fewer columns.
 * @param gridMinColumns Fewest columns in grid view.
 * @param gridAspectRatio Width divided by height of a thumbnail in grid view.
 */
enum class ThumbnailSize(
    @StringRes val titleRes: Int,
    val listSizeDp: Int,
    val gridColumnWidthDp: Int,
    val gridMinColumns: Int,
    val gridAspectRatio: Float
) {
    // The same as in Material Files.
    SMALL(R.string.thumbnail_size_small, 40, 180, 2, 1.78f),
    MEDIUM(R.string.thumbnail_size_medium, 64, 180, 2, 1f),
    LARGE(R.string.thumbnail_size_large, 96, 360, 1, 1.78f),
    EXTRA_LARGE(R.string.thumbnail_size_extra_large, 136, 360, 1, 1f)
}
