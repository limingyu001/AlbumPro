package com.storyforge.albumpro

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.storyforge.albumpro.data.PhotoItem
import com.storyforge.albumpro.ui.PressScale
import java.util.concurrent.Executors

/**
 * 缩略图加载器：32MB LruCache + 双线程解码，结果回主线程。
 * 新图加载完成（或内存命中首次显示）时 alpha 0 -> 1 淡入约 220ms。
 */
class ThumbnailLoader {
    private val cache = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "PhotoThumb").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    fun load(photo: PhotoItem, imageView: ImageView, fadeIn: Boolean = true) {
        imageView.tag = photo.id
        val cached = cache.get(photo.id)
        if (cached != null) {
            val current = (imageView.drawable as? BitmapDrawable)?.bitmap
            imageView.animate().cancel()
            if (current !== cached) {
                imageView.setImageBitmap(cached)
                if (fadeIn) fadeInFromZero(imageView) else imageView.alpha = 1f
            } else if (imageView.alpha < 1f) {
                if (fadeIn) {
                    imageView.animate().alpha(1f).setDuration(220L)
                        .setInterpolator(DecelerateInterpolator()).start()
                } else {
                    imageView.alpha = 1f
                }
            } else if (!fadeIn) {
                imageView.alpha = 1f
            }
            return
        }
        imageView.animate().cancel()
        imageView.setImageDrawable(null)
        imageView.alpha = 1f
        executor.execute {
            val bmp = runCatching { BitmapFactory.decodeFile(photo.thumbPath) }.getOrNull()
            if (bmp != null) cache.put(photo.id, bmp)
            main.post {
                if (bmp != null && imageView.tag == photo.id) {
                    imageView.animate().cancel()
                    imageView.setImageBitmap(bmp)
                    if (fadeIn) fadeInFromZero(imageView) else imageView.alpha = 1f
                }
            }
        }
    }

    private fun fadeInFromZero(imageView: ImageView) {
        imageView.alpha = 0f
        imageView.animate().alpha(1f).setDuration(220L)
            .setInterpolator(DecelerateInterpolator()).start()
    }
}

/** 默认列表动画；错峰入场期间跳过 add 动画，避免与自定义入场冲突。 */
class PhotoItemAnimator : DefaultItemAnimator() {
    var suppressAddUntil = 0L

    override fun animateAdd(holder: RecyclerView.ViewHolder): Boolean {
        if (SystemClock.uptimeMillis() < suppressAddUntil) return false
        return super.animateAdd(holder)
    }
}

class PhotoAdapter(
    private val thumbLoader: ThumbnailLoader,
    private val itemAnimator: PhotoItemAnimator?,
    private val onDelete: (PhotoItem) -> Unit
) : RecyclerView.Adapter<PhotoAdapter.PhotoViewHolder>() {

    private val items = ArrayList<PhotoItem>()
    private var entranceDeadline = 0L

    init {
        setHasStableIds(true)
    }

    /**
     * 用 DiffUtil 提交新列表。animateEntrance=true 时，新绑定的可见项会错峰入场
     * （translationY 18dp -> 0、alpha 0 -> 1、scale 0.96 -> 1，delay = index * 25ms，约 300ms）。
     */
    fun submit(newItems: List<PhotoItem>, animateEntrance: Boolean = false) {
        val old = ArrayList(items)
        val fresh = ArrayList(newItems)
        val oldSize = old.size
        val sameStructure = oldSize == fresh.size && old.indices.all { old[it].id == fresh[it].id }
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = fresh.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                old[oldItemPosition].id == fresh[newItemPosition].id
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val a = old[oldItemPosition]
                val b = fresh[newItemPosition]
                return a.thumbPath == b.thumbPath && a.width == b.width && a.height == b.height
            }
        }, !sameStructure)
        items.clear()
        items.addAll(fresh)
        if (animateEntrance) {
            val now = SystemClock.uptimeMillis()
            entranceDeadline = now + 1000L
            itemAnimator?.suppressAddUntil = now + 700L
        } else {
            entranceDeadline = 0L
        }
        diff.dispatchUpdatesTo(this)
        if (oldSize > 0 && fresh.isNotEmpty() && !sameStructure) {
            // 结构变化后刷新序号胶囊（仅绑定新位置，不重新加载缩略图）
            notifyItemRangeChanged(0, fresh.size, PAYLOAD_INDEX)
        }
    }

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PhotoViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_photo, parent, false)
        return PhotoViewHolder(view)
    }

    override fun onBindViewHolder(holder: PhotoViewHolder, position: Int) {
        val animate = entranceDeadline > 0L && SystemClock.uptimeMillis() <= entranceDeadline
        holder.bind(items[position], position, animate)
    }

    override fun onBindViewHolder(holder: PhotoViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && holder.fullBound) {
            holder.updateIndex(position)
            return
        }
        onBindViewHolder(holder, position)
    }

    override fun onViewAttachedToWindow(holder: PhotoViewHolder) {
        super.onViewAttachedToWindow(holder)
        holder.playEntranceIfArmed()
    }

    override fun onViewDetachedFromWindow(holder: PhotoViewHolder) {
        super.onViewDetachedFromWindow(holder)
        holder.cancelAnimations()
    }

    override fun onViewRecycled(holder: PhotoViewHolder) {
        super.onViewRecycled(holder)
        holder.resetForRecycle()
    }

    inner class PhotoViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val thumb: ImageView = itemView.findViewById(R.id.ivThumb)
        private val delete: TextView = itemView.findViewById(R.id.btnDelete)
        private val indexChip: TextView = itemView.findViewById(R.id.tvPhotoIndex)
        private val density = itemView.resources.displayMetrics.density
        private val thumbRadius = 16f * density
        private var boundPhoto: PhotoItem? = null
        internal var armed = false
        internal var fullBound = false

        init {
            thumb.setClipToOutline(true)
            thumb.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val w = view.width
                    val h = view.height
                    if (w > 0 && h > 0) {
                        outline.setRoundRect(0, 0, w, h, thumbRadius)
                    }
                }
            }
            PressScale.attach(delete)
            delete.setOnClickListener { boundPhoto?.let(onDelete) }
        }

        fun updateIndex(position: Int) {
            indexChip.text = itemView.context.getString(R.string.photo_index_format, position + 1)
        }

        fun bind(photo: PhotoItem, position: Int, animateEntrance: Boolean) {
            boundPhoto = photo
            fullBound = true
            updateIndex(position)
            itemView.animate().cancel()
            if (animateEntrance) {
                armed = true
                itemView.alpha = 0f
                itemView.translationY = 18f * density
                itemView.scaleX = 0.96f
                itemView.scaleY = 0.96f
            } else {
                armed = false
                applyFinalState()
            }
            thumbLoader.load(photo, thumb, fadeIn = true)
        }

        private fun applyFinalState() {
            itemView.alpha = 1f
            itemView.translationY = 0f
            itemView.scaleX = 1f
            itemView.scaleY = 1f
        }

        fun playEntranceIfArmed() {
            if (!armed) return
            armed = false
            val pos = adapterPosition.coerceAtLeast(0)
            val delay = pos.coerceAtMost(12) * 25L
            itemView.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setStartDelay(delay)
                .setDuration(300L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }

        fun cancelAnimations() {
            armed = false
            itemView.animate().cancel()
            applyFinalState()
            delete.animate().cancel()
            delete.scaleX = 1f
            delete.scaleY = 1f
        }

        fun resetForRecycle() {
            cancelAnimations()
            fullBound = false
            thumb.animate().cancel()
            thumb.alpha = 1f
        }
    }

    companion object {
        private const val PAYLOAD_INDEX = "payload_index"
    }
}
