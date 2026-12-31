package tv.own.owntv.core.profile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs

/** A large photo becomes the same avatar as ever, from a file and from a stream. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProfileAvatarSizeTest {

    private val context = RuntimeEnvironment.getApplication()
    private val store = ProfileAvatarStore(context)

    /** Left half red, right half blue. */
    private fun photo(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.RED)
        canvas.drawRect(width / 2f, 0f, width.toFloat(), height.toFloat(), Paint().apply { color = Color.BLUE })
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
    }

    private fun assertAvatar(path: String?) {
        val saved = BitmapFactory.decodeFile(path!!)
        assertEquals(512 to 512, saved.width to saved.height)
        fun near(color: Int, x: Int) = saved.getPixel(x, 256).let {
            abs(Color.red(it) - Color.red(color)) < 12 && abs(Color.blue(it) - Color.blue(color)) < 12
        }
        assertTrue("the middle of the photo", near(Color.RED, 240) && near(Color.BLUE, 272))
    }

    @Test
    fun `a large photo is cropped about its middle and scaled down`() = runBlocking {
        val bytes = photo(4_000, 3_000)
        assertAvatar(store.save(1, bytes.inputStream()))
        assertAvatar(store.save(1, File(context.cacheDir, "photo.jpg").apply { writeBytes(bytes) }))
    }

    @Test
    fun `what is no picture is refused`() = runBlocking {
        assertNull(store.save(2, "no picture".byteInputStream()))
        assertNull(store.save(2, File(context.cacheDir, "text").apply { writeText("no picture") }))
        assertTrue(!store.fileFor(2).exists())
    }
}
