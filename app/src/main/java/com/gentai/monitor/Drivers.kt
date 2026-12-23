package com.gentai.monitor

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/*
 * Kotlin port of the protocol drivers in ../index.html. Keep the two in step: readings use the same field
 * names, so the page renders them without knowing they came from the phone.
 *
 *   HumsiENK (e.g. packs advertising as "DCH842F")
 *     Service 0001 · write 0002 · notify 0003
 *     Frame: AA cmd len data.. chkLo chkHi      chk = 16-bit sum of cmd, len and data (little-endian)
 *     Commands: 0x00 handshake, 0x20 status, 0x21 battery info, 0x22 cells, 0x11 model, 0xF5 firmware
 *
 *   JBD / Jiabaida / Xiaoxiang (listed by Gentai as "Built in JBD BMS")
 *     Service FF00 (or HM-10 style FFE0 / FFF0 modules)
 *     Request:  DD A5 cmd 00 chkHi chkLo 77         chk = 0x10000 - (cmd + len)
 *     Response: DD cmd status len data.. chkHi chkLo 77   chk = 0x10000 - sum(status, len, data)
 *     Commands: 0x03 basic info, 0x04 cell voltages, 0x05 device name
 *
 * Reference: aiobmsble "humsienk_bms" and "jbd_bms" plugins (Apache-2.0), used by Home Assistant BMS_BLE.
 */

fun uuid16(x: String): UUID = UUID.fromString("0000$x-0000-1000-8000-00805f9b34fb")
fun shortUuid(u: UUID): String =
    Regex("^0000(....)-0000-1000-8000-00805f9b34fb$").find(u.toString())?.groupValues?.get(1)?.uppercase() ?: u.toString()

fun hex(b: ByteArray) = b.joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }
private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
private fun u16(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)                 // big-endian (JBD)
private fun s16(b: ByteArray, i: Int) = u16(b, i).let { if (it and 0x8000 != 0) it - 0x10000 else it }
private fun le16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)                // little-endian (HumsiENK)
private fun le24(b: ByteArray, i: Int) = le16(b, i) or (u8(b, i + 2) shl 16)
private fun le32s(b: ByteArray, i: Int): Int = le24(b, i) or (u8(b, i + 3) shl 24)
private fun le32(b: ByteArray, i: Int): Long = le32s(b, i).toLong() and 0xFFFFFFFFL
private fun s8(v: Int) = if (v > 127) v - 256 else v

/** Text up to the first control character, trimmed. */
fun ascii(b: ByteArray): String {
    val s = String(b, Charsets.UTF_8)
    val cut = s.indexOfFirst { it.code < 0x20 }
    return (if (cut >= 0) s.substring(0, cut) else s).trim()
}

private fun bitList(bits: Long, n: Int): JSONArray {
    val a = JSONArray()
    for (i in 0 until n) if ((bits shr i) and 1L == 1L) a.put(i + 1)
    return a
}

private fun alarm(sev: String, text: String) = JSONArray().put(sev).put(text)

fun JSONObject.mergeFrom(o: JSONObject): JSONObject {
    o.keys().forEach { put(it, o.get(it)) }
    return this
}

class Frame(val cmd: Int, val data: ByteArray? = null, val error: String? = null)

/** What a driver needs from the Bluetooth link: send a command and get the reply's data bytes. */
interface BmsIo {
    suspend fun send(cmd: Int): ByteArray
    fun log(msg: String)
}

data class Transport(val name: String, val svc: UUID, val notify: UUID, val write: UUID)

interface Driver {
    val name: String
    val transports: List<Transport>
    fun build(cmd: Int): ByteArray
    fun isStart(c: ByteArray): Boolean
    fun need(rx: ByteArray): Int
    fun decode(f: ByteArray): Frame
    suspend fun start(io: BmsIo): JSONObject
    suspend fun read(io: BmsIo): JSONObject
}

/** Run an optional step; log and carry on if it fails (but never swallow cancellation). */
private suspend fun <T> optional(io: BmsIo, what: String, block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    io.log("$what (${e.message})")
    null
}

/* ---------------- HumsiENK ---------------- */

private val HS_ALARMS = sortedMapOf(
    0 to ("critical" to "Charge overcurrent protection"), 1 to ("critical" to "Charge over-temperature protection"),
    2 to ("critical" to "Charge under-temperature protection"), 3 to ("critical" to "Cell overvoltage protection"),
    4 to ("critical" to "Pack overvoltage protection"), 5 to ("critical" to "BMS front-end (AFE) error"),
    6 to ("warning" to "Charging stopped"), 8 to ("warning" to "Charge overcurrent warning"),
    9 to ("warning" to "Charge over-temperature warning"), 10 to ("warning" to "Charge under-temperature warning"),
    11 to ("warning" to "Cell overvoltage warning"), 12 to ("warning" to "Pack overvoltage warning"),
    13 to ("warning" to "Cell voltage difference warning"), 14 to ("critical" to "Cell voltage difference too large"),
    16 to ("critical" to "Discharge overcurrent protection"), 17 to ("critical" to "Discharge over-temperature protection"),
    18 to ("critical" to "Discharge under-temperature protection"), 19 to ("critical" to "Cell undervoltage protection"),
    20 to ("critical" to "Short circuit protection"), 21 to ("critical" to "Pack undervoltage protection"),
    22 to ("warning" to "Discharging stopped"), 24 to ("warning" to "Discharge overcurrent warning"),
    25 to ("warning" to "Discharge over-temperature warning"), 26 to ("warning" to "Discharge under-temperature warning"),
    27 to ("warning" to "Cell undervoltage warning"), 28 to ("warning" to "Pack undervoltage warning"),
    29 to ("warning" to "MOSFET over-temperature warning"), 30 to ("critical" to "MOSFET over-temperature protection"),
    31 to ("good" to "Pre-discharge MOSFET on"),
)   // bits 7, 15, 23 are the charge MOSFET, heater and discharge MOSFET switch states, not alarms

// 0x20 status: [0-3] uptime, [4-7] flags, [8-10] balancing cells, [11-13] disconnected cells.
private fun hsStatus(b: ByteArray): JSONObject {
    if (b.size < 14) throw IOException("status too short (${b.size} bytes)")
    val op = le32(b, 4)
    val alarms = JSONArray()
    for ((bit, a) in HS_ALARMS) if ((op shr bit) and 1L == 1L) alarms.put(alarm(a.first, a.second))
    val disconnected = bitList(le24(b, 11).toLong(), 24)
    for (i in 0 until disconnected.length()) alarms.put(alarm("critical", "Cell ${disconnected.getInt(i)} disconnected"))
    return JSONObject()
        .put("chargeFet", op and 0x80L != 0L)
        .put("heater", op and 0x8000L != 0L)
        .put("dischargeFet", op and 0x800000L != 0L)
        .put("problem", op and 0xFF7F7F7FL)
        .put("balancing", bitList(le24(b, 8).toLong(), 24))
        .put("alarms", alarms)
}

// 0x21 battery info: voltage mV, current mA, SOC %, SOH %, remaining / full mAh, cycles, 6 temperatures °C.
private fun hsBattery(b: ByteArray): JSONObject {
    if (b.size < 20) throw IOException("battery info too short (${b.size} bytes)")
    val voltage = le32(b, 0) / 1000.0
    val current = le32s(b, 4) / 1000.0
    val temps = JSONArray()
    for (i in 20 until minOf(26, b.size)) temps.put(s8(u8(b, i)))
    return JSONObject()
        .put("voltage", voltage).put("current", current).put("power", voltage * current)
        .put("soc", u8(b, 8)).put("soh", u8(b, 9))
        .put("remaining", le32(b, 10) / 1000.0)
        .put("design", Math.round(le32(b, 14) / 1000.0))
        .put("cycles", le16(b, 18))
        .put("temps", temps)
        .put("tempNames", JSONArray(listOf("Cell 1", "Cell 2", "Cell 3", "Cell 4", "MOSFET", "Ambient")))
}

// 0x22 cell voltages: up to 24 cells, mV little-endian; unused slots read 0.
private fun hsCells(b: ByteArray): JSONArray {
    val cells = JSONArray()
    var i = 0
    while (i + 1 < b.size) {
        val v = le16(b, i)
        if (v != 0) cells.put(v / 1000.0)
        i += 2
    }
    return cells
}

object HumsiEnk : Driver {
    override val name = "HumsiENK"
    override val transports = listOf(Transport("HumsiENK (service 0001)", uuid16("0001"), uuid16("0003"), uuid16("0002")))

    // checksum of [cmd, 0] = cmd
    override fun build(cmd: Int) = byteArrayOf(0xAA.toByte(), cmd.toByte(), 0, (cmd and 0xFF).toByte(), 0)
    override fun isStart(c: ByteArray) = c.size >= 3 && u8(c, 0) == 0xAA
    override fun need(rx: ByteArray) = if (rx.size >= 3) u8(rx, 2) + 5 else 0

    override fun decode(f: ByteArray): Frame {
        val n = f.size
        val chk = le16(f, n - 2)
        var sum = 0
        for (i in 1 until n - 2) sum += u8(f, i)
        if ((sum and 0xFFFF) != chk) {
            return Frame(u8(f, 1), error = "checksum mismatch (got ${chk.toString(16)}, want ${(sum and 0xFFFF).toString(16)})")
        }
        return Frame(u8(f, 1), f.copyOfRange(3, n - 2))
    }

    // The handshake doubles as detection: only a HumsiENK BMS answers it.
    override suspend fun start(io: BmsIo): JSONObject {
        io.send(0x00)
        val info = JSONObject().put("bmsType", "HumsiENK").put("mfgDate", JSONObject.NULL)
        optional(io, "Model not available") { ascii(io.send(0x11)) }?.let { info.put("bmsName", it) }
        optional(io, "Firmware version not available") { ascii(io.send(0xF5)) }?.let { info.put("fw", it) }
        return info
    }

    override suspend fun read(io: BmsIo): JSONObject {
        val out = hsStatus(io.send(0x20)).mergeFrom(hsBattery(io.send(0x21)))
        optional(io, "Cell voltages") { hsCells(io.send(0x22)) }?.let { out.put("cells", it) }
        return out
    }
}

/* ---------------- JBD ---------------- */

private val JBD_PROTECTION = listOf(
    "Cell overvoltage", "Cell undervoltage", "Pack overvoltage", "Pack undervoltage",
    "Charge over-temperature", "Charge under-temperature", "Discharge over-temperature", "Discharge under-temperature",
    "Charge overcurrent", "Discharge overcurrent", "Short circuit", "BMS chip error", "MOSFETs locked by software",
)
private val CRITICAL_RE = Regex("short|chip|overcurrent", RegexOption.IGNORE_CASE)

private fun jbdChecksum(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): Int {
    var s = 0
    for (i in from until to) s += u8(bytes, i)
    return (0x10000 - s) and 0xFFFF
}

// 0x03 basic info. Offsets are into the data bytes.
private fun parseBasic(b: ByteArray): JSONObject {
    if (b.size < 23) throw IOException("basic info too short (${b.size} bytes)")
    val voltage = u16(b, 0) / 100.0                        // 10 mV
    val current = s16(b, 2) / 100.0                        // 10 mA, positive = charging
    val remaining = u16(b, 4) / 100.0                      // 10 mAh
    val design = Math.round(u16(b, 6) / 10.0) / 10.0       // full capacity, 10 mAh -> Ah (1 decimal)
    val cycles = u16(b, 8)
    val date = u16(b, 10)
    val mfgDate: Any = if (date != 0) {
        "%d-%02d-%02d".format((date shr 9) + 2000, (date shr 5) and 0x0F, date and 0x1F)
    } else JSONObject.NULL
    val balanceBits = u16(b, 14).toLong() * 65536 + u16(b, 12)   // bit n = cell n+1 balancing
    val problem = u16(b, 16)                                      // protection flags, see JBD_PROTECTION
    val ver = u8(b, 18)
    val soc = u8(b, 19)
    val fet = u8(b, 20)
    val nCells = u8(b, 21)
    val nTemps = u8(b, 22)
    val temps = JSONArray()
    var i = 0
    while (i < nTemps && 24 + 2 * i < b.size) {
        temps.put((u16(b, 23 + 2 * i) - 2731) / 10.0)       // 0.1 K
        i++
    }
    val alarms = JSONArray()
    JBD_PROTECTION.forEachIndexed { bit, name ->
        if (problem and (1 shl bit) != 0) alarms.put(alarm(if (CRITICAL_RE.containsMatchIn(name)) "critical" else "warning", "Protection: $name"))
    }
    if (problem != 0 && alarms.length() == 0) alarms.put(alarm("warning", "Protection code 0x%04x".format(problem)))
    return JSONObject()
        .put("voltage", voltage).put("current", current).put("remaining", remaining).put("design", design)
        .put("cycles", cycles).put("mfgDate", mfgDate).put("problem", problem).put("soc", soc)
        .put("temps", temps).put("balancing", bitList(balanceBits, nCells)).put("nCells", nCells).put("alarms", alarms)
        .put("fw", "${ver shr 4}.${ver and 0x0F}")
        .put("chargeFet", fet and 0x01 != 0).put("dischargeFet", fet and 0x02 != 0)
        .put("power", voltage * current)
}

// 0x04 cell voltages: 2 bytes per cell, mV.
private fun parseCells(b: ByteArray): JSONArray {
    val cells = JSONArray()
    var i = 0
    while (i + 1 < b.size) {
        cells.put(u16(b, i) / 1000.0); i += 2
    }
    return cells
}

object Jbd : Driver {
    override val name = "JBD"

    // The same JBD frames travel over different Bluetooth modules; each is tried in turn.
    override val transports = listOf(
        Transport("JBD (service FF00)", uuid16("ff00"), uuid16("ff01"), uuid16("ff02")),
        Transport("JBD over HM-10 module (FFE0)", uuid16("ffe0"), uuid16("ffe1"), uuid16("ffe1")),
        Transport("JBD over FFF0 module", uuid16("fff0"), uuid16("fff1"), uuid16("fff2")),
        Transport("JBD over FFE0 split module", uuid16("ffe0"), uuid16("ffe4"), uuid16("ffe9")),
    )

    override fun build(cmd: Int): ByteArray {
        val c = jbdChecksum(byteArrayOf(cmd.toByte(), 0))
        return byteArrayOf(0xDD.toByte(), 0xA5.toByte(), cmd.toByte(), 0, (c shr 8).toByte(), (c and 0xFF).toByte(), 0x77)
    }

    override fun isStart(c: ByteArray) = c.size >= 4 && u8(c, 0) == 0xDD && u8(c, 1) in setOf(0x03, 0x04, 0x05)
    override fun need(rx: ByteArray) = if (rx.size >= 4) 7 + u8(rx, 3) else 0

    override fun decode(f: ByteArray): Frame {
        val cmd = u8(f, 1)
        val status = u8(f, 2)
        val len = u8(f, 3)
        if (u8(f, f.size - 1) != 0x77) return Frame(cmd, error = "missing end byte")
        val chkRx = u16(f, 4 + len)
        val chkCalc = jbdChecksum(f, 2, 4 + len)
        if (chkRx != chkCalc) return Frame(cmd, error = "checksum mismatch (got ${chkRx.toString(16)}, want ${chkCalc.toString(16)})")
        if (status != 0) return Frame(cmd, error = "BMS returned status 0x${status.toString(16)}")
        return Frame(cmd, f.copyOfRange(4, 4 + len))
    }

    override suspend fun start(io: BmsIo): JSONObject {
        val b = parseBasic(io.send(0x03))
        val info = JSONObject().put("bmsType", "JBD").put("fw", b.get("fw")).put("mfgDate", b.get("mfgDate")).put("soh", JSONObject.NULL)
        optional(io, "Device name not available") { ascii(io.send(0x05)) }?.let { info.put("bmsName", it) }
        return info
    }

    override suspend fun read(io: BmsIo): JSONObject {
        val out = parseBasic(io.send(0x03))
        optional(io, "Cell voltages") { parseCells(io.send(0x04)) }?.let { out.put("cells", it) }
        return out
    }
}

val DRIVERS: List<Driver> = listOf(HumsiEnk, Jbd)
