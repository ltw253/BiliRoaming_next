@file:Suppress("DEPRECATION")

package me.iacn.biliroaming

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.ListView
import android.widget.TextView
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.inflateLayout
import me.iacn.biliroaming.utils.toJSONObject
import java.io.File

class VideoExportDialog(activity: Activity, fragment: SettingDialog.PrefsFragment) : AlertDialog.Builder(activity) {
    private val view = ListView(activity)
    private val selectedVideos = mutableSetOf<File>()

    init {
        val allVideos = mutableListOf<VideoEntry>()
        activity.getExternalFilesDir(null)?.parentFile?.resolve("download")?.listFiles()?.forEach { video ->
            video.listFiles()?.forEach pages@{ page ->
                if (!page.isDirectory || !File(page, "entry.json").isFile) return@pages
                try {
                    val jsonObj = File(page, "entry.json").readText().toJSONObject()
                    val pageData = jsonObj.optJSONObject("page_data")?.let {
                        VideoEntry.PageData(
                            it.optString("part")
                        )
                    }
                    val ep = jsonObj.optJSONObject("ep")?.let {
                        VideoEntry.Ep(
                            it.optLong("av_id"),
                            it.optString("bvid"),
                            it.optString("index"),
                            it.optString("index_title")
                        )
                    }
                    val videoEntry = VideoEntry(
                        jsonObj.optString("title"),
                        jsonObj.optLong("avid"),
                        jsonObj.optString("bvid"),
                        pageData, ep
                    )
                    videoEntry.path = page
                    allVideos.add(videoEntry)
                } catch (e: Exception) {
                    Log.d("跳过无法读取的缓存条目：${e.javaClass.simpleName}")
                }
            }
        }
        view.adapter = VideoExportAdapter(activity, allVideos, selectedVideos)
        view.setPadding(50, 20, 50, 20)

        setNegativeButton("取消", null)

        if (allVideos.isEmpty()) {
            setMessage("未找到缓存视频，请先在客户端缓存视频。")
        } else {
            setView(view)
            fun choose(mp4: Boolean) {
                if (selectedVideos.isEmpty()) {
                    Log.toast("请先选择视频", true)
                    return
                }
                fragment.exportAsMp4 = mp4
                fragment.pendingVideos = selectedVideos.toSet()
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                try {
                    fragment.startActivityForResult(
                        intent,
                        SettingDialog.VIDEO_EXPORT
                    )
                } catch (ex: ActivityNotFoundException) {
                    fragment.pendingVideos = emptySet()
                    Log.toast("请安装文件管理器", true)
                }
            }
            setNeutralButton("备份原文件") { _, _ -> choose(false) }
            setPositiveButton("导出 MP4") { _, _ -> choose(true) }
        }
    }

    class VideoEntry(
        val title: String,
        val avid: Long,
        val bvid: String,
        val pageData: PageData?,
        val ep: Ep?,
        var path: File? = null
    ) {
        class PageData(
            val part: String
        )

        class Ep(
            val avid: Long,
            val bvid: String,
            val index: String,
            val indexTitle: String
        )

        val aBvid
            get() = ep?.bvid ?: bvid
        val aid get() = ep?.avid ?: avid
        val pageTitle get() = pageData?.part ?: ep?.let { "${it.index} ${it.indexTitle}" }
    }

    class VideoExportAdapter(
        context: Context,
        private val allVideos: List<VideoEntry>,
        private val selectedVideos: MutableSet<File>
    ) : ArrayAdapter<VideoEntry>(context, 0) {
        @SuppressLint("SetTextI18n")
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            return (convertView ?: context.inflateLayout(R.layout.video_choose)).apply {
                allVideos[position].let {
                    findViewById<TextView>(R.id.tv_title).text = it.title
                    findViewById<TextView>(R.id.tv_pageTitle).text = it.pageTitle
                    findViewById<TextView>(R.id.tv_aid).text = "av${it.aid}"
                    findViewById<TextView>(R.id.tv_bvid).text = it.aBvid
                    val check = findViewById<CheckBox>(R.id.cb)
                    check.setOnCheckedChangeListener(null)
                    check.isChecked = it.path in selectedVideos
                    setOnClickListener { check.toggle() }
                    check.setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked)
                            it.path?.let { it1 -> selectedVideos.add(it1) }
                        else
                            selectedVideos.remove(it.path)
                    }
                }
            }
        }

        override fun getCount() = allVideos.size
        override fun getItem(position: Int) = allVideos[position]
    }
}
