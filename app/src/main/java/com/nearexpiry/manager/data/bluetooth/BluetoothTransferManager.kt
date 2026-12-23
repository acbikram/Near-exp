package com.nearexpiry.manager.data.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BluetoothTransferManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    data class PairedDevice(val name: String, val address: String)

    private val activeCancel = AtomicReference<(() -> Unit)?>(null)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @SuppressLint("MissingPermission")
    fun pairedDevices(): List<PairedDevice> = runCatching {
        check(hasBluetoothPermission()) { "Bluetooth permission required" }
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return emptyList()
        adapter.bondedDevices.orEmpty()
            .sortedBy { it.name.orEmpty().lowercase() }
            .map { PairedDevice(it.name?.takeIf(String::isNotBlank) ?: it.address, it.address) }
    }.getOrDefault(emptyList())

    @SuppressLint("MissingPermission")
    suspend fun send(deviceAddress: String, model: ProjectTransferModel): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                check(hasBluetoothPermission()) { "Bluetooth permission required" }
                model.validate().getOrThrow()
                withTimeout(SOCKET_TIMEOUT_MS.toLong()) {
                    val adapter = BluetoothAdapter.getDefaultAdapter()
                        ?: error("Bluetooth is not available on this device")
                    val device = adapter.getRemoteDevice(deviceAddress)
                    adapter.cancelDiscovery()
                    device.createRfcommSocketToServiceRecord(SERVICE_UUID).use { socket ->
                        activeCancel.set { runCatching { socket.close() } }
                        socket.connect()
                        writeFrame(
                            socket.outputStream,
                            json.encodeToString(ProjectTransferModel.serializer(), model)
                        )
                        // Wait for the receiver's one-byte ACK before closing.
                        // On several OEM Bluetooth stacks (seen across
                        // HONOR/HUAWEI/OnePlus pairings), closing the socket
                        // right after writeFrame's flush() can race the
                        // remote's read — the RFCOMM channel tears down before
                        // the last buffered bytes land, and the receiver sees
                        // "bt socket closed, read return: -1" instead of the
                        // full payload. Reading a confirmation byte first
                        // guarantees the receiver actually got everything.
                        readAck(socket.inputStream)
                        activeCancel.compareAndSet(activeCancel.get(), null)
                    }
                }
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("Bluetooth transfer cancelled", error)
                }
                Result.failure(error)
            } finally {
                activeCancel.set(null)
            }
        }

    @SuppressLint("MissingPermission")
    suspend fun receive(): Result<ProjectTransferModel> = withContext(Dispatchers.IO) {
        try {
            check(hasBluetoothPermission()) { "Bluetooth permission required" }
            val model = withTimeout(SOCKET_TIMEOUT_MS.toLong()) {
                val adapter = BluetoothAdapter.getDefaultAdapter()
                    ?: error("Bluetooth is not available on this device")
                adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID).use { server ->
                    activeCancel.set { runCatching { server.close() } }
                    server.accept().use { socket ->
                        activeCancel.set {
                            runCatching { server.close() }
                            runCatching { socket.close() }
                        }
                        val payload = readFrame(socket.inputStream)
                        val decoded = json.decodeFromString(ProjectTransferModel.serializer(), payload)
                        decoded.validate().getOrThrow()
                        // Acknowledge only after decoding and validating so the
                        // sender never sees success when the payload was invalid.
                        writeAck(socket.outputStream)
                        decoded
                    }
                }
            }
            Result.success(model)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Bluetooth transfer cancelled", error)
            }
            Result.failure(error)
        } finally {
            activeCancel.set(null)
        }
    }

    /** Sends one or more selected projects in a single RFCOMM frame (single model for 1 project for backwards compatibility). */
    @SuppressLint("MissingPermission")
    suspend fun sendBatch(deviceAddress: String, models: List<ProjectTransferModel>): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                require(models.isNotEmpty()) { "Select at least one project to send" }
                if (models.size == 1) return@withContext send(deviceAddress, models.first())
                check(hasBluetoothPermission()) { "Bluetooth permission required" }
                val batch = ProjectBatchTransferModel(projects = models).also { it.validate().getOrThrow() }
                withTimeout(SOCKET_TIMEOUT_MS.toLong()) {
                    val adapter = BluetoothAdapter.getDefaultAdapter()
                        ?: error("Bluetooth is not available on this device")
                    val device = adapter.getRemoteDevice(deviceAddress)
                    adapter.cancelDiscovery()
                    device.createRfcommSocketToServiceRecord(SERVICE_UUID).use { socket ->
                        activeCancel.set { runCatching { socket.close() } }
                        socket.connect()
                        writeFrame(
                            socket.outputStream,
                            json.encodeToString(ProjectBatchTransferModel.serializer(), batch)
                        )
                        readAck(socket.inputStream)
                        activeCancel.compareAndSet(activeCancel.get(), null)
                    }
                }
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("Bluetooth transfer cancelled", error)
                }
                Result.failure(error)
            } finally {
                activeCancel.set(null)
            }
        }

    /** Receives either a single legacy project transfer or a multi-project batch transfer. */
    @SuppressLint("MissingPermission")
    suspend fun receiveProjects(): Result<List<ProjectTransferModel>> = withContext(Dispatchers.IO) {
        try {
            check(hasBluetoothPermission()) { "Bluetooth permission required" }
            val models = withTimeout(SOCKET_TIMEOUT_MS.toLong()) {
                val adapter = BluetoothAdapter.getDefaultAdapter()
                    ?: error("Bluetooth is not available on this device")
                adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID).use { server ->
                    activeCancel.set { runCatching { server.close() } }
                    server.accept().use { socket ->
                        activeCancel.set {
                            runCatching { server.close() }
                            runCatching { socket.close() }
                        }
                        val payload = readFrame(socket.inputStream)
                        val decoded = decodeProjectsPayload(payload, json)
                        // Acknowledge only after decoding and validating all projects.
                        writeAck(socket.outputStream)
                        decoded
                    }
                }
            }
            Result.success(models)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Bluetooth transfer cancelled", error)
            }
            Result.failure(error)
        } finally {
            activeCancel.set(null)
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun sendCatalog(deviceAddress: String, model: CatalogTransferModel): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                check(hasBluetoothPermission()) { "Bluetooth permission required" }
                model.validate().getOrThrow()
                withTimeout(SOCKET_TIMEOUT_MS.toLong()) {
                    val adapter = BluetoothAdapter.getDefaultAdapter()
                        ?: error("Bluetooth is not available on this device")
                    val device = adapter.getRemoteDevice(deviceAddress)
                    adapter.cancelDiscovery()
                    device.createRfcommSocketToServiceRecord(SERVICE_UUID).use { socket ->
                        activeCancel.set { runCatching { socket.close() } }
                        socket.connect()
                        writeFrame(
                            socket.outputStream,
                            json.encodeToString(CatalogTransferModel.serializer(), model)
                        )
                        readAck(socket.inputStream)
                        activeCancel.compareAndSet(activeCancel.get(), null)
                    }
                }
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("Bluetooth catalog transfer cancelled", error)
                }
                Result.failure(error)
            } finally {
                activeCancel.set(null)
            }
        }

    @SuppressLint("MissingPermission")
    suspend fun receiveCatalog(): Result<CatalogTransferModel> = withContext(Dispatchers.IO) {
        try {
            check(hasBluetoothPermission()) { "Bluetooth permission required" }
            val model = withTimeout(SOCKET_TIMEOUT_MS.toLong()) {
                val adapter = BluetoothAdapter.getDefaultAdapter()
                    ?: error("Bluetooth is not available on this device")
                adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID).use { server ->
                    activeCancel.set { runCatching { server.close() } }
                    server.accept().use { socket ->
                        activeCancel.set {
                            runCatching { server.close() }
                            runCatching { socket.close() }
                        }
                        val payload = readFrame(socket.inputStream)
                        val decoded = json.decodeFromString(CatalogTransferModel.serializer(), payload)
                        decoded.validate().getOrThrow()
                        writeAck(socket.outputStream)
                        decoded
                    }
                }
            }
            Result.success(model)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Bluetooth catalog receive cancelled", error)
            }
            Result.failure(error)
        } finally {
            activeCancel.set(null)
        }
    }

    fun cancelActiveTransfer() {
        activeCancel.getAndSet(null)?.invoke()
    }

    private fun hasBluetoothPermission(): Boolean {
        val permissions = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            listOf(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
        }
        return permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun writeFrame(output: java.io.OutputStream, payload: String) {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_FRAME_BYTES) { "Transfer is too large" }
        DataOutputStream(output).apply {
            writeInt(bytes.size)
            write(bytes)
            flush()
        }
    }

    private fun readFrame(input: java.io.InputStream): String {
        val stream = DataInputStream(input)
        val length = stream.readInt()
        require(length in 1..MAX_FRAME_BYTES) { "Invalid transfer frame" }
        val bytes = ByteArray(length)
        stream.readFully(bytes)
        return bytes.toString(Charsets.UTF_8)
    }

    private fun writeAck(output: java.io.OutputStream) {
        output.write(ACK_BYTE)
        output.flush()
    }

    /**
     * Blocks until the receiver's single ACK byte arrives, confirming the
     * frame was fully read on the other end. Throws a clear message instead
     * of letting a bare "read return: -1" (socket closed without an ACK)
     * surface to the UI.
     */
    private fun readAck(input: java.io.InputStream) {
        val ack = input.read()
        check(ack == ACK_BYTE) { "Transfer was not confirmed by the receiving device" }
    }

    companion object {
        private const val SERVICE_NAME = "Near Expiry Project Sync"
        private const val SOCKET_TIMEOUT_MS = 120_000
        private const val MAX_FRAME_BYTES = 50 * 1024 * 1024
        private const val ACK_BYTE = 0x06 // ASCII ACK
        private val SERVICE_UUID: UUID = UUID.fromString("7d7c9e1e-8b5b-4cb6-9d2f-76d4bb2c2a01")

        internal fun decodeProjectsPayload(
            payload: String,
            json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        ): List<ProjectTransferModel> {
            val protocol = runCatching {
                json.parseToJsonElement(payload).jsonObject["protocol"]?.jsonPrimitive?.content
            }.getOrNull()
            return if (protocol == ProjectBatchTransferModel.PROTOCOL) {
                val batch = json.decodeFromString(ProjectBatchTransferModel.serializer(), payload)
                batch.validate().getOrThrow().projects
            } else {
                val single = json.decodeFromString(ProjectTransferModel.serializer(), payload)
                listOf(single.validate().getOrThrow())
            }
        }
    }
}
