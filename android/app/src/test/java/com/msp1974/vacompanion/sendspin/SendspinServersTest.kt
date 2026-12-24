package com.msp1974.vacompanion.sendspin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class SendspinServersTest {
    @Test
    fun settingIsAnIdAnOlderUrlOrAuto() {
        assertEquals("abc", SendspinServerSetting.idOf("id:abc"))
        assertEquals("abc", SendspinServerSetting.idOf("  id: abc "))
        assertEquals("", SendspinServerSetting.idOf("http://10.0.0.5:8095"))
        assertEquals("", SendspinServerSetting.idOf(""))
        assertEquals("http://10.0.0.5:8095", SendspinServerSetting.urlOf(" http://10.0.0.5:8095 "))
        assertEquals("", SendspinServerSetting.urlOf("id:abc"))
        assertEquals("", SendspinServerSetting.urlOf(""))
        assertEquals("id:abc", SendspinServerSetting.forId("abc"))
    }

    @Test
    fun aServerSeenAgainIsNotAChange() {
        val first = SeenServers.record(emptyList(), "a", "MA", "10.0.0.5", 1)
        assertSame(first, SeenServers.record(first, "a", "MA", "10.0.0.5", 99))
        assertSame(first, SeenServers.record(first, "a", "MA", "", 99)) // address not told: kept
    }

    @Test
    fun anAddressNotToldKeepsTheLastKnownOne() {
        val first = SeenServers.record(emptyList(), "a", "MA", "10.0.0.5", 1)
        val renamed = SeenServers.record(first, "a", "MA 2", "", 2)
        assertEquals("10.0.0.5", renamed.single().address)
        assertEquals("MA 2", renamed.single().name)
    }

    @Test
    fun newestFirstAndCapped() {
        var servers = emptyList<SeenServer>()
        for (i in 1..(SeenServers.MAX + 3)) servers = SeenServers.record(servers, "id$i", "S$i", "", i.toLong())
        assertEquals(SeenServers.MAX, servers.size)
        assertEquals("id${SeenServers.MAX + 3}", servers.first().id)
        servers = SeenServers.record(servers, "id5", "S5", "1.2.3.4", 100)
        assertEquals("id5", servers.first().id)
        assertEquals(SeenServers.MAX, servers.size)
    }

    @Test
    fun roundTripsAndToleratesJunk() {
        val servers = SeenServers.record(emptyList(), "a", "MA", "10.0.0.5", 1)
        assertEquals(servers, SeenServers.parse(SeenServers.encode(servers)))
        assertEquals(emptyList<SeenServer>(), SeenServers.parse("not json"))
        assertEquals(emptyList<SeenServer>(), SeenServers.parse(""))
    }
}
