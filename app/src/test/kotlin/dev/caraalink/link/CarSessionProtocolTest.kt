package dev.caraalink.link

import dev.caraalink.link.CarSession.Protocol
import org.junit.Assert.assertEquals
import org.junit.Test

class CarSessionProtocolTest {

    @Test
    fun `carbitlink and qdlink keep their own transports`() {
        assertEquals(Protocol.CARBITLINK, CarSession.protocolFor("Carbit", "CarbitDriverOversea"))
        assertEquals(Protocol.QDLINK, CarSession.protocolFor("Neusoft", "QDriveLink"))
    }

    @Test
    fun `listed and unlisted weblink units go to weblink`() {
        assertEquals(Protocol.WEBLINK, CarSession.protocolFor("com.foryouge", "XL_AVH"))
        assertEquals(Protocol.WEBLINK, CarSession.protocolFor("Abalta Technologies", "WebLinkHost"))
        // Brand units such as JVC announce names we haven't seen yet.
        assertEquals(Protocol.WEBLINK, CarSession.protocolFor("JVCKENWOOD", "something"))
        assertEquals(Protocol.WEBLINK, CarSession.protocolFor(null, null))
    }
}
