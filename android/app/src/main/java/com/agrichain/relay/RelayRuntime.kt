package com.agrichain.relay

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.agrichain.net.LedgerDiscovery
import com.agrichain.net.LedgerSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Process-wide v3 relay. RelayService owns the lifetime; activities only read
 * the snapshot and originate messages. All network and radio work happens on
 * [scope], never on the UI thread.
 */
object RelayRuntime {

    private const val TAG = "AgriMesh"
    private const val PREFS = "agrichain_v3_runtime"
    private const val KEY_STATE = "state"
    private const val MAX_QUEUED_SMS = 64

    private val _status = MutableStateFlow("stopped")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _lastNotice = MutableStateFlow<String?>(null)
    val lastNotice: StateFlow<String?> = _lastNotice.asStateFlow()

    private val _logs = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val logs: SharedFlow<String> = _logs.asSharedFlow()

    @Volatile
    var core: RelayCore? = null
        private set

    @Volatile
    var identity: V3Identity? = null
        private set

    @Volatile
    var wifi: WifiTransport? = null
        private set

    @Volatile
    var sms: SmsTransport? = null
        private set

    @Volatile
    var ble: BleTransport? = null
        private set

    @Volatile
    var lora: LoRaTransport? = null
        private set

    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableListOf<Job>()
    private var gatewayClient: V3LedgerClient? = null
    private val smsRoutes = HashMap<String, String>()

    private data class QueuedSms(val envelope: ByteArray, val phone: String)

    private val pendingSms = ArrayDeque<QueuedSms>()
    private val pendingSmsLock = Any()

    @Synchronized
    fun start(context: Context): String? {
        if (core != null) return null
        appContext = context.applicationContext
        val settings = V3Settings(appContext)
        _status.value = "starting"
        val previousBase = settings.baseUrl(appContext)
        val previousPin = settings.ledgerPubkey

        // Discovery is blocking (saved -> USB -> emulator -> LAN UDP) and this
        // runs on RelayService's worker thread, never on the UI thread. Do not
        // persist the candidate until we know it is the ledger we trust.
        val detected = runCatching {
            LedgerDiscovery.discover(
                appContext,
                onLog = { message -> Log.i(TAG, message) },
                persist = false,
            )
        }.onFailure { error ->
            Log.w(TAG, "relay: ledger discovery failed: ${error.message}")
        }.getOrNull()
        if (detected == null) {
            Log.w(TAG, "relay: ledger auto-detect found nothing; using stored host")
        } else if (detected == previousBase || previousPin == null) {
            runCatching { LedgerSettings.setBaseUrl(appContext, detected) }
                .onFailure { error -> Log.w(TAG, "relay: ledger save failed: ${error.message}") }
            Log.i(TAG, "relay: ledger auto-detected $detected")
        } else {
            // A pin is trust-on-first-use, not a host preference. Follow a new
            // host only when it serves the same ledger, otherwise a stray LAN
            // responder could silently move the phone to another ledger.
            val info = runCatching { V3Registration.ledgerInfo(detected) }.getOrNull()
            val key = info?.optString("pubkey", "").orEmpty()
            if (key == previousPin) {
                runCatching { LedgerSettings.setBaseUrl(appContext, detected) }
                    .onFailure { error -> Log.w(TAG, "relay: ledger save failed: ${error.message}") }
                Log.i(TAG, "relay: ledger auto-detected $detected (same pin)")
            } else {
                Log.w(TAG, "relay: $detected is not the pinned ledger; keeping $previousBase")
            }
        }

        val baseUrl = settings.baseUrl(appContext)
        val pin = settings.ledgerPubkey ?: runCatching {
            settings.fetchAndPinLedgerKey(appContext)
        }.getOrElse { error ->
            val message = "ledger key unavailable: ${error.message}"
            _status.value = message
            Log.w(TAG, "relay: $message")
            return message
        }

        val signer = runCatching { V3Identity.loadOrCreate(appContext) }.getOrElse { error ->
            val message = "identity failed: ${error.message}"
            _status.value = message
            Log.e(TAG, "relay: $message")
            return message
        }
        identity = signer

        val caps = settings.caps or V3Settings.CAP_BLE or
            (if (settings.gatewayEnabled) V3Settings.CAP_GATEWAY else 0) or
            (if (settings.smsEnabled || settings.smsGatewayMode) V3Settings.CAP_SMS else 0) or
            (if (settings.loraEnabled) V3Settings.CAP_LORA else 0)
        val config = RelayConfig(
            nick = settings.nick.ifBlank { "phone" },
            caps = caps,
            meshTtl = settings.meshTtl,
            smsEnabled = settings.smsEnabled,
            smsGatewayNumber = settings.smsGateway.takeIf { it.isNotBlank() },
        )
        val relay = runCatching {
            RelayCore(
                signer = signer,
                config = config,
                ledgerPubkey = V3Codec.hex(pin),
                scope = scope,
            )
        }.getOrElse { error ->
            val message = "relay init failed: ${error.message}"
            _status.value = message
            Log.e(TAG, "relay: $message")
            return message
        }

        runCatching {
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_STATE, null)
                ?.let { relay.importJson(it) }
        }.onFailure { Log.w(TAG, "relay: state import failed: ${it.message}") }

        val wifiTransport = WifiTransport(appContext, signer)
        relay.attach(wifiTransport)
        wifi = wifiTransport
        core = relay

        if (settings.smsEnabled || settings.smsGatewayMode) {
            val smsTransport = SmsTransport(
                context = appContext,
                scope = scope,
                gatewayNumber = { V3Settings(appContext).smsGateway.takeIf { it.isNotBlank() } },
                gatewayMode = { V3Settings(appContext).smsGatewayMode },
            )
            relay.attach(smsTransport)
            relay.smsFallback = { number, envelope -> smsTransport.sendEnvelopeTo(number, envelope) }
            sms = smsTransport
        }

        // BLE is always attached next to Wi-Fi; RelayCore fans out through both.
        val bleTransport = BleTransport(appContext, signer.actorId) {
            V3Settings(appContext).bleEnabled
        }
        relay.attach(bleTransport)
        ble = bleTransport

        if (settings.loraEnabled) {
            val loraTransport = LoRaTransport(appContext, scope) {
                V3Settings(appContext).loraEnabled
            }
            relay.attach(loraTransport)
            lora = loraTransport
        }

        Log.i(
            TAG,
            "relay: Wi-Fi mesh and BLE mesh are both attached; " +
                "transports=${relay.snapshot().transports.map { it.id }}",
        )

        jobs += scope.launch {
            runCatching { relay.start() }
                .onFailure { Log.e(TAG, "relay: transport start failed: ${it.message}") }
        }
        jobs += scope.launch { tickLoop(relay) }
        val client = HttpV3LedgerClient(baseUrl)
        gatewayClient = client
        jobs += scope.launch { gatewayLoop(relay, client) }
        jobs += scope.launch { ledgerDiscoveryLoop(appContext, client) }
        jobs += scope.launch { eventLoop(relay) }
        drainQueuedSms()

        _status.value = "running"
        Log.i(TAG, "relay: running as ${signer.actorHex} via $baseUrl")
        return null
    }

    @Synchronized
    fun stop() {
        val relay = core ?: return
        persist(relay)
        jobs.forEach { it.cancel() }
        jobs.clear()
        scope.launch { runCatching { relay.stop() } }
        core = null
        wifi = null
        sms = null
        ble = null
        lora = null
        gatewayClient = null
        synchronized(smsRoutes) { smsRoutes.clear() }
        _status.value = "stopped"
        Log.i(TAG, "relay: stopped")
    }

    fun snapshot(): RelaySnapshot {
        val relay = core
        if (relay != null) return relay.snapshot()
        return RelaySnapshot(
            me = identity?.actorHex ?: "",
            peers = emptyList(),
            pendingCount = 0,
            pendingOwnCount = 0,
            prices = emptyList(),
            listings = emptyList(),
            lastReceipt = null,
            gatewayReachable = false,
            gatewayLastSeen = 0,
            transports = emptyList(),
        )
    }

    suspend fun originate(
        type: V3Type,
        body: V3Body,
        toId: ByteArray? = null,
    ): Originated? = core?.originate(type, body, toId, V3Settings(appContext).meshTtl)

    /**
     * Accept an inbound SMS even when the relay is still starting. Returns true
     * when the core was already available; false means it was queued and will
     * be replayed once [start] completes.
     */
    fun enqueueSms(context: Context, envelope: ByteArray, phone: String): Boolean {
        if (core != null) {
            scope.launch { onSmsEnvelope(envelope, phone) }
            return true
        }
        synchronized(pendingSmsLock) {
            if (pendingSms.size >= MAX_QUEUED_SMS) pendingSms.removeFirst()
            pendingSms.addLast(QueuedSms(envelope.copyOf(), phone))
        }
        // A concurrent start() may have installed the core and drained just
        // before the enqueue; try again so the message is not stranded.
        if (core != null) {
            drainQueuedSms()
            return true
        }
        startService(context)
        return false
    }

    private fun drainQueuedSms() {
        val queued = synchronized(pendingSmsLock) {
            pendingSms.toList().also { pendingSms.clear() }
        }
        for (item in queued) {
            scope.launch { onSmsEnvelope(item.envelope, item.phone) }
        }
    }

    /**
     * Inbound SMS from [SmsReceiver]. The phone number becomes the link id so a
     * RECEIPT can be sent back to the same handset.
     */
    suspend fun onSmsEnvelope(envelope: ByteArray, phone: String): RelayOutcome? {
        val relay = core ?: return null
        val msg = runCatching {
            V3Codec.decode(V3Codec.decodeEnvelope(envelope).second)
        }.getOrNull() ?: return null
        val msgId = V3Codec.hex(V3Codec.msgId(msg))
        synchronized(smsRoutes) { smsRoutes[msgId] = phone }
        sms?.notePeer(phone)
        return relay.onEnvelope(envelope, phone, "sms")
    }

    fun settings(context: Context): V3Settings = V3Settings(context)

    fun orderStore(context: Context): OrderStore = OrderStore(context)

    fun persist() {
        core?.let { persist(it) }
    }

    fun startService(context: Context) {
        val intent = Intent(context, RelayService::class.java)
        ContextCompat.startForegroundService(context, intent)
    }

    fun stopService(context: Context) {
        context.stopService(Intent(context, RelayService::class.java))
    }

    private fun persist(relay: RelayCore) {
        runCatching {
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_STATE, relay.exportJson())
                .apply()
        }.onFailure { Log.w(TAG, "relay: state save failed: ${it.message}") }
    }

    private suspend fun tickLoop(relay: RelayCore) {
        var ticks = 0
        while (true) {
            runCatching { relay.tick() }
                .onFailure { Log.w(TAG, "relay: tick failed: ${it.message}") }
            ticks += 1
            if (ticks % 6 == 0) persist(relay)
            delay(5_000)
        }
    }

    private suspend fun gatewayLoop(relay: RelayCore, client: V3LedgerClient) {
        runCatching { GatewayLoop(relay, client).run() }
            .onFailure { Log.w(TAG, "relay: gateway loop stopped: ${it.message}") }
    }

    /**
     * Keep the ledger host fresh without restarting the relay. The same HTTP
     * client is reused; only its base URL changes, so GatewayLoop keeps its
     * retry cadence while radios stay independent of the gateway.
     */
    private suspend fun ledgerDiscoveryLoop(context: Context, client: HttpV3LedgerClient) {
        val settings = V3Settings(context)
        while (true) {
            delay(25_000L)
            val found = runCatching {
                // Do not persist yet: an untrusted host must not become the
                // saved URL if this process dies before verification.
                LedgerDiscovery.discover(
                    context,
                    { message -> Log.i(TAG, message) },
                    persist = false,
                )
            }.onFailure { error ->
                Log.w(TAG, "relay: ledger re-discovery failed: ${error.message}")
            }.getOrNull() ?: continue
            val previous = client.baseUrl()
            if (found == previous) continue
            // A running RelayCore verifies with the key captured at start, so
            // only follow a host that serves the same pinned ledger.
            val info = runCatching { V3Registration.ledgerInfo(found) }.getOrNull()
            if (info == null) {
                Log.w(TAG, "relay: $found did not return ledger info; keeping $previous")
                continue
            }
            val key = info.optString("pubkey", "")
            val pinned = settings.ledgerPubkey
            if (key.length != 66 || (!pinned.isNullOrBlank() && key != pinned)) {
                Log.w(TAG, "relay: $found is a different ledger; keeping $previous")
                continue
            }
            val saved = runCatching { LedgerSettings.setBaseUrl(context, found) }
            if (saved.isFailure) {
                Log.w(TAG, "relay: ledger save failed: ${saved.exceptionOrNull()?.message}")
                continue
            }
            if (pinned == null) settings.ledgerPubkey = key
            client.setBaseUrl(found)
            Log.i(TAG, "relay: ledger auto-detected $found (was $previous)")
        }
    }

    private suspend fun eventLoop(relay: RelayCore) {
        val orders = OrderStore(appContext)
        relay.uiEvents.collect { event ->
            when (event) {
                is RelayEvent.Receipt -> {
                    if (event.receipt.rejected) {
                        orders.updateStatus(event.receipt.msgId, "rejected")
                    }
                    val phone = synchronized(smsRoutes) { smsRoutes.remove(event.receipt.msgId) }
                    val raw = event.raw
                    val transport = sms
                    if (phone != null && raw != null && transport != null) {
                        scope.launch {
                            transport.sendEnvelopeTo(phone, V3Codec.encodeEnvelope(raw, 7))
                        }
                    }
                }
                is RelayEvent.Notice -> {
                    val status = when (event.kind) {
                        2 -> "accepted"
                        3 -> "cancelled"
                        4 -> "delivered"
                        else -> null
                    }
                    if (status != null) {
                        orders.updateStatus(event.refId, status)
                    }
                    _lastNotice.value = noticeText(event)
                }
                is RelayEvent.DirectedMessage -> {
                    if (event.type == V3Type.ORDER) {
                        rememberIncomingOrder(event, relay, orders)
                    }
                }
                is RelayEvent.Peer -> Unit
            }
        }
    }

    private fun rememberIncomingOrder(
        event: RelayEvent.DirectedMessage,
        relay: RelayCore,
        orders: OrderStore,
    ) {
        val body = runCatching { V3Bodies.parse(V3Type.ORDER, V3Codec.decode(event.raw).body) }
            .getOrNull() as? V3Body.Order ?: return
        val listingId = V3Codec.hex(body.listingId)
        val listing = relay.listingCaches().firstOrNull { it.listingId == listingId }
        orders.save(
            LocalOrder(
                orderId = event.msgId,
                listingId = listingId,
                sellerId = relay.me,
                buyerId = event.fromId,
                crop = listing?.crop ?: 0,
                qtyKg = body.qtyKg,
                bidPaise = body.bidPaise,
                region = listing?.region ?: 0,
                createdAt = System.currentTimeMillis(),
                status = "received",
            ),
        )
    }

    private fun noticeText(notice: RelayEvent.Notice): String = when (notice.kind) {
        1 -> "Order received by seller"
        2 -> "Order accepted: ${notice.qtyKg} kg at ${notice.pricePaise} paise/kg"
        3 -> "Order cancelled"
        4 -> "Delivery recorded"
        5 -> "Tamper alert on batch ${notice.refId.take(8)}"
        else -> "Ledger notice ${notice.kind}"
    }
}
