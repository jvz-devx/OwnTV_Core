package tv.own.owntv.core.util

import org.junit.Assert.assertEquals
import org.junit.Test

class PictureSamplingTest {

    @Test
    fun `a picture is halved while its short side stays large enough`() {
        assertEquals("12 megapixels for a 512 px avatar: 1000 x 750", 4, halvings(3_000, 512))
        assertEquals("exactly enough", 2, halvings(1_024, 512))
        assertEquals("one less is not", 1, halvings(1_023, 512))
        assertEquals("a small one stays as it is", 1, halvings(120, 512))
        assertEquals("3000 px for a cover of 720: 750", 4, halvings(3_000, 720))
        assertEquals("a size that could not be read", 1, halvings(-1, 512))
    }
}
