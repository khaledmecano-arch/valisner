package com.example.plevolocal

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.text.SimpleDateFormat
import java.util.*

private fun u16(s: String): UUID = UUID.fromString("0000$s-0000-1000-8000-00805f9b34fb")
private val SVC = u16("fe20")     // service principal Plevo
private val CMD = u16("fe22")     // canal commandes + notifications
private val CCCD = u16("2902")

private fun ByteArray.hex() = joinToString(" ") { "%02X".format(it) }

@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var map: MapView
    private lateinit var status: TextView
    private lateinit var prox: TextView
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var chkAlert: CheckBox
    private lateinit var chkShort: CheckBox
    private lateinit var listAdapter: ArrayAdapter<String>

    private val found = LinkedHashMap<String, BluetoothDevice>()
    private val labels = ArrayList<String>()
    private var gatt: BluetoothGatt? = null
    private var cmdChar: BluetoothGattCharacteristic? = null
    private val notifQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private var userDisconnect = false
    private var connected = false
    private var rssiAvg = Double.NaN
    private var farAlerted = false
    private var lastLoc: Location? = null
    private var tick = 0

    private val locListener = object : LocationListener {
        override fun onLocationChanged(l: Location) { lastLoc = l }
        @Deprecated("old API") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = getSharedPreferences("plevo", Context.MODE_PRIVATE)
        Configuration.getInstance().load(this, prefs)
        Configuration.getInstance().userAgentValue = packageName
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status); prox = findViewById(R.id.prox)
        logView = findViewById(R.id.log); scroll = findViewById(R.id.scroll)
        chkAlert = findViewById(R.id.chkAlert); chkShort = findViewById(R.id.chkShort)
        map = findViewById(R.id.map)
        map.setTileSource(TileSourceFactory.MAPNIK); map.setMultiTouchControls(true)
        map.controller.setZoom(16.0)
        listAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        val list = findViewById<ListView>(R.id.list); list.adapter = listAdapter
        list.setOnItemClickListener { _, _, i, _ -> connect(found.values.elementAt(i)) }

        findViewById<Button>(R.id.btnScan).setOnClickListener { startScan() }
        findViewById<Button>(R.id.btnDisc).setOnClickListener { disconnect() }
        findViewById<Button>(R.id.btnLock).setOnClickListener { send(1, 1) }
        findViewById<Button>(R.id.btnUnlock).setOnClickListener { send(1, 0) }
        findViewById<Button>(R.id.btnState).setOnClickListener { send(1, 3) }
        findViewById<Button>(R.id.btnScale).setOnClickListener { send(2, 0) }
        findViewById<Button>(R.id.btnRaw).setOnClickListener {
            val t = findViewById<EditText>(R.id.raw).text.toString().trim()
            try {
                send(*t.split(Regex("[\\s,]+")).filter { it.isNotEmpty() }.map { it.toInt(16) }.toIntArray())
            } catch (e: Exception) { log("Hex invalide") }
        }
        showSaved()
        ensurePerms()
        startLocation()
        handler.post(ticker)
    }

    override fun onResume() { super.onResume(); map.onResume() }
    override fun onPause() { super.onPause(); map.onPause() }
    override fun onDestroy() { super.onDestroy(); handler.removeCallbacks(ticker); disconnect() }

    // ---------- permissions / position ----------
    private fun ensurePerms(): Boolean {
        val p = ArrayList<String>()
        p.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) {
            p.add(Manifest.permission.BLUETOOTH_SCAN); p.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        val missing = p.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) { ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1); return false }
        return true
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(c, p, r); startLocation()
    }

    private fun startLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        for (prov in listOf("gps", "network")) {
            try { lm.requestLocationUpdates(prov, 10000L, 5f, locListener, Looper.getMainLooper()) } catch (e: Exception) {}
        }
        if (lastLoc == null) {
            lastLoc = listOf("gps", "network", "passive").mapNotNull {
                try { lm.getLastKnownLocation(it) } catch (e: Exception) { null }
            }.maxByOrNull { it.time }
        }
    }

    private fun savePosition() {
        val l = lastLoc ?: return
        prefs.edit().putFloat("lat", l.latitude.toFloat()).putFloat("lon", l.longitude.toFloat())
            .putLong("t", System.currentTimeMillis()).apply()
        showSaved()
    }

    private fun showSaved() {
        if (!prefs.contains("lat")) return
        val p = GeoPoint(prefs.getFloat("lat", 0f).toDouble(), prefs.getFloat("lon", 0f).toDouble())
        val m = Marker(map)
        m.position = p
        m.title = "Dernière position : " + SimpleDateFormat("dd/MM HH:mm", Locale.FRANCE).format(Date(prefs.getLong("t", 0)))
        map.overlays.clear(); map.overlays.add(m)
        map.controller.setCenter(p); map.invalidate()
    }

    // ---------- scan / connexion ----------
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            val d = r.device; val label = "${d.name ?: "?"}  ${d.address}  ${r.rssi} dBm"
            runOnUiThread {
                if (found.containsKey(d.address)) {
                    labels[found.keys.indexOf(d.address)] = label
                } else { found[d.address] = d; labels.add(label) }
                listAdapter.notifyDataSetChanged()
            }
        }
    }

    private fun startScan() {
        if (!ensurePerms()) return
        val sc = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeScanner
        if (sc == null) { log("Bluetooth désactivé ?"); return }
        found.clear(); labels.clear(); listAdapter.notifyDataSetChanged()
        sc.startScan(scanCb); log("Scan 8 s…")
        handler.postDelayed({ sc.stopScan(scanCb) }, 8000)
    }

    private fun connect(d: BluetoothDevice) {
        userDisconnect = false; rssiAvg = Double.NaN
        status.text = "Connexion à ${d.address}…"
        gatt = d.connectGatt(this, false, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    private fun disconnect() {
        userDisconnect = true
        gatt?.disconnect(); gatt?.close(); gatt = null; cmdChar = null; connected = false
        status.text = "Déconnecté"
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, ns: Int) {
            runOnUiThread {
                if (ns == BluetoothProfile.STATE_CONNECTED) {
                    connected = true; farAlerted = false
                    status.text = "Connecté (${g.device.address})"; log("Connecté, découverte services…")
                    g.discoverServices()
                } else if (ns == BluetoothProfile.STATE_DISCONNECTED) {
                    connected = false
                    if (!userDisconnect) {
                        status.text = "Connexion perdue — reconnexion auto"
                        savePosition(); log("Connexion perdue (code $st), position enregistrée")
                        if (chkAlert.isChecked) alarm()
                        g.connect()
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            runOnUiThread {
                for (s in g.services) {
                    log("SVC ${s.uuid}")
                    for (c in s.characteristics) log("  CHR ${c.uuid} props=0x${Integer.toHexString(c.properties)}")
                }
                val svc = g.getService(SVC)
                if (svc == null) { log("Service fe20 introuvable"); return@runOnUiThread }
                cmdChar = svc.getCharacteristic(CMD)
                for (c in svc.characteristics) {
                    if (c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                                BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) notifQueue.add(c)
                }
                nextNotif(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) {
            runOnUiThread { nextNotif(g) }
        }

        @Deprecated("old API")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value ?: return
            runOnUiThread { log("← ${c.uuid.toString().substring(4, 8)}: ${v.hex()}  ${parse(c.uuid, v)}") }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, st: Int) {
            runOnUiThread { updateProximity(rssi) }
        }
    }

    private fun nextNotif(g: BluetoothGatt) {
        val c = notifQueue.poll()
        if (c == null) { log("Prêt."); return }
        g.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(CCCD)
        if (d == null) { nextNotif(g); return }
        d.value = if (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        g.writeDescriptor(d)
    }

    // ---------- commandes ----------
    private fun send(vararg bytes: Int) {
        val g = gatt; val c = cmdChar
        if (g == null || c == null) { log("Non connecté"); return }
        val len = if (chkShort.isChecked) 8 else 17
        val frame = ByteArray(maxOf(len, bytes.size))
        bytes.forEachIndexed { i, v -> frame[i] = v.toByte() }
        c.writeType = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        c.value = frame
        log("→ ${frame.hex()}")
        g.writeCharacteristic(c)
    }

    private fun parse(id: UUID, v: ByteArray): String {
        if (id != CMD || (v.size != 8 && v.size != 17)) return ""
        val b1 = v[1].toInt() and 255
        return when (v[0].toInt()) {
            1 -> when (b1) { 0 -> "[déverrouillée]"; 1, 2, 3 -> "[verrouillée, code $b1]"; else -> "[état $b1]" }
            2 -> if (b1 == 1) "[poids brut=${((v[2].toInt() and 255) shl 8) or (v[3].toInt() and 255)}]" else ""
            else -> ""
        }
    }

    // ---------- proximité ----------
    private fun updateProximity(rssi: Int) {
        rssiAvg = if (rssiAvg.isNaN()) rssi.toDouble() else 0.7 * rssiAvg + 0.3 * rssi
        val lvl = when { rssiAvg > -60 -> "Tout près"; rssiAvg > -75 -> "Proche"; rssiAvg > -85 -> "Loin"; else -> "Très loin" }
        prox.text = "Proximité : $lvl (${rssiAvg.toInt()} dBm)"
        if (rssiAvg < -85 && !farAlerted && chkAlert.isChecked) { farAlerted = true; alarm() }
        if (rssiAvg > -80) farAlerted = false
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (connected) {
                gatt?.readRemoteRssi()
                if (++tick % 15 == 0) savePosition()
            }
            handler.postDelayed(this, 1000)
        }
    }

    private fun alarm() {
        try {
            val v = getSystemService(Vibrator::class.java)
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(800, VibrationEffect.DEFAULT_AMPLITUDE))
            else @Suppress("DEPRECATION") v.vibrate(800)
            RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)).play()
        } catch (e: Exception) {}
    }

    private fun log(s: String) {
        logView.append(s + "\n"); scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
