package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoDisplayGeometryTest {
    @Test fun `HD picture keeps widescreen proportions`() {
        assertEquals(16f / 9f, videoDisplayAspectRatio(1920, 1080), 0.0001f)
        assertEquals(16f / 9f, videoDisplayAspectRatio(1280, 720), 0.0001f)
    }

    @Test fun `standard definition respects non square pixels`() {
        assertEquals(16f / 9f, videoDisplayAspectRatio(720, 576, 64, 45), 0.0001f)
        assertEquals(4f / 3f, videoDisplayAspectRatio(720, 576, 16, 15), 0.0001f)
        assertEquals(4f / 3f, videoDisplayAspectRatio(640, 480), 0.0001f)
    }

    @Test fun `invalid dimensions have a safe fallback`() {
        assertEquals(16f / 9f, videoDisplayAspectRatio(0, 0), 0.0001f)
        assertEquals(4f / 3f, videoDisplayAspectRatio(640, 480, 0, 0), 0.0001f)
    }
}
