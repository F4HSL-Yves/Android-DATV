package fr.yvespetit.androiddatv

import org.junit.Assert.*
import org.junit.Test

class PreviewSourcesTest {
    @Test fun cameraAspectAccountsForProducerAndDisplayRotationOnce() {
        val identity = floatArrayOf(1f,0f,0f,0f,0f,1f,0f,0f,0f,0f,1f,0f,0f,0f,0f,1f)
        val sensorQuarterTurn = identity.copyOf().apply { this[0]=0f; this[1]=1f; this[4]=-1f; this[5]=0f }
        assertEquals(16f/9f,transformedCameraAspect(1280,720,sensorQuarterTurn,90),.001f)
        assertEquals(16f/9f,transformedCameraAspect(1280,720,sensorQuarterTurn,270),.001f)
        assertEquals(9f/16f,transformedCameraAspect(1280,720,sensorQuarterTurn,0),.001f)
        assertEquals(16f/9f,transformedCameraAspect(1280,720,identity,0),.001f)
    }
    @Test fun insetStaysInsideTransmittedPicture() {
        assertEquals(.125f,clampOverlayCenter(-1f,.25f),.0001f)
        assertEquals(.625f,clampOverlayCenter(2f,.75f),.0001f)
        assertEquals(.5f,clampOverlayCenter(.5f,.5f),.0001f)
    }
    @Test fun onlyRadiosHaveNetworkAddresses() {
        assertNull(PreviewAudioSource.Microphone.radioUrl)
        assertNull(PreviewAudioSource.Soundtrack.radioUrl)
        assertTrue(PreviewAudioSource.Classic.radioUrl!!.startsWith("https://"))
        assertNotEquals(PreviewAudioSource.Classic.radioUrl,PreviewAudioSource.Jazz.radioUrl)
    }
}
