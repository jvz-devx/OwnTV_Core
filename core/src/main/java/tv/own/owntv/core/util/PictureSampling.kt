package tv.own.owntv.core.util

import android.graphics.BitmapFactory

/**
 * Options that decode a picture of any size without its full size ever being in memory: halved as often as its
 * short side stays at [atLeast] or more, so what is drawn from it is never blown up. [decode] is called once for
 * the size alone. A 12-megapixel photo is 48 MB decoded whole.
 */
internal fun sampledTo(atLeast: Int, decode: (BitmapFactory.Options) -> Unit): BitmapFactory.Options {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    decode(bounds)
    return BitmapFactory.Options().apply { inSampleSize = halvings(minOf(bounds.outWidth, bounds.outHeight), atLeast) }
}

/** The power of two [side] can be divided by and still be [atLeast]; 1 for a size that is not known. */
internal fun halvings(side: Int, atLeast: Int): Int {
    var sample = 1
    while (side / (sample * 2) >= atLeast) sample *= 2
    return sample
}
