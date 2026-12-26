package com.storyforge.albumpro

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.storyforge.albumpro.data.PhotoItem
import java.util.concurrent.Executors

class ThumbnailLoader {
    private val cache = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "PhotoThumb").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    fun load(photo: PhotoItem, imageView: ImageView) {
        imageView.tag = photo.id
        val cached = cache.get(photo.id)
        if (cached != null) {
            imageView.setImageBitmap(cached)
            return
        }
        imageView.setImageDrawable(null)
        executor.execute {
            val bmp = runCatching { BitmapFactory.decodeFile(photo.thumbPath) }.getOrNull()
            if (bmp != null) cache.put(photo.id, bmp)
            main.post {
                if (bmp != null && imageView.tag == photo.id) {
                    imageView.setImageBitmap(bmp)
                }
            }
        }
    }
}

class PhotoAdapter(
    private val thumbLoader: ThumbnailLoader,
    private val onDelete: (PhotoItem) -> Unit
) : RecyclerView.Adapter<PhotoAdapter.PhotoViewHolder>() {

    private val items = ArrayList<PhotoItem>()

    fun submit(newItems: List<PhotoItem>) {
        items.clear()
        items.addAll(newItems)
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PhotoViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_photo, parent, false)
        return PhotoViewHolder(view)
    }

    override fun onBindViewHolder(holder: PhotoViewHolder, position: Int) {
        holder.bind(items[position])
    }

    inner class PhotoViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val thumb: ImageView = itemView.findViewById(R.id.ivThumb)
        private val delete: TextView = itemView.findViewById(R.id.btnDelete)
        private var boundPhoto: PhotoItem? = null

        init {
            delete.setOnClickListener { boundPhoto?.let(onDelete) }
        }

        fun bind(photo: PhotoItem) {
            boundPhoto = photo
            thumbLoader.load(photo, thumb)
        }
    }
}
