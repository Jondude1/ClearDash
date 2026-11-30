package com.jondude1.cleardash.data

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToInt

/** An ELM327-style adapter link: send a command, read text up to the '>' prompt. */
interface ElmLink {
    suspend fun connect()
    suspend fun send(cmd: String, timeoutMs: Long = 2_500): String
    fun close()
}

/** Classic Bluetooth (SPP) adapters, e.g. Veepeak Mini Bluetooth. */
@SuppressLint("MissingPermission")
class SppLink(private val device: BluetoothDevice) : ElmLink {
    private var socket: BluetoothSocket? = null

    override suspend fun connect() = withContext(Dispatchers.IO) {
        val s = device.createRfcommSocketToServiceRecord(SPP)
        socket = s
        s.connect()
    }

    override suspend fun send(cmd: String, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        val s = socket ?: throw IOException("not connected")
        val input = s.inputStream
        while (input.available() > 0) input.read() // drop stale bytes
        s.outputStream.write("$cmd\r".toByteArray())
        s.outputStream.flush()
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (input.available() > 0) {
                val c = input.read()
                if (c < 0) throw IOException("closed")
                if (c.toChar() == '>') break
                sb.append(c.toChar())
            } else {
                Thread.sleep(5)
            }
        }
        sb.toString()
    }

    override fun close() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    companion object {
        val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}

/** Bluetooth Low Energy adapters, e.g. Veepeak OBDCheck BLE / BLE+. */
@SuppressLint("MissingPermission")
class BleLink(private val context: Context, private val device: BluetoothDevice) : ElmLink {
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val incoming = Channel<String>(Channel.UNLIMITED)
    private val ready = CompletableDeferred<Unit>()

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.requestMtu(185)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (!ready.isCompleted) ready.completeExceptionally(IOException("disconnected"))
                incoming.trySend("\u0000DISCONNECTED")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            g.discoverServices()
        }

        @Suppress("DEPRECATION")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val writable = BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
            val notifiable = BluetoothGattCharacteristic.PROPERTY_NOTIFY
            // Prefer the well-known FFF0 / FFE0 serial services, then any vendor service.
            val ordered = g.services.sortedBy {
                val u = it.uuid.toString()
                when {
                    u.startsWith("0000fff0") -> 0
                    u.startsWith("0000ffe0") -> 1
                    u.startsWith("000018") -> 9 // standard GATT services
                    else -> 5
                }
            }
            var notify: BluetoothGattCharacteristic? = null
            var write: BluetoothGattCharacteristic? = null
            for (svc in ordered) {
                val n = svc.characteristics.firstOrNull { (it.properties and notifiable) != 0 }
                val w = svc.characteristics.firstOrNull { (it.properties and writable) != 0 }
                if (n != null && w != null) {
                    notify = n; write = w; break
                }
            }
            val n = notify
            if (n == null || write == null) {
                ready.completeExceptionally(IOException("Adapter has no serial service"))
                return
            }
            writeChar = write
            g.setCharacteristicNotification(n, true)
            val cccd = n.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            if (cccd != null) {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(cccd)
            } else {
                ready.complete(Unit)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (!ready.isCompleted) ready.complete(Unit)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            ch.value?.let { incoming.trySend(String(it)) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            incoming.trySend(String(value))
        }
    }

    override suspend fun connect() {
        gatt = withContext(Dispatchers.Main) {
            device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
        }
        withTimeout(15_000) { ready.await() }
    }

    @Suppress("DEPRECATION")
    override suspend fun send(cmd: String, timeoutMs: Long): String {
        val g = gatt ?: throw IOException("not connected")
        val ch = writeChar ?: throw IOException("not connected")
        while (incoming.tryReceive().isSuccess) { /* drop stale */ }
        ch.value = "$cmd\r".toByteArray()
        g.writeCharacteristic(ch)
        val sb = StringBuilder()
        withTimeoutOrNull(timeoutMs) {
            while (true) {
                val part = incoming.receive()
                if (part.startsWith("\u0000DISCONNECTED")) throw IOException("disconnected")
                val idx = part.indexOf('>')
                if (idx >= 0) {
                    sb.append(part.substring(0, idx)); break
                }
                sb.append(part)
            }
        }
        return sb.toString()
    }

    override fun close() {
        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}
        gatt = null
    }
}

/** Polls the Veepeak for live engine data and writes it to the hub. */
class ObdSource(private val context: Context) {
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter

    private fun status(s: String, connected: Boolean = false) =
        DataHub.update { it.copy(obd = it.obd.copy(status = s, connected = connected)) }

    @SuppressLint("MissingPermission")
    suspend fun run() {
        while (true) {
            val addr = Prefs.obdAddress
            if (addr == null) {
                status("Looking for your VePEAK…")
                delay(5_000); continue
            }
            val bt = adapter
            if (bt == null || !bt.isEnabled) {
                status("Bluetooth is off")
                delay(5_000); continue
            }
            val device = try { bt.getRemoteDevice(addr) } catch (e: Exception) { null }
            if (device == null) {
                status("Adapter not found"); delay(10_000); continue
            }
            val link: ElmLink = if (Prefs.obdBle) BleLink(context, device) else SppLink(device)
            try {
                status("Connecting…")
                link.connect()
                initElm(link)
                status("Connected", true)
                poll(link, addr)
            } catch (e: SecurityException) {
                status("Bluetooth permission needed")
            } catch (e: Exception) {
                Log.d("OBD", "link error: ${e.message}")
                status("Waiting for adapter (car off?)")
            } finally {
                link.close()
                DataHub.update { it.copy(obd = ObdData(status = it.obd.status)) }
            }
            delay(8_000)
        }
    }

    private suspend fun initElm(link: ElmLink) {
        link.send("ATZ", 4_000)
        delay(500)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")) link.send(c)
        // first query triggers protocol search, which can take a few seconds
        link.send("0100", 10_000)
    }

    private suspend fun poll(link: ElmLink, addr: String) {
        // Full-sight census (F-1): once ever (or when Setup asks for a re-scan),
        // enumerate everything the car offers before settling into polling.
        DataHub.update { it.copy(censusCount = FullSight.capabilityCount()) }
        if (FullSight.censusNeeded() || Prefs.censusRequested) {
            status("Mapping everything the car offers…", true)
            try {
                runCensus(link)
            } catch (e: Exception) {
                Log.w("OBD", "census failed: ${e.message}")
            }
            status("Connected", true)
        }

        var tick = 0
        var failures = 0
        // v3.2 trackers
        var crankMin: Float? = null
        var wasRunning = false
        var restVoltageSampled = false
        var warmStartAt = 0L
        var warmDone = false
        var prevCodeSet = emptySet<String>()
        var misfireSampled = false
        val extValues = LinkedHashMap<String, String>()
        val wheelRaw = HashMap<String, Float>()
        var extFastIdx = 0
        var extSlowIdx = 0
        while (true) {
            if (Prefs.obdAddress != addr) return // adapter changed in settings
            val fast = mutableMapOf<String, String>()
            fast["0C"] = link.send("010C")
            fast["0D"] = link.send("010D")
            var o = DataHub.state.value.obd
            val rpm = pid(fast["0C"], "0C")?.takeIf { it.size >= 2 }?.let { (it[0] * 256 + it[1]) / 4 }
            val spdKmh = pid(fast["0D"], "0D")?.get(0)
            if (rpm == null && spdKmh == null) failures++ else failures = 0
            if (failures >= 6) throw IOException("no response")
            o = o.copy(rpm = rpm ?: o.rpm, speedMph = spdKmh?.let { Math.round(it * 0.621371f) } ?: o.speedMph)

            // Crank watch (R3-2): while the engine is off, sample voltage every
            // tick and keep the minimum; the dip IS the crank signature. When
            // the engine catches, commit the record.
            if (rpm == null || rpm == 0) {
                val rv = Regex("""(\d{1,2}\.\d)""").find(link.send("ATRV"))?.value?.toFloatOrNull()
                if (rv != null) {
                    if (!restVoltageSampled) {
                        restVoltageSampled = true
                        MedChart.recordRestVoltage(rv)
                    }
                    if (crankMin == null || rv < crankMin!!) crankMin = rv
                }
                wasRunning = false
            } else if (rpm > 400) {
                if (!wasRunning && crankMin != null) {
                    FullSight.recordCrank(crankMin!!, o.coolantF ?: o.intakeF)
                    crankMin = null
                }
                wasRunning = true
            }

            if (tick % 5 == 0) {
                o = o.copy(
                    coolantF = pid(link.send("0105"), "05")?.let { cToF(it[0] - 40f) } ?: o.coolantF,
                    load = pid(link.send("0104"), "04")?.let { it[0] * 100 / 255 } ?: o.load,
                    intakeF = pid(link.send("010F"), "0F")?.let { cToF(it[0] - 40f) } ?: o.intakeF,
                    voltage = Regex("""(\d{1,2}\.\d)""").find(link.send("ATRV"))?.value?.toFloatOrNull() ?: o.voltage,
                )
                // Warm-up duration (F-4): cold start → fully warm, once per drive.
                val cf = o.coolantF
                if (!warmDone && cf != null) {
                    if (cf < 120f && warmStartAt == 0L) warmStartAt = System.currentTimeMillis()
                    if (cf >= 175f && warmStartAt != 0L) {
                        warmDone = true
                        MedChart.recordWarmup(((System.currentTimeMillis() - warmStartAt) / 1000).toInt())
                    }
                }
            }
            if (tick % 15 == 0) {
                o = o.copy(
                    fuelPct = pid(link.send("012F"), "2F")?.let { it[0] * 100 / 255 } ?: o.fuelPct,
                    stft = pid(link.send("0106"), "06")?.let { (it[0] - 128) * 100f / 128f } ?: o.stft,
                    ltft = pid(link.send("0107"), "07")?.let { (it[0] - 128) * 100f / 128f } ?: o.ltft,
                )
            }
            // Fault depth (F-3) about every 30 s of polling: stored (03),
            // pending (07), permanent (0A), I/M readiness (PID 01 + 41), and a
            // freeze frame captured the moment a code first appears.
            // Read-only: ClearDash never sends mode 04 (code clearing).
            if (tick % 200 == 0) {
                val stored = Dtcs.parse(link.send("03"), "43", pending = false)
                val pending = Dtcs.parse(link.send("07"), "47", pending = true)
                val permanent = Dtcs.parse(link.send("0A"), "4A", pending = false)
                if (stored != null || pending != null || permanent != null) {
                    val s = ((stored ?: o.dtcs.filter { !it.pending }) + (permanent ?: emptyList()))
                        .distinctBy { it.code }
                    val p = (pending ?: o.dtcs.filter { it.pending })
                        .filter { pd -> s.none { it.code == pd.code } }
                    val merged = s + p
                    // New codes: freeze-frame capture for all; a greeting-slot
                    // note ONLY for urgent pending ones (F-3 calm note, gated by
                    // F5: a new non-urgent code never triggers it). The note is
                    // plain English — no raw code string (F6).
                    val newOnes = merged.filter { it.code !in prevCodeSet }
                    if (prevCodeSet.isNotEmpty() || tick == 0) {
                        for (d in newOnes) {
                            captureFreezeFrame(link, d)
                            if (d.pending && Dtcs.isUrgent(d.code)) {
                                FullSight.addPendingNote(
                                    "New pending fault — ${d.description.lowercase()}."
                                )
                            }
                        }
                    }
                    prevCodeSet = merged.map { it.code }.toSet()
                    o = o.copy(dtcs = merged)
                }
                val r01 = pid(link.send("0101"), "01")
                if (r01 != null) {
                    val r41 = pid(link.send("0141"), "41")
                    FullSight.recordReadiness(r01, r41)
                }
            }
            // Misfire counters (Mode 06), once per drive — deltas are the signal.
            if (tick == 300 && !misfireSampled) {
                misfireSampled = true
                parseMisfires(link.send("06"))?.let { MedChart.recordMisfireTotal(it) }
            }
            // Extended telemetry (F-2): verified-fast candidates rotate through
            // a slot every 3rd tick (ELM bandwidth is the honest limit — this
            // lands ≈1 Hz per stream, not the 5 Hz of a wired bus); candidate
            // promotion sampling + verified-slow values every 40th tick.
            if (tick % 3 == 0) {
                val fastCands = FullSight.verifiedCandidates().filter { it.fast }
                if (fastCands.isNotEmpty()) {
                    val cand = fastCands[extFastIdx++ % fastCands.size]
                    sampleExtended(link, cand, extValues, wheelRaw)
                }
            }
            if (tick % 40 == 0) {
                val slowCands = FullSight.CANDIDATES.filter {
                    !it.fast && FullSight.candidateStatus(it.name) != "absent"
                }
                if (slowCands.isNotEmpty()) {
                    sampleExtended(link, slowCands[extSlowIdx++ % slowCands.size], extValues, wheelRaw)
                }
                DataHub.update {
                    it.copy(
                        extended = extValues.toMap(),
                        censusCount = FullSight.capabilityCount(),
                    )
                }
            }
            DataHub.update { it.copy(obd = o.copy(connected = true, status = "Connected")) }
            tick++
            delay(150)
        }
    }

    /** One extended-PID sample: decode → plausibility gate → publish if verified. */
    private suspend fun sampleExtended(
        link: ElmLink,
        cand: FullSight.Candidate,
        extValues: MutableMap<String, String>,
        wheelRaw: MutableMap<String, Float>,
    ) {
        val data = mode22Data(link.send("22${cand.pid}"), cand.pid) ?: run {
            if (FullSight.candidateStatus(cand.name) == "unknown") {
                FullSight.recordProbe(cand.name, false)
            }
            return
        }
        if (FullSight.candidateStatus(cand.name) == "unknown") {
            FullSight.recordProbe(cand.name, true)
        }
        val v = FullSight.sampleCandidate(cand, data) ?: return
        extValues[cand.name] = FullSight.formatValue(cand, v)
        if (cand.name.startsWith("Wheel speed")) {
            wheelRaw[cand.name] = v
            if (wheelRaw.size == 4) {
                val spread = (wheelRaw.values.maxOrNull() ?: 0f) - (wheelRaw.values.minOrNull() ?: 0f)
                extValues["Wheel speed spread"] = "${(spread * 10).roundToInt() / 10f} km/h"
            }
        }
    }

    /** Freeze frame for a brand-new code: which code, at what RPM/speed/coolant. */
    private suspend fun captureFreezeFrame(link: ElmLink, d: Dtc) {
        try {
            link.send("020200") // frame 0, PID 02 = the code that set the frame
            val rpm = freezeBytes(link.send("020C00"), "0C")?.takeIf { it.size >= 2 }
                ?.let { (it[0] * 256 + it[1]) / 4 }
            val spd = freezeBytes(link.send("020D00"), "0D")?.get(0)?.let { Math.round(it * 0.621371f) }
            val cool = freezeBytes(link.send("020500"), "05")?.get(0)?.let { cToF(it - 40f).roundToInt() }
            val parts = mutableListOf<String>()
            rpm?.let { parts += "$it RPM" }
            spd?.let { parts += "$it mph" }
            cool?.let { parts += "coolant $it°F" }
            FullSight.recordFreezeFrame(
                d.code,
                if (parts.isEmpty()) "captured when the code appeared" else "at " + parts.joinToString(", "),
            )
        } catch (_: Exception) {
        }
    }

    /** Mode 02 replies are "42 <pid> <frame> <data…>" — returns the data bytes. */
    private fun freezeBytes(reply: String?, pidHex: String): IntArray? {
        if (reply == null) return null
        val clean = reply.uppercase().replace(Regex("[^0-9A-F]"), "")
        val i = clean.indexOf("42$pidHex")
        if (i < 0) return null
        val hex = clean.substring(i + 4)
        val bytes = hex.chunked(2).filter { it.length == 2 }.mapNotNull { it.toIntOrNull(16) }
        return if (bytes.size >= 2) bytes.drop(1).toIntArray() else null // drop the frame byte
    }

    /** Mode 06 misfire totals: TIDs A2–A5 = per-cylinder current counts. */
    private fun parseMisfires(reply: String?): Int? {
        if (reply == null) return null
        val clean = reply.uppercase().replace(Regex("[^0-9A-F]"), "")
        val i = clean.indexOf("46")
        if (i < 0) return null
        val hex = clean.substring(i + 2)
        val bytes = hex.chunked(2).filter { it.length == 2 }.mapNotNull { it.toIntOrNull(16) }
        var total = 0
        var found = false
        var j = 0
        // Each Mode 06 record: TID(1) + CID(1) + value(2) + min(2) + max(2) = 8 bytes.
        while (j + 7 < bytes.size) {
            val tid = bytes[j]
            if (tid in 0xA2..0xA5) {
                total += (bytes[j + 2] shl 8) or bytes[j + 3]
                found = true
            }
            j += 8
        }
        return if (found) total else null
    }

    /**
     * The full-sight census (F-1): Mode 01 support bitmasks → the set of offered
     * PIDs → one sweep read each → Mode 22 probes for every extended candidate.
     * Runs once (or on Setup's request); results persist in the capability map.
     */
    private suspend fun runCensus(link: ElmLink) {
        val supported = sortedSetOf<Int>()
        var base = 0x00
        while (base <= 0x60) {
            val hex = "%02X".format(base)
            val bytes = pid(link.send("01$hex", 4_000), hex) ?: break
            if (bytes.size < 4) break
            for (i in 0 until 32) {
                val byte = bytes[i / 8]
                if ((byte shr (7 - i % 8)) and 1 == 1) supported += base + i + 1
            }
            if (!supported.contains(base + 0x20)) break
            base += 0x20
        }
        FullSight.saveStandardPids(supported)
        // one sweep read per offered PID — presence is the census data
        for (p in supported) {
            if (p == 0) continue
            try { link.send("01%02X".format(p)) } catch (_: Exception) {}
        }
        for (cand in FullSight.CANDIDATES) {
            val answered = try {
                mode22Data(link.send("22${cand.pid}"), cand.pid) != null
            } catch (_: Exception) {
                false
            }
            FullSight.recordProbe(cand.name, answered)
        }
        Prefs.censusRequested = false
        DataHub.update { it.copy(censusCount = FullSight.capabilityCount()) }
        Log.i("OBD", "Census: ${supported.size} standard PIDs; candidates: " +
            FullSight.CANDIDATES.joinToString { "${it.name}=${FullSight.candidateStatus(it.name)}" })
    }

    /** Finds "62<pid>" in a Mode 22 ELM reply and returns the data bytes after it. */
    private fun mode22Data(reply: String?, pidHex: String): IntArray? {
        if (reply == null) return null
        val clean = reply.uppercase().replace(Regex("[^0-9A-F]"), "")
        val i = clean.indexOf("62$pidHex")
        if (i < 0) return null
        val hex = clean.substring(i + 2 + pidHex.length)
        val bytes = hex.chunked(2).filter { it.length == 2 }.mapNotNull { it.toIntOrNull(16) }
        return if (bytes.isEmpty()) null else bytes.toIntArray()
    }

    private fun cToF(c: Float) = c * 9f / 5f + 32f

    /** Finds "41<pid>" in an ELM reply and returns the data bytes after it. */
    private fun pid(reply: String?, pid: String): IntArray? {
        if (reply == null) return null
        val clean = reply.uppercase().replace(Regex("[^0-9A-F\n]"), "")
        for (line in clean.split('\n')) {
            val i = line.indexOf("41$pid")
            if (i < 0) continue
            val hex = line.substring(i + 4)
            val bytes = hex.chunked(2).filter { it.length == 2 }.mapNotNull { it.toIntOrNull(16) }
            if (bytes.isNotEmpty()) return bytes.toIntArray()
        }
        return null
    }
}
