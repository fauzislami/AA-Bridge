package dev.caraalink.link

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebLinkFramesTest {
    private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun headerIsMagicCommandLengthLittleEndian() {
        assertArrayEquals(hex("57 4c 4c 00 02 00 00 00 02 00"), WlFrames.ping(WlFrames.PING_REGULAR))
        assertArrayEquals(hex("57 4c 4c 00 02 00 00 00 01 00"), WlFrames.ping(WlFrames.PING_RESPONSE))
    }

    @Test
    fun videoConfigRoundTrips() {
        val f = WlFrames.videoConfig(1024, 600, 1024, 600, WlFrames.CODEC_H264, "2:bitrate=2500000")
        assertArrayEquals(hex("57 4c 20 00"), f.copyOf(4))
        val vc = WlFrames.parseVideoConfig(f.copyOfRange(8, f.size))
        assertNotNull(vc)
        assertEquals(1024, vc!!.clientWidth)
        assertEquals(600, vc.clientHeight)
        assertEquals(2, vc.encoding)
        assertEquals("2:bitrate=2500000", vc.encoderParams)
        assertNull(WlFrames.parseVideoConfig(ByteArray(19)))
    }

    @Test
    fun fillRectanglePrependsParameterSets() {
        val sps = hex("00 00 00 01 67 aa")
        val idr = hex("00 00 00 01 65 bb")
        val f = WlFrames.fillRectangle(800, 480, idr, sps)
        val bb = ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(WlFrames.CMD_FILL_RECTANGLE, bb.getShort(2).toInt())
        assertEquals(16 + sps.size + idr.size, bb.getInt(4))
        assertEquals(800, bb.getInt(8))
        assertEquals(480, bb.getInt(12))
        assertEquals(2, bb.getInt(16))
        assertEquals(1, bb.getInt(20))
        assertArrayEquals(sps + idr, f.copyOfRange(24, f.size))
    }

    @Test
    fun identityHoldsStringProperties() {
        val f = WlFrames.deviceIdentity("AA Bridge", "1.0.0", "14")
        val bb = ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(WlFrames.CMD_DEVICE_IDENTITY, bb.getShort(2).toInt())
        assertEquals(f.size - 8, bb.getInt(4))
        assertEquals(1, bb.getShort(8).toInt())
        assertEquals(11, bb.getInt(10))
        assertEquals("WebLinkHost", String(f, 14, 11))
    }

    @Test
    fun touchesParse() {
        val p = ByteBuffer.allocate(8 + 40).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(2)
            .putInt(0).putInt(100).putInt(200).putInt(1).putFloat(1f)
            .putInt(1).putInt(300).putInt(400).putInt(3).putFloat(0f).array()
        val t = WlFrames.parseTouches(p)
        assertEquals(2, t.size)
        assertEquals(100, t[0].x)
        assertEquals(200, t[0].y)
        assertEquals(WlFrames.TOUCH_DOWN, t[0].state)
        assertEquals(WlFrames.TOUCH_UP, t[1].state)
        // A count larger than the payload stops at what's there.
        assertEquals(1, WlFrames.parseTouches(p.copyOf(28)).size)
    }

    @Test
    fun readerHandlesSplitConcatenatedAndJunk() {
        val got = mutableListOf<Pair<Int, Int>>()
        val junk = mutableListOf<Int>()
        val reader = WlReader({ cmd, p -> got += cmd to p.size }) { junk += it.size }
        val vc = WlFrames.videoConfig(800, 480, 800, 480, 2, null)
        val ping = WlFrames.ping(WlFrames.PING_REGULAR)
        reader.feed(hex("01 02 03") + vc.copyOf(10), 13)
        reader.feed(vc.copyOfRange(10, vc.size) + ping + ping, vc.size - 10 + 2 * ping.size)
        assertEquals(listOf(32 to 20, 76 to 2, 76 to 2), got)
        assertEquals(listOf(3), junk)
    }

    @Test
    fun touchEndsOnAnyStateButPressAndMove() {
        assertFalse(WlFrames.endsTouch(WlFrames.TOUCH_DOWN))
        assertFalse(WlFrames.endsTouch(WlFrames.TOUCH_MOVE))
        assertTrue(WlFrames.endsTouch(WlFrames.TOUCH_UP))
        // A JVC KW-M540BT lifts with 8, not 3.
        assertTrue(WlFrames.endsTouch(WlFrames.TOUCH_UP_JVC))
    }

    @Test
    fun bitRateIsReadFromEncoderParams() {
        assertEquals(2_500_000, WebLinkTransport.bitRateFrom("2:bitrate=2500000,maxKeyFrameInterval=30"))
        assertEquals(0, WebLinkTransport.bitRateFrom("2:maxKeyFrameInterval=30"))
    }

    @Test
    fun accessoryMatching() {
        assertTrue(WebLinkTransport.matches("com.foryouge", "XL_AVH"))
        assertTrue(WebLinkTransport.matches("Abalta Technologies", "anything"))
        assertTrue(WebLinkTransport.matches("Someone", "weblinkClient"))
        assertTrue(WebLinkTransport.matches("com.jvckenwood", "WebLink for JVC"))
        assertFalse(WebLinkTransport.matches("Carbit", "CarbitDriverOversea"))
        assertFalse(WebLinkTransport.matches("Neusoft", "QDriveLink"))
    }

    @Test
    fun watchdog() {
        assertNull(WebLinkTransport.watchdog(5_000, 0, 4_000, carSpoke = true, writeSince = 0))
        assertNotNull(WebLinkTransport.watchdog(20_000, 0, 5_000, carSpoke = true, writeSince = 0))
        assertNotNull(WebLinkTransport.watchdog(20_000, 0, 19_000, carSpoke = true, writeSince = 5_000))
        assertNull(WebLinkTransport.watchdog(10_000, 0, 0, carSpoke = false, writeSince = 0))
        assertNotNull(WebLinkTransport.watchdog(16_000, 0, 0, carSpoke = false, writeSince = 0))
    }
}
