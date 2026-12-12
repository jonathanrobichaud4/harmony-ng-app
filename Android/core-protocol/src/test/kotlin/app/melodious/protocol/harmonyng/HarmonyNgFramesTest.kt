package app.melodious.protocol.harmonyng

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class HarmonyNgFramesTest {

    @Test
    fun theSnapshotCarriesActivityAndSleepTimer() {
        val events = HarmonyNgFrames.parse(
            """{"type":"snapshot","hub":{},"activity_state":{"type":"activity_state","activity":"10","state":2},
               "sleep_timer":{"active":true,"remainingS":600},"seq":42}""",
        )
        assertEquals(HarmonyNgFrames.Event.ActivityState("10", 2), events[0])
        val timer = (events[1] as HarmonyNgFrames.Event.SleepTimer).timer
        assertTrue(timer.isRunning)
        assertEquals(600L, timer.secondsRemaining)
    }

    @Test
    fun pushedEvents() {
        assertEquals(
            listOf(HarmonyNgFrames.Event.ActivityState("-1", 3)),
            HarmonyNgFrames.parse("""{"type":"activity_state","seq":17,"activity":"-1","state":3,"stateName":"stopping"}"""),
        )
        assertEquals(
            listOf(HarmonyNgFrames.Event.ConfigChanged(listOf("activities"))),
            HarmonyNgFrames.parse("""{"type":"config_changed","files":["activities"]}"""),
        )
        assertEquals(emptyList<Any>(), HarmonyNgFrames.parse("""{"type":"config_changed","files":["settings"]}"""))
        val off = HarmonyNgFrames.parse("""{"type":"sleep_timer","active":false,"remainingS":null,"reason":"expired"}""")
        assertEquals(-1, (off[0] as HarmonyNgFrames.Event.SleepTimer).timer.timerId)
    }

    @Test
    fun repliesAreMatchedByMsgId() {
        val events = HarmonyNgFrames.parse("""{"type":"ack","action":"activity_help","msgId":51,"ok":true}""")
        assertEquals(51, (events.single() as HarmonyNgFrames.Event.Reply).msgId)
    }

    @Test
    fun acksBecomeEngineReplies() {
        val ok = HarmonyNgFrames.hbusReplyFromAck(Json.parseToJsonElement("""{"type":"ack","ok":true}""").jsonObject)
        assertEquals("200", ok["code"]!!.jsonPrimitive.content)
        val failed = HarmonyNgFrames.hbusReplyFromAck(
            Json.parseToJsonElement("""{"type":"ack","ok":false,"code":409,"error":"Activity is not running"}""").jsonObject,
        )
        assertEquals("409", failed["code"]!!.jsonPrimitive.content)
        assertEquals("Activity is not running", failed["msg"]!!.jsonPrimitive.content)
    }

    @Test
    fun holdFramesAndSleepMinutes() {
        val frame = Json.parseToJsonElement(HarmonyNgFrames.holdFrame("1", "VolumeUp", "press", 7)).jsonObject
        assertEquals("send_command", frame["action"]!!.jsonPrimitive.content)
        assertEquals("press", frame["cmdAction"]!!.jsonPrimitive.content)
        assertEquals("true", frame["live"]!!.jsonPrimitive.content)
        assertEquals(0, HarmonyNgFrames.sleepMinutes(-1))
        assertEquals(30, HarmonyNgFrames.sleepMinutes(1800))
        assertEquals(1, HarmonyNgFrames.sleepMinutes(20))
    }
}

class HarmonyNgMdnsTest {

    private fun name(out: ByteArrayOutputStream, name: String) {
        for (label in name.split('.')) { out.write(label.length); out.write(label.toByteArray()) }
        out.write(0)
    }

    private fun record(out: ByteArrayOutputStream, owner: String, type: Int, rdata: ByteArray) {
        name(out, owner)
        out.write(byteArrayOf(0, type.toByte(), 0x80.toByte(), 1, 0, 0, 0x11, 0x94.toByte()))
        out.write(rdata.size shr 8); out.write(rdata.size and 0xff)
        out.write(rdata)
    }

    @Test
    fun aHubsAnnouncementIsRead() {
        val instance = "Living-Room-Hub.${HarmonyNgMdns.SERVICE}"
        val target = "harmony-ng-abc.local"
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 4, 0, 0, 0, 0))
        record(out, HarmonyNgMdns.SERVICE, 12, ByteArrayOutputStream().also { name(it, instance) }.toByteArray())
        record(out, instance, 33, ByteArrayOutputStream().also {
            it.write(byteArrayOf(0, 0, 0, 0, 0x1f, 0x99.toByte())); name(it, target)
        }.toByteArray())
        record(out, instance, 16, ByteArrayOutputStream().also {
            for (kv in listOf("id=20140101-1", "ver=4.0.0", "api=2", "auth=1", "name=Living Room Hub")) {
                it.write(kv.length); it.write(kv.toByteArray())
            }
        }.toByteArray())
        record(out, target, 1, byteArrayOf(192.toByte(), 168.toByte(), 1, 50))
        val hubs = HarmonyNgMdns.parseResponse(out.toByteArray(), "192.168.1.99")
        assertEquals(
            listOf(HarmonyNgMdns.Hub("192.168.1.50", 8089, "20140101-1", "Living Room Hub", "4.0.0", true)),
            hubs,
        )
    }

    @Test
    fun theQueryAsksForThePtr() {
        val q = HarmonyNgMdns.buildQuery(HarmonyNgMdns.SERVICE)
        assertEquals(1, q[5].toInt())
        assertEquals(12, q[q.size - 3].toInt())
    }
}
