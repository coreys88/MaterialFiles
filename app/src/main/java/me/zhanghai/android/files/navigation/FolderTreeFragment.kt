/*
 * Files+: a folder tree for the side panel, like the navigation pane in Windows Explorer.
 */

package me.zhanghai.android.files.navigation

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.provider.common.isDirectory
import me.zhanghai.android.files.provider.common.isHidden
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.dpToDimension
import me.zhanghai.android.files.util.dpToDimensionPixelSize
import me.zhanghai.android.files.util.getColorByAttr
import me.zhanghai.android.files.util.valueCompat

class FolderTreeFragment : Fragment() {
    lateinit var listener: NavigationFragment.Listener

    private lateinit var recyclerView: NavigationRecyclerView
    private val adapter = TreeAdapter()

    private class Folder(val path: Path, val name: String, val hasSubfolders: Boolean)

    private data class Row(
        val path: Path,
        val name: String,
        val depth: Int,
        val isExpandable: Boolean,
        val isExpanded: Boolean,
        val isCurrent: Boolean
    )

    private val expandedPaths = mutableSetOf<Path>()
    private val childrenCache = mutableMapOf<Path, List<Folder>>()
    private var updateJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        NavigationRecyclerView(requireContext()).apply {
            clipToPadding = false
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            layoutManager = LinearLayoutManager(context)
            itemAnimator = null
            adapter = this@FolderTreeFragment.adapter
            recyclerView = this
        }

    @Deprecated("Deprecated in Java")
    override fun onActivityCreated(savedInstanceState: Bundle?) {
        @Suppress("DEPRECATION")
        super.onActivityCreated(savedInstanceState)

        NavigationRootMapLiveData.observe(viewLifecycleOwner) { onShown() }
        listener.observeCurrentPath(viewLifecycleOwner) { onShown() }
        Settings.FILE_LIST_SHOW_HIDDEN_FILES.observe(viewLifecycleOwner) {
            childrenCache.clear()
            onShown()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)

        if (!hidden) {
            onShown()
        }
    }

    /** Reads the folders again, opens the tree down to the current folder and scrolls to it. */
    fun onShown() {
        if (view == null || isHidden) {
            return
        }
        // Folders on the phone may have changed since; network folders are slow, so keep those.
        childrenCache.keys.removeAll { it.isLinuxPath }
        val currentPath = listener.currentPath
        val root = roots().map { it.first }.filter { currentPath.startsWith(it) }
            .maxByOrNull { it.nameCount }
        if (root != null) {
            var path: Path? = currentPath
            while (path != null && path != root) {
                path = path.parent
                path?.let { expandedPaths.add(it) }
            }
            expandedPaths.add(root)
        }
        update(scrollToCurrent = true)
    }

    private fun roots(): List<Pair<Path, String>> =
        NavigationRootMapLiveData.valueCompat.values
            // "/" can't be listed without root access.
            .filterNot { it.path.isLinuxPath && it.path.parent == null }
            .map { it.path to it.getName(requireContext()) }

    private fun toggle(row: Row) {
        if (!expandedPaths.remove(row.path)) {
            expandedPaths.add(row.path)
        }
        update(scrollToCurrent = false)
    }

    /** Shows what is already known, then loads missing folders level by level. */
    private fun update(scrollToCurrent: Boolean) {
        updateJob?.cancel()
        updateJob = viewLifecycleOwner.lifecycleScope.launch {
            val showHidden = Settings.FILE_LIST_SHOW_HIDDEN_FILES.valueCompat
            while (true) {
                val missingPaths = mutableListOf<Path>()
                val rows = buildRows(missingPaths)
                if (missingPaths.isEmpty() || !scrollToCurrent) {
                    adapter.submitList(rows) {
                        if (scrollToCurrent) {
                            scrollToCurrent()
                        }
                    }
                }
                if (missingPaths.isEmpty()) {
                    break
                }
                for (path in missingPaths) {
                    val children = withContext(Dispatchers.IO) { loadFolders(path, showHidden) }
                    childrenCache[path] = children
                }
            }
        }
    }

    private fun scrollToCurrent() {
        if (view == null) {
            return
        }
        val position = adapter.currentList.indexOfFirst { it.isCurrent }
        if (position != -1) {
            (recyclerView.layoutManager as LinearLayoutManager)
                .scrollToPositionWithOffset(position, recyclerView.height / 3)
        }
    }

    private fun buildRows(missingPaths: MutableList<Path>): List<Row> {
        val currentPath = listener.currentPath
        val rows = mutableListOf<Row>()
        fun add(path: Path, name: String, depth: Int, hasSubfolders: Boolean) {
            val isExpanded = path in expandedPaths
            val children = childrenCache[path]
            val isExpandable = children?.isNotEmpty() ?: hasSubfolders
            rows += Row(
                path, name, depth, isExpandable, isExpanded && isExpandable, path == currentPath
            )
            if (!isExpanded) {
                return
            }
            if (children == null) {
                missingPaths.add(path)
                return
            }
            children.forEach { add(it.path, it.name, depth + 1, it.hasSubfolders) }
        }
        roots().forEach { (path, name) -> add(path, name, 0, true) }
        return rows
    }

    private fun loadFolders(path: Path, showHidden: Boolean): List<Folder> =
        listSubfolders(path, showHidden)
            .map { child ->
                // Looking inside every folder is quick on the phone, but not over a network.
                val hasSubfolders = !child.isLinuxPath || hasSubfolders(child, showHidden)
                Folder(child, child.fileName.toString(), hasSubfolders)
            }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })

    private fun listSubfolders(path: Path, showHidden: Boolean): List<Path> =
        try {
            path.newDirectoryStream().use { stream ->
                stream.filter { isShownFolder(it, showHidden) }
            }
        } catch (e: Exception) {
            // Not allowed or not reachable: the main list shows the reason if it's opened.
            emptyList()
        }

    private fun hasSubfolders(path: Path, showHidden: Boolean): Boolean =
        try {
            path.newDirectoryStream().use { stream ->
                stream.any { isShownFolder(it, showHidden) }
            }
        } catch (e: Exception) {
            false
        }

    private fun isShownFolder(path: Path, showHidden: Boolean): Boolean =
        try {
            (showHidden || !path.isHidden) && path.isDirectory()
        } catch (e: Exception) {
            false
        }

    private class RowHolder(
        val rowLayout: LinearLayout,
        val arrowImage: ImageView,
        val iconImage: ImageView,
        val nameText: TextView
    ) : RecyclerView.ViewHolder(rowLayout)

    private inner class TreeAdapter : ListAdapter<Row, RowHolder>(ROW_CALLBACK) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
            val context = parent.context
            val rowHeight = context.dpToDimensionPixelSize(44)
            val arrowPadding = context.dpToDimensionPixelSize(10)
            val arrowImage = ImageView(context).apply {
                setImageResource(R.drawable.folder_tree_arrow_icon_24dp)
                setPadding(arrowPadding, arrowPadding, arrowPadding, arrowPadding)
                background = createRipple(null)
            }
            val iconImage = ImageView(context).apply {
                setImageResource(R.drawable.directory_icon_white_24dp)
            }
            val nameText = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            val rowLayout = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                val margin = context.dpToDimensionPixelSize(8)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, rowHeight
                ).apply { setMargins(margin, 0, margin, 0) }
                addView(arrowImage, LinearLayout.LayoutParams(rowHeight, rowHeight))
                val iconSize = context.dpToDimensionPixelSize(22)
                addView(iconImage, LinearLayout.LayoutParams(iconSize, iconSize))
                addView(
                    nameText,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = context.dpToDimensionPixelSize(10)
                        marginEnd = context.dpToDimensionPixelSize(12)
                    }
                )
            }
            return RowHolder(rowLayout, arrowImage, iconImage, nameText)
        }

        private fun createRipple(content: GradientDrawable?): RippleDrawable {
            val mask = GradientDrawable().apply {
                setColor(-1)
                cornerRadius = requireContext().dpToDimension(22)
            }
            val rippleColor = requireContext().getColorByAttr(
                androidx.appcompat.R.attr.colorControlHighlight
            )
            return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: RowHolder, position: Int) {
            val row = getItem(position)
            val context = holder.rowLayout.context
            // Very deep folders stop moving right so that their names stay readable.
            val indent = context.dpToDimensionPixelSize(16) * row.depth.coerceAtMost(8)
            holder.rowLayout.setPaddingRelative(indent, 0, 0, 0)
            holder.arrowImage.apply {
                visibility = if (row.isExpandable) View.VISIBLE else View.INVISIBLE
                rotation = if (row.isExpanded) 90f else 0f
                contentDescription = getString(
                    if (row.isExpanded) R.string.folder_tree_collapse
                    else R.string.folder_tree_expand, row.name
                )
                setOnClickListener { toggle(row) }
            }
            val accentColor = context.getColorByAttr(androidx.appcompat.R.attr.colorPrimary)
            val textColor = context.getColorByAttr(
                com.google.android.material.R.attr.colorOnSurface
            )
            val iconColor = context.getColorByAttr(
                androidx.appcompat.R.attr.colorControlNormal
            )
            holder.arrowImage.imageTintList = ColorStateList.valueOf(iconColor)
            holder.iconImage.imageTintList =
                ColorStateList.valueOf(if (row.isCurrent) accentColor else iconColor)
            holder.nameText.apply {
                text = row.name
                setTextColor(if (row.isCurrent) accentColor else textColor)
                typeface = if (row.isCurrent) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            holder.rowLayout.apply {
                isSelected = row.isCurrent
                background = createRipple(
                    if (row.isCurrent) {
                        GradientDrawable().apply {
                            setColor(accentColor and 0x00FFFFFF or 0x2E000000)
                            cornerRadius = context.dpToDimension(22)
                        }
                    } else {
                        null
                    }
                )
                setOnClickListener {
                    if (row.path != listener.currentPath) {
                        listener.navigateTo(row.path)
                    }
                    listener.closeNavigationDrawer()
                }
            }
        }
    }

    companion object {
        private val ROW_CALLBACK = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean =
                oldItem.path == newItem.path

            override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean =
                oldItem == newItem
        }
    }
}
