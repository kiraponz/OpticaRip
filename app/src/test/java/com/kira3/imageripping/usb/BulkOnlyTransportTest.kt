package com.kira3.imageripping.usb

import com.kira3.imageripping.scsi.Cdb
import com.kira3.imageripping.scsi.ScsiCheckConditionException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BulkOnlyTransportTest {

    /** CBWを受け取るたびに [respond] で応答（データ + CSWステータス）を決める偽デバイス。 */
    private class FakeDevice(
        private val respond: (cdb: ByteArray) -> Pair<ByteArray?, Int>,
    ) : BulkPipe {
        val pendingReads = ArrayDeque<ByteArray?>() // null は STALL
        val commands = mutableListOf<ByteArray>()
        var clearHaltInCount = 0

        override val maxTransferSize = 16
        override val maxPacketSize = 8

        override fun write(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            val cbw = ByteBuffer.wrap(buffer, offset, length).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x43425355, cbw.getInt())
            val tag = cbw.getInt()
            cbw.position(offset + 14)
            val cdb = ByteArray(cbw.get().toInt()).also { cbw.get(it) }
            commands += cdb
            val (data, status) = respond(cdb)
            if (data != null) data.toList().chunked(maxTransferSize).forEach { pendingReads += it.toByteArray() }
            else pendingReads += null
            pendingReads += csw(tag, status)
            return length
        }

        /** STALLしたエンドポイントは clearHaltIn されるまで失敗し続ける。 */
        private var stalled = false

        override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            if (stalled) return -1
            if (pendingReads.isEmpty()) return -1
            val next = pendingReads.removeFirst() ?: run {
                stalled = true
                return -1
            }
            next.copyInto(buffer, offset)
            return next.size
        }

        override fun clearHaltIn() {
            clearHaltInCount++
            stalled = false
        }
        override fun clearHaltOut() {}
        override fun resetDevice() {}

        private fun csw(tag: Int, status: Int) =
            ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x53425355).putInt(tag).putInt(0).put(status.toByte()).array()
    }

    @Test
    fun cbwLayout() {
        val cbw = Cbw.encode(tag = 7, dataInLength = 96, cdb = Cdb.inquiry(), lun = 0)
        assertEquals(31, cbw.size)
        assertArrayEquals(byteArrayOf(0x55, 0x53, 0x42, 0x43), cbw.copyOfRange(0, 4))
        assertEquals(7, cbw[4].toInt())
        assertEquals(96, cbw[8].toInt())
        assertEquals(0x80.toByte(), cbw[12])
        assertEquals(6, cbw[14].toInt())
        assertEquals(0x12, cbw[15].toInt())
    }

    @Test
    fun readsDataAcrossMultipleChunks() {
        val payload = ByteArray(40) { it.toByte() }
        val transport = BulkOnlyTransport(FakeDevice { payload to 0 })
        assertArrayEquals(payload, transport.execute(Cdb.read10(0, 1), 40))
    }

    @Test
    fun shortResponseIsTruncated() {
        val transport = BulkOnlyTransport(FakeDevice { ByteArray(5) { 1 } to 0 })
        assertEquals(5, transport.execute(Cdb.inquiry(), 96).size)
    }

    @Test
    fun overrunBeyondRequestedLengthIsDropped() {
        val payload = ByteArray(40) { it.toByte() }
        val transport = BulkOnlyTransport(FakeDevice { payload to 0 })
        assertArrayEquals(payload.copyOf(36), transport.execute(Cdb.read10(0, 1), 36))
        assertEquals(1, transport.overrunCount)
        assertEquals(4, transport.lastOverrunBytes)
    }

    @Test
    fun stallDuringDataPhaseIsCleared() {
        val device = FakeDevice { null to 0 }
        BulkOnlyTransport(device).execute(Cdb.inquiry(), 96)
        assertEquals(1, device.clearHaltInCount)
    }

    @Test
    fun strayDataBeforeCswIsDrained() {
        // データフェーズが途中で壊れ、CSWの前に残りのデータが届くケース
        val device = FakeDevice { ByteArray(0) to 0 }
        val transport = BulkOnlyTransport(device)
        device.pendingReads += ByteArray(8)
        transport.execute(Cdb.testUnitReady())
        assertTrue(device.pendingReads.isEmpty())
    }

    @Test
    fun failedCommandFetchesSense() {
        val sense = ByteArray(18).apply {
            this[0] = 0x70
            this[2] = 0x02
            this[12] = 0x3A
        }
        val device = FakeDevice { cdb ->
            if (cdb[0].toInt() == Cdb.REQUEST_SENSE) sense to 0 else ByteArray(0) to 1
        }
        try {
            BulkOnlyTransport(device).execute(Cdb.testUnitReady())
            fail("例外が出るはず")
        } catch (e: ScsiCheckConditionException) {
            assertTrue(e.sense!!.isNoMedium)
            assertEquals(Cdb.REQUEST_SENSE, device.commands.last()[0].toInt())
        }
    }

    @Test
    fun cbwLayoutDataOut() {
        val cbw = Cbw.encode(tag = 9, dataInLength = 32, cdb = Cdb.writeBufferSdram(0x0A46C0, 32), lun = 0, dataIn = false)
        assertEquals(31, cbw.size)
        assertEquals(32, cbw[8].toInt())
        assertEquals(0x00.toByte(), cbw[12]) // Host -> Device
        assertEquals(10, cbw[14].toInt())
        assertEquals(0x3B, cbw[15].toInt())
    }

    @Test
    fun executeOutWritesAcrossMultipleChunks() {
        val received = mutableListOf<Byte>()
        val writes = mutableListOf<Int>()
        var nextCsw: ByteArray? = null
        val pipe = object : BulkPipe {
            override val maxTransferSize = 16
            override val maxPacketSize = 8
            override fun write(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
                writes += length
                if (length == Cbw.SIZE && buffer[offset].toInt() == 0x55 && buffer[offset + 1].toInt() == 0x53) {
                    val cbw = ByteBuffer.wrap(buffer, offset, length).order(ByteOrder.LITTLE_ENDIAN)
                    cbw.getInt()
                    val tag = cbw.getInt()
                    nextCsw = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(0x53425355).putInt(tag).putInt(0).put(0).array()
                } else {
                    for (i in 0 until length) received += buffer[offset + i]
                }
                return length
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
                val csw = nextCsw ?: return -1
                csw.copyInto(buffer, offset)
                nextCsw = null
                return csw.size
            }
            override fun clearHaltIn() {}
            override fun clearHaltOut() {}
            override fun resetDevice() {}
        }
        val payload = ByteArray(48) { it.toByte() }
        BulkOnlyTransport(pipe).executeOut(Cdb.writeBufferSdram(0x0F4000, 48), payload)
        assertEquals(listOf(31, 16, 16, 16), writes)
        assertArrayEquals(payload, received.toByteArray())
    }
}
