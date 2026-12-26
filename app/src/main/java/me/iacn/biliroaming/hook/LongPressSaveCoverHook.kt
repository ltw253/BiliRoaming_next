package me.iacn.biliroaming.hook

import android.Manifest
import android.app.AndroidAppHelper
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.widget.ImageView
import me.iacn.biliroaming.utils.*
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class LongPressSaveCoverHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    override fun startHook() {
        if (!sPrefs.getBoolean(PREF_KEY, false)) return
        // Register the click handler before adding a synthetic item to its menu.
        installMenu("frt2", "a", 8, "ert2", "xl90")
        installMenu("com.bilibili.pegasus.card.base.CardClickProcessor", "e", 5,
            "com.bilibili.pegasus.card.base.CardClickProcessor\$d", "on90\$a")
        installMenu("Ns0.v", "b", 6, "Ns0.y")
    }

    private fun installMenu(name: String, method: String, count: Int, vararg callbacks: String) {
        val handler = name.findClassOrNull(mClassLoader) ?: return
        val click = handler.declaredMethods.singleOrNull {
            it.name == method && it.parameterTypes.size == count &&
                it.parameterTypes[1].simpleName == "FeedbackItem" && it.returnType == Void.TYPE
        } ?: return
        click.hookBeforeMethod { param ->
            if (!isSaveCoverV5Item(param.args[1])) return@hookBeforeMethod
            param.result = null
            val data = param.args[2]
            val context = resolveContext(param.args[0], param.args[if (count == 5) 3 else 4])
            saveCoverFromMenuData(context, data)
        }
        callbacks.forEach { it.findClassOrNull(mClassLoader)?.let(::installResponse) }
        Log.d("LongPressSaveCover: installed $name")
    }

    private fun installResponse(callbackClass: Class<*>) {
        val responseClass = "com.bilibili.pegasus.feedbackdialog.model.NegativeFeedbackResponse"
            .findClassOrNull(mClassLoader) ?: return
        val groupClass = "com.bilibili.pegasus.feedbackdialog.model.ThreePointV5"
            .findClassOrNull(mClassLoader) ?: return
        val itemClass = "com.bilibili.pegasus.feedbackdialog.model.ThreePointV5Item"
            .findClassOrNull(mClassLoader) ?: return
        val responseCtor = runCatchingOrNull {
            responseClass.getConstructor(List::class.java)
        } ?: return
        val groupCtor = runCatchingOrNull {
            groupClass.getConstructor(String::class.java, String::class.java, List::class.java)
        } ?: return
        val itemCtor = runCatchingOrNull {
            itemClass.getConstructor(
                Long::class.javaPrimitiveType!!,
                String::class.java,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType!!,
                String::class.java,
                Boolean::class.javaPrimitiveType!!,
                List::class.java,
                String::class.java
            )
        } ?: return

        callbackClass.hookBeforeAllMethods("onDataSuccess") { param ->
            val response = param.args.getOrNull(0) ?: return@hookBeforeAllMethods
            if (!responseClass.isInstance(response)) return@hookBeforeAllMethods
            val oldList = response.callMethodOrNull("getThreePointV5") as? List<*>
                ?: return@hookBeforeAllMethods
            if (oldList.isEmpty()) return@hookBeforeAllMethods
            if (oldList.any { groupHasSaveCoverV5Item(it) }) return@hookBeforeAllMethods

            val item = runCatchingOrNull {
                itemCtor.newInstance(
                    SAVE_COVER_V5_ITEM_ID,
                    null,
                    0,
                    0,
                    null,
                    MENU_TITLE_SAVE_COVER,
                    null,
                    TYPE_SAVE_COVER_V5,
                    null,
                    0,
                    null,
                    false,
                    null,
                    null
                )
            } ?: return@hookBeforeAllMethods
            val group = runCatchingOrNull {
                groupCtor.newInstance(STYLE_LIST_V5, null, arrayListOf(item))
            } ?: return@hookBeforeAllMethods
            val newList = ArrayList<Any?>(oldList.size + 1).apply {
                // 放在最顶上，排在原有菜单项之前。
                add(group)
                oldList.forEach { add(it) }
            }
            val newResponse = runCatchingOrNull {
                responseCtor.newInstance(newList)
            } ?: return@hookBeforeAllMethods
            param.args[0] = newResponse
            Log.d("LongPressSaveCover: injected save-cover entry into V5 feedback menu")
        }
    }
    private fun groupHasSaveCoverV5Item(group: Any?): Boolean {
        val items = group?.callMethodOrNull("getItems") as? List<*> ?: return false
        return items.any { item ->
            (item?.callMethodOrNull("getType") as? String) == TYPE_SAVE_COVER_V5 ||
                    (item?.callMethodOrNull("getTitle") as? String) == MENU_TITLE_SAVE_COVER
        }
    }

    private fun isSaveCoverV5Item(item: Any?): Boolean {
        if (item == null) return false
        val id = item.callMethodOrNull("getId") as? Long ?: return false
        val title = item.callMethodOrNull("getTitle") as? String ?: return false
        return id == SAVE_COVER_V5_ITEM_ID && title == MENU_TITLE_SAVE_COVER
    }

    private fun resolveContext(holder: Any?, fragment: Any?): Context? {
        val fromHolder = (holder?.getObjectFieldOrNull("itemView") as? View)?.context
        if (fromHolder != null) return fromHolder
        val fromFragment = fragment?.callMethodOrNull("getContext") as? Context
        if (fromFragment != null) return fromFragment
        return AndroidAppHelper.currentApplication()
    }

    /** 首页视频 / 首页直播反馈菜单里点击「保存封面」后，从卡片数据取封面与标题保存。 */
    private fun saveCoverFromMenuData(context: Context?, data: Any?) {
        if (context == null) {
            Log.toast(MSG_SAVE_FAILED, force = true)
            return
        }
        saveCoverAsync(
            context,
            (data?.callMethodOrNull("getCover") ?: data?.getObjectFieldOrNull("cover")) as? String,
            null,
            (data?.callMethodOrNull("getTitle") ?: data?.getObjectFieldOrNull("title")) as? String
        )
    }

    // ---------------------------------------------------------------- save helpers

    private fun saveCoverAsync(context: Context, coverUrl: String?, coverView: ImageView?, title: String?) {
        val appContext = context.applicationContext
        val url = normalizeCoverUrl(coverUrl)
        if (url == null) {
            val bitmap = coverView?.let { drawableToBitmap(it) }
            if (bitmap == null) {
                Log.toast("封面保存失败：未找到可保存的封面", force = true)
            } else {
                startSaveTask(appContext, bitmap, title)
            }
            return
        }
        Thread({
            val bitmap = runCatching { downloadBitmap(url) }.getOrNull()
            if (bitmap != null) {
                saveBitmapAndToast(appContext, bitmap, title)
            } else {
                // 下载失败时退回使用 ImageView 里已经加载好的封面
                mainHandler.post { saveFallbackCover(appContext, coverView, title) }
            }
        }, THREAD_NAME).start()
    }

    private fun saveFallbackCover(context: Context, coverView: ImageView?, title: String?) {
        val fallback = coverView?.let { drawableToBitmap(it) }
        if (fallback == null) {
            Log.toast(MSG_SAVE_FAILED, force = true)
        } else {
            startSaveTask(context, fallback, title)
        }
    }

    private fun startSaveTask(context: Context, bitmap: Bitmap, title: String?) {
        Thread({ saveBitmapAndToast(context, bitmap, title) }, THREAD_NAME).start()
    }

    private fun saveBitmapAndToast(context: Context, bitmap: Bitmap, title: String?) {
        val error = runCatching { saveBitmapToGallery(context, bitmap, title) }
            .getOrElse {
                Log.e(it)
                MSG_SAVE_FAILED
            }
        Log.toast(error ?: MSG_SAVE_SUCCESS, force = true)
    }

    private fun normalizeCoverUrl(url: String?): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty() || raw.startsWith("data:", ignoreCase = true)) return null
        return when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http://", ignoreCase = true) -> "https://${raw.substring(7)}"
            else -> raw
        }
    }

    private fun downloadBitmap(url: String): Bitmap? {
        val conn = (URL(url).openConnection() as? HttpURLConnection) ?: return null
        return try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) BiliRoaming")
            conn.setRequestProperty("Referer", "https://www.bilibili.com/")
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { BitmapFactory.decodeStream(it) }
        } finally {
            conn.disconnect()
        }
    }

    private fun drawableToBitmap(imageView: ImageView): Bitmap? {
        val drawable = imageView.drawable ?: return null
        if (drawable is BitmapDrawable) return drawable.bitmap
        val width = drawable.intrinsicWidth
        val height = drawable.intrinsicHeight
        if (width <= 0 || height <= 0) return null
        return runCatching {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val copy = drawable.constantState?.newDrawable()?.mutate() ?: drawable
            copy.setBounds(0, 0, width, height)
            copy.draw(canvas)
            bitmap
        }.onFailure { Log.e(it) }.getOrNull()
    }

    /** 返回 null 表示保存成功，否则返回给用户看的失败原因。 */
    private fun saveBitmapToGallery(context: Context, bitmap: Bitmap, title: String?): String? {
        val fileName = buildFileName(title)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveBitmapScoped(context, bitmap, fileName)
        } else {
            saveBitmapLegacy(context, bitmap, fileName)
        }
    }

    private fun buildFileName(title: String?): String {
        val safe = title.orEmpty()
            .replace(INVALID_FILE_NAME_CHARS, "_")
            .trim()
            .trim('.')
            .take(40)
            .ifBlank { "cover" }
        return "bili_${safe}_${System.currentTimeMillis()}.jpg"
    }

    private fun saveBitmapScoped(context: Context, bitmap: Bitmap, fileName: String): String? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_JPEG)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$ALBUM_NAME")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = runCatching {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: return MSG_SAVE_FAILED
        return try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("openOutputStream returned null")
            out.use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)) {
                    throw IOException("compress failed")
                }
            }
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            null
        } catch (e: Throwable) {
            Log.e(e)
            runCatching { resolver.delete(uri, null, null) }
            MSG_SAVE_FAILED
        }
    }

    @Suppress("DEPRECATION")
    private fun saveBitmapLegacy(context: Context, bitmap: Bitmap, fileName: String): String? {
        if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "封面保存失败：未授予存储权限"
        }
        return try {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                ALBUM_NAME
            )
            if (!dir.exists() && !dir.mkdirs()) return MSG_SAVE_FAILED
            val file = File(dir, fileName)
            FileOutputStream(file).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                    return MSG_SAVE_FAILED
                }
            }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(MIME_JPEG), null)
            null
        } catch (e: Throwable) {
            Log.e(e)
            MSG_SAVE_FAILED
        }
    }

    companion object {
        private const val MENU_TITLE_SAVE_COVER = "保存封面"
        private const val PREF_KEY = "long_press_save_cover"
        private const val THREAD_NAME = "BiliRoaming-SaveCover"
        private const val ALBUM_NAME = "BiliRoaming"
        private const val MIME_JPEG = "image/jpeg"
        private const val MSG_SAVE_FAILED = "封面保存失败"
        private const val MSG_SAVE_SUCCESS = "已保存到相册"
        private val INVALID_FILE_NAME_CHARS = Regex("[\\\\/:*?\"<>|\\r\\n\\t]")
        // 注入到原有长按反馈菜单中的「保存封面」条目
        private const val STYLE_LIST_V5 = "list"
        private const val TYPE_SAVE_COVER_V5 = "save_cover"
        private const val SAVE_COVER_V5_ITEM_ID = 114514200L
    }
}
