package com.example.simplevideoplayer

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private data class Video(
        val id: Long,
        val uri: Uri,
        val title: String,
        val durationMs: Long,
        val size: Long
    )

    private val adapter by lazy { VideoAdapter() }

    // Mendeteksi video baru/dihapus secara otomatis
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (hasPermission()) loadVideos()
        }
    }

    private val permission: String
        get() = if (Build.VERSION.SDK_INT >= 33)
            Manifest.permission.READ_MEDIA_VIDEO
        else
            Manifest.permission.READ_EXTERNAL_STORAGE

    private fun hasPermission() =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val list = findViewById<ListView>(R.id.list)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            startActivity(
                Intent(this, PlayerActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    data = adapter.getItem(position).uri
                }
            )
        }

        if (!hasPermission()) requestPermissions(arrayOf(permission), 1)
    }

    override fun onResume() {
        super.onResume()
        contentResolver.registerContentObserver(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer
        )
        // Muat ulang setiap kali layar kembali dibuka
        if (hasPermission()) loadVideos()
    }

    override fun onPause() {
        contentResolver.unregisterContentObserver(observer)
        super.onPause()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            findViewById<TextView>(R.id.empty).apply {
                text = "Izin akses video diperlukan untuk menampilkan daftar video"
                visibility = View.VISIBLE
            }
        }
        // Jika izin diberikan, onResume akan memuat daftar video
    }

    override fun onDestroy() {
        adapter.shutdown()
        super.onDestroy()
    }

    private fun loadVideos() {
        val videos = mutableListOf<Video>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE
        )
        contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection, null, null,
            "${MediaStore.Video.Media.DATE_ADDED} DESC"
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val uri = ContentUris.withAppendedId(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id
                )
                videos += Video(
                    id, uri,
                    c.getString(nameCol) ?: "Video",
                    c.getLong(durCol),
                    c.getLong(sizeCol)
                )
            }
        }

        findViewById<TextView>(R.id.count).text = "${videos.size} video"
        findViewById<TextView>(R.id.empty).apply {
            text = "Tidak ada video ditemukan"
            visibility = if (videos.isEmpty()) View.VISIBLE else View.GONE
        }
        adapter.submit(videos)
    }

    private inner class VideoAdapter : BaseAdapter() {

        private var items: List<Video> = emptyList()
        private val executor = Executors.newFixedThreadPool(2)
        private val handler = Handler(Looper.getMainLooper())
        private val cache = object : LruCache<Long, Bitmap>(
            ((Runtime.getRuntime().maxMemory() / 1024) / 16).toInt()
        ) {
            override fun sizeOf(key: Long, value: Bitmap) = value.byteCount / 1024
        }

        private inner class Holder(v: View) {
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val duration: TextView = v.findViewById(R.id.duration)
            val title: TextView = v.findViewById(R.id.title)
            val meta: TextView = v.findViewById(R.id.meta)
        }

        fun submit(newItems: List<Video>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView
                ?: layoutInflater.inflate(R.layout.item_video, parent, false)
                    .also { it.tag = Holder(it) }
            val h = view.tag as Holder
            val item = items[position]

            h.title.text = item.title.substringBeforeLast('.')
            h.meta.text = formatSize(item.size)
            h.duration.text = formatDuration(item.durationMs)
            h.duration.visibility = if (item.durationMs > 0) View.VISIBLE else View.GONE

            h.thumb.tag = item.id
            val cached = cache.get(item.id)
            if (cached != null) {
                h.thumb.setImageBitmap(cached)
            } else {
                h.thumb.setImageDrawable(null)
                executor.execute {
                    val bmp = loadThumb(item) ?: return@execute
                    cache.put(item.id, bmp)
                    handler.post {
                        if (h.thumb.tag == item.id) h.thumb.setImageBitmap(bmp)
                    }
                }
            }
            return view
        }

        @Suppress("DEPRECATION")
        private fun loadThumb(item: Video): Bitmap? = try {
            if (Build.VERSION.SDK_INT >= 29) {
                contentResolver.loadThumbnail(item.uri, Size(320, 180), null)
            } else {
                MediaStore.Video.Thumbnails.getThumbnail(
                    contentResolver, item.id,
                    MediaStore.Video.Thumbnails.MINI_KIND, null
                )
            }
        } catch (e: Exception) {
            null
        }

        fun shutdown() = executor.shutdownNow()
    }

    private fun formatDuration(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024) "%.1f GB".format(mb / 1024) else "%.1f MB".format(mb)
    }
}
