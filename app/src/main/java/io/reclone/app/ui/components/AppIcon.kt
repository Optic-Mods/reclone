package io.reclone.app.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import io.reclone.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Memoised app icons.
 *
 * The old adapter called `PackageManager.getApplicationIcon` for every bind, on the main
 * thread. That is a binder round-trip plus a drawable decode per visible tile, which is exactly
 * what makes a grid stutter while scrolling. Here the lookup happens on [Dispatchers.IO] and
 * the resulting bitmap is cached, so scrolling only ever hits the cache.
 */
object AppIconCache {
    /** 128px covers a 56dp tile at 2x density with room for the details sheet header. */
    private const val ICON_PIXELS = 128

    private val cache = LruCache<String, ImageBitmap>(64)

    fun cached(packageName: String): ImageBitmap? = cache.get(packageName)

    suspend fun load(context: Context, packageName: String): ImageBitmap? {
        cache.get(packageName)?.let { return it }
        return withContext(Dispatchers.IO) {
            cache.get(packageName) ?: runCatching {
                context.packageManager.getApplicationIcon(packageName)
            }.getOrNull()?.let { drawable ->
                toImageBitmap(drawable).also { cache.put(packageName, it) }
            }
        }
    }

    /** Drawables already in memory (the host app picker) are converted without a lookup. */
    fun toImageBitmap(drawable: Drawable): ImageBitmap =
        drawable.toBitmap(ICON_PIXELS, ICON_PIXELS, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/**
 * Icon for a package that may not be installed any more (a cloned app whose host copy was
 * removed), in which case the app's own glyph is used.
 */
@Composable
fun rememberAppIcon(packageName: String): Painter {
    val context = LocalContext.current
    val fallback = painterResource(R.drawable.ic_apps)
    val bitmap by produceState<ImageBitmap?>(
        initialValue = AppIconCache.cached(packageName),
        key1 = packageName
    ) {
        value = AppIconCache.load(context, packageName)
    }
    val loaded = bitmap
    return if (loaded == null) fallback else remember(loaded) { BitmapPainter(loaded) }
}

@Composable
fun rememberDrawableIcon(drawable: Drawable): Painter {
    val bitmap = remember(drawable) { AppIconCache.toImageBitmap(drawable) }
    return remember(bitmap) { BitmapPainter(bitmap) }
}

@Composable
fun AppIcon(
    packageName: String,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp
) {
    Image(
        painter = rememberAppIcon(packageName),
        contentDescription = null,
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.28f))
    )
}
