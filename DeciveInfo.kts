package com.example

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

// ============================================================
//  MODELOS DE DATOS
// ============================================================

data class Spec(val label: String, val value: String)

data class SpecGroup(val title: String, val items: List<Spec>, val note: String? = null)

data class SensorItem(
    val id: Int,
    val sensor: Sensor,
    val name: String,
    val vendor: String,
    val typeName: String,
    val unit: String,
    val powerMa: Float,
    val maxRange: Float,
    val resolution: Float,
    val minDelayUs: Int,
    val oneShot: Boolean,
)

/** Datos que no cambian mientras la app está abierta. */
data class StaticInfo(
    val title: String,
    val deviceType: String,
    val androidRelease: String,
    val sdkInt: Int,
    val securityPatch: String,
    val totalRamBytes: Long,
    val totalStorageBytes: Long,
    val cores: Int,
    val has64Bit: Boolean,
    val maxCpuMhz: Int?,
    val maxRefreshHz: Float,
    val screenShortPx: Int,
    val hardware: List<SpecGroup>,
    val system: List<SpecGroup>,
    val sensors: List<SensorItem>,
)

/** Datos que se refrescan cada pocos segundos. */
data class LiveInfo(
    val ramTotal: Long,
    val ramAvail: Long,
    val lowMemory: Boolean,
    val storageTotal: Long,
    val storageFree: Long,
    val batteryPct: Int,
    val batteryStatus: String,
    val batterySource: String,
    val batteryHealthCode: Int,
    val batteryHealth: String,
    val batteryTempC: Float?,
    val batteryVoltageMv: Int?,
    val batteryTech: String?,
    val batteryCycles: Int?,
    val batterySoh: Int?,
    val networkSummary: String,
    val networkSpecs: List<Spec>,
    val uptimeMs: Long,
)

enum class Level { GOOD, WARN, BAD, UNKNOWN }

data class Check(
    val title: String,
    val detail: String,
    val points: Int,
    val max: Int,
    val level: Level,
    val tip: String?,
)

data class Verdict(
    val score: Int,
    val level: Level,
    val label: String,
    val tier: String,
    val summary: String,
    val checks: List<Check>,
)

// ============================================================
//  LECTURA DEL DISPOSITIVO
// ============================================================

object DeviceInspector {

    private const val GIB = 1024.0 * 1024.0 * 1024.0
    private const val GB = 1_000_000_000.0
    private const val NOT_EXPOSED = "No expuesto por el sistema"

    private inline fun <T> safe(default: T, block: () -> T): T =
        try {
            block()
        } catch (t: Throwable) {
            default
        }

    // ---------- Formato ----------

    fun f1(v: Double): String = String.format(Locale.getDefault(), "%.1f", v)

    fun f2(v: Double): String = String.format(Locale.getDefault(), "%.2f", v)

    private fun f0(v: Double): String = String.format(Locale.getDefault(), "%.0f", v)

    /** RAM: el sistema la reporta en base 1024. */
    fun gibText(bytes: Long): String = "${f1(bytes / GIB)} GB"

    /** Almacenamiento: Android lo muestra en base 1000. */
    fun gbText(bytes: Long): String = "${f1(bytes / GB)} GB"

    fun uptimeText(ms: Long): String {
        val totalMin = ms / 60_000
        val d = totalMin / (60 * 24)
        val h = (totalMin / 60) % 24
        val m = totalMin % 60
        return when {
            d > 0 -> "$d d $h h $m min"
            h > 0 -> "$h h $m min"
            else -> "$m min"
        }
    }

    fun ramMarketingGb(totalBytes: Long): Int {
        val gib = totalBytes / GIB
        val options = intArrayOf(1, 2, 3, 4, 6, 8, 10, 12, 16, 18, 24, 32)
        return options.firstOrNull { it >= gib - 0.05 } ?: gib.roundToInt()
    }

    fun storageMarketingGb(totalBytes: Long): Int {
        val gb = totalBytes / GB
        var v = 16
        while (v < gb && v < 4096) v *= 2
        return v
    }

    private fun nz(s: String?): String = if (s.isNullOrBlank()) NOT_EXPOSED else s

    private fun prettyBrand(m: String): String =
        if (m.isNotEmpty() && m == m.lowercase()) {
            m.replaceFirstChar { it.titlecase(Locale.getDefault()) }
        } else {
            m
        }

    private fun patchAgeMonths(patch: String?): Int? {
        if (patch.isNullOrBlank()) return null
        val parts = patch.split("-")
        val y = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val m = parts.getOrNull(1)?.toIntOrNull() ?: return null
        val now = Calendar.getInstance()
        val diff = (now.get(Calendar.YEAR) * 12 + now.get(Calendar.MONTH) + 1) - (y * 12 + m)
        return max(diff, 0)
    }

    private fun ageText(months: Int): String =
        when {
            months <= 0 -> "este mes"
            months == 1 -> "hace 1 mes"
            months < 12 -> "hace $months meses"
            else -> {
                val y = months / 12
                val m = months % 12
                val years = if (y == 1) "1 año" else "$y años"
                if (m == 0) "hace $years" else "hace $years y $m ${if (m == 1) "mes" else "meses"}"
            }
        }

    // ---------- Sensores ----------

    private fun sensorTypeName(s: Sensor): String =
        when (s.type) {
            Sensor.TYPE_ACCELEROMETER -> "Acelerómetro"
            Sensor.TYPE_ACCELEROMETER_UNCALIBRATED -> "Acelerómetro sin calibrar"
            Sensor.TYPE_MAGNETIC_FIELD -> "Magnetómetro"
            Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> "Magnetómetro sin calibrar"
            Sensor.TYPE_GYROSCOPE -> "Giroscopio"
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> "Giroscopio sin calibrar"
            Sensor.TYPE_LIGHT -> "Luz ambiental"
            Sensor.TYPE_PRESSURE -> "Barómetro"
            Sensor.TYPE_PROXIMITY -> "Proximidad"
            Sensor.TYPE_GRAVITY -> "Gravedad"
            Sensor.TYPE_LINEAR_ACCELERATION -> "Aceleración lineal"
            Sensor.TYPE_ROTATION_VECTOR -> "Vector de rotación"
            Sensor.TYPE_GAME_ROTATION_VECTOR -> "Rotación para juegos"
            Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> "Rotación geomagnética"
            Sensor.TYPE_RELATIVE_HUMIDITY -> "Humedad relativa"
            Sensor.TYPE_AMBIENT_TEMPERATURE -> "Temperatura ambiente"
            Sensor.TYPE_SIGNIFICANT_MOTION -> "Movimiento significativo"
            Sensor.TYPE_STEP_DETECTOR -> "Detector de pasos"
            Sensor.TYPE_STEP_COUNTER -> "Contador de pasos"
            Sensor.TYPE_HEART_RATE -> "Ritmo cardíaco"
            else -> {
                val raw = s.stringType.orEmpty().substringAfterLast('.').replace('_', ' ')
                if (raw.isBlank()) {
                    "Sensor tipo ${s.type}"
                } else {
                    raw.replaceFirstChar { it.titlecase(Locale.getDefault()) }
                }
            }
        }

    private fun sensorUnit(type: Int): String =
        when (type) {
            Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GRAVITY,
            Sensor.TYPE_LINEAR_ACCELERATION -> "m/s²"
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> "rad/s"
            Sensor.TYPE_MAGNETIC_FIELD,
            Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> "µT"
            Sensor.TYPE_LIGHT -> "lx"
            Sensor.TYPE_PRESSURE -> "hPa"
            Sensor.TYPE_PROXIMITY -> "cm"
            Sensor.TYPE_RELATIVE_HUMIDITY -> "%"
            Sensor.TYPE_AMBIENT_TEMPERATURE -> "°C"
            Sensor.TYPE_HEART_RATE -> "lpm"
            else -> ""
        }

    // ---------- Cámaras ----------

    private fun describeCameras(ctx: Context): List<Spec> {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val out = mutableListOf<Spec>()
        var back = 0
        var front = 0
        var other = 0
        for (id in cm.cameraIdList) {
            try {
                val c = cm.getCameraCharacteristics(id)
                val facing = c.get(CameraCharacteristics.LENS_FACING)
                val name = when (facing) {
                    CameraCharacteristics.LENS_FACING_BACK -> {
                        back += 1
                        "Trasera $back"
                    }
                    CameraCharacteristics.LENS_FACING_FRONT -> {
                        front += 1
                        "Frontal $front"
                    }
                    else -> {
                        other += 1
                        "Externa $other"
                    }
                }
                val size = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                val aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
                val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                val parts = mutableListOf<String>()
                if (size != null) {
                    parts += "${f1(size.width.toLong() * size.height / 1_000_000.0)} MP"
                }
                if (aperture != null) parts += "f/${f1(aperture.toDouble())}"
                if (focal != null) parts += "${f1(focal.toDouble())} mm"
                out += Spec(name, parts.joinToString(", ").ifBlank { "Sin datos" })
            } catch (t: Throwable) {
                // Se omite esta cámara y se sigue con la siguiente.
            }
        }
        if (out.isEmpty()) out += Spec("Cámaras", "No se detectaron cámaras")
        return out
    }

    // ---------- Datos estáticos ----------

    @Suppress("DEPRECATION")
    fun collectStatic(ctx: Context): StaticInfo {
        val pm = ctx.packageManager
        val dm = ctx.resources.displayMetrics
        val cfg = ctx.resources.configuration

        // Identidad
        val brand = prettyBrand(Build.MANUFACTURER.orEmpty())
        val model = Build.MODEL.orEmpty()
        val title = when {
            model.isBlank() -> brand.ifBlank { "Dispositivo Android" }
            model.startsWith(brand, ignoreCase = true) -> model
            else -> "$brand $model".trim()
        }

        val swDp = cfg.smallestScreenWidthDp
        val telephony = pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        val foldable = pm.hasSystemFeature("android.hardware.sensor.hinge_angle")
        val deviceType = when {
            pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) -> "Televisor"
            pm.hasSystemFeature(PackageManager.FEATURE_WATCH) -> "Reloj"
            pm.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE) -> "Sistema de auto"
            foldable -> "Teléfono plegable"
            swDp >= 600 -> if (telephony) "Tableta con red móvil" else "Tableta"
            telephony -> "Teléfono"
            else -> "Dispositivo Android sin telefonía"
        }

        // Android
        val release = Build.VERSION.RELEASE.orEmpty()
        val sdk = Build.VERSION.SDK_INT
        val patch = safe("") { Build.VERSION.SECURITY_PATCH.orEmpty() }
        val patchMonths = patchAgeMonths(patch)
        val patchText = if (patch.isBlank()) {
            NOT_EXPOSED
        } else if (patchMonths != null) {
            "$patch (${ageText(patchMonths)})"
        } else {
            patch
        }
        val kernel = safe("") { System.getProperty("os.version").orEmpty() }

        // Memoria y almacenamiento
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val totalRam = mi.totalMem
        val totalStorage = safe(0L) { StatFs(Environment.getDataDirectory().path).totalBytes }

        // Procesador
        val cpuDirCount = safe(0) {
            File("/sys/devices/system/cpu")
                .listFiles { f -> f.isDirectory && f.name.matches(Regex("cpu[0-9]+")) }
                ?.size ?: 0
        }
        val cores = max(Runtime.getRuntime().availableProcessors(), cpuDirCount)
        val freqsKhz = safe(emptyList<Int>()) {
            (0 until cores).mapNotNull { i ->
                try {
                    File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                        .readText()
                        .trim()
                        .toIntOrNull()
                } catch (t: Throwable) {
                    null
                }
            }
        }
        val maxCpuMhz = freqsKhz.maxOrNull()?.div(1000)
        val freqText = if (freqsKhz.isEmpty()) {
            NOT_EXPOSED
        } else {
            freqsKhz.groupingBy { it }.eachCount().entries
                .sortedByDescending { it.key }
                .joinToString(" + ") { "${it.value}× ${f1(it.key / 1_000_000.0)} GHz" }
        }
        val abis = Build.SUPPORTED_ABIS.joinToString(", ")
        val has64 = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        val soc = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Build.SOC_MANUFACTURER, Build.SOC_MODEL)
                .filter { !it.isNullOrBlank() && !it.equals(Build.UNKNOWN, ignoreCase = true) }
                .joinToString(" ")
        } else {
            ""
        }

        // Gráficos
        val glEs = safe("") { am.deviceConfigurationInfo.glEsVersion.orEmpty() }
        val vulkan = safe("") {
            val v = pm.systemAvailableFeatures
                .firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }
                ?.version
            if (v != null) "${v shr 22}.${(v shr 12) and 0x3FF}" else ""
        }

        // Pantalla
        val display = safe<Display?>(null) {
            (ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .getDisplay(Display.DEFAULT_DISPLAY)
        }
        var wPx = dm.widthPixels
        var hPx = dm.heightPixels
        safe(Unit) {
            if (Build.VERSION.SDK_INT >= 30) {
                val b = (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                    .maximumWindowMetrics.bounds
                wPx = b.width()
                hPx = b.height()
            } else if (display != null) {
                val real = DisplayMetrics()
                display.getRealMetrics(real)
                wPx = real.widthPixels
                hPx = real.heightPixels
            }
            Unit
        }
        val longPx = max(wPx, hPx)
        val shortPx = min(wPx, hPx)
        val inches = if (dm.xdpi > 50f && dm.ydpi > 50f) {
            val wi = wPx / dm.xdpi
            val hi = hPx / dm.ydpi
            sqrt((wi * wi + hi * hi).toDouble())
        } else {
            0.0
        }
        val curHz = display?.refreshRate ?: 60f
        val maxHz = safe(curHz) { display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: curHz }
        val wDp = (shortPx / dm.density).roundToInt()
        val hDp = (longPx / dm.density).roundToInt()

        // Cámaras y sensores
        val cameraSpecs = safe(listOf(Spec("Cámaras", NOT_EXPOSED))) { describeCameras(ctx) }
        val sensors = safe(emptyList<SensorItem>()) {
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            sm.getSensorList(Sensor.TYPE_ALL)
                .sortedBy { sensorTypeName(it) + " " + it.name }
                .mapIndexed { i, s ->
                    SensorItem(
                        id = i,
                        sensor = s,
                        name = s.name.orEmpty(),
                        vendor = s.vendor.orEmpty(),
                        typeName = sensorTypeName(s),
                        unit = sensorUnit(s.type),
                        powerMa = s.power,
                        maxRange = s.maximumRange,
                        resolution = s.resolution,
                        minDelayUs = s.minDelay,
                        oneShot = s.reportingMode == Sensor.REPORTING_MODE_ONE_SHOT,
                    )
                }
        }

        val archText = if (has64) abis else "$abis (sin 64 bits)"

        val hardware = listOf(
            SpecGroup(
                "Procesador",
                listOf(
                    Spec("SoC", nz(soc)),
                    Spec("Plataforma", nz(Build.HARDWARE)),
                    Spec("Núcleos", "$cores"),
                    Spec("Frecuencia máxima", freqText),
                    Spec("Arquitectura", archText),
                ),
            ),
            SpecGroup(
                "Gráficos",
                listOf(
                    Spec("OpenGL ES", nz(glEs)),
                    Spec("Vulkan", if (vulkan.isBlank()) "No compatible" else vulkan),
                ),
            ),
            SpecGroup(
                "Pantalla",
                listOf(
                    Spec("Resolución", "$longPx × $shortPx px"),
                    Spec("Densidad", "${dm.densityDpi} dpi, $hDp × $wDp dp"),
                    Spec("Tamaño aproximado", if (inches > 0) "${f1(inches)} pulgadas" else NOT_EXPOSED),
                    Spec(
                        "Frecuencia de actualización",
                        "${f0(curHz.toDouble())} Hz (máx. ${f0(maxHz.toDouble())} Hz)",
                    ),
                ),
            ),
            SpecGroup(
                "Cámaras",
                cameraSpecs,
                note = "Android solo informa las cámaras lógicas; algunos lentes pueden aparecer agrupados en una sola.",
            ),
            SpecGroup(
                "Memoria y almacenamiento",
                listOf(
                    Spec("RAM total", "${gibText(totalRam)} (≈ ${ramMarketingGb(totalRam)} GB comerciales)"),
                    Spec(
                        "Almacenamiento",
                        if (totalStorage > 0) {
                            "${gbText(totalStorage)} (≈ ${storageMarketingGb(totalStorage)} GB comerciales)"
                        } else {
                            NOT_EXPOSED
                        },
                    ),
                ),
                note = "El sistema reserva parte de la memoria, por eso las cifras reales son menores que las de la caja.",
            ),
        )

        val system = listOf(
            SpecGroup(
                "Android",
                listOf(
                    Spec("Versión", "Android $release"),
                    Spec("Nivel de API", "$sdk"),
                    Spec("Parche de seguridad", patchText),
                    Spec("Compilación", nz(Build.DISPLAY)),
                    Spec("Kernel Linux", nz(kernel)),
                    Spec("Bootloader", nz(Build.BOOTLOADER)),
                    Spec("Tipo de compilación", "${Build.TYPE}, ${Build.TAGS}"),
                ),
            ),
            SpecGroup(
                "Dispositivo",
                listOf(
                    Spec("Tipo", deviceType),
                    Spec("Fabricante", nz(Build.MANUFACTURER)),
                    Spec("Marca", nz(Build.BRAND)),
                    Spec("Modelo", nz(model)),
                    Spec("Nombre en clave", nz(Build.DEVICE)),
                    Spec("Producto", nz(Build.PRODUCT)),
                ),
                note = "Android no informa el nombre comercial. Usa el botón de búsqueda en Resumen para encontrarlo.",
            ),
            SpecGroup(
                "Región",
                listOf(
                    Spec("Idioma", Locale.getDefault().displayName),
                    Spec("Zona horaria", TimeZone.getDefault().id),
                ),
            ),
        )

        return StaticInfo(
            title = title,
            deviceType = deviceType,
            androidRelease = release,
            sdkInt = sdk,
            securityPatch = patch,
            totalRamBytes = totalRam,
            totalStorageBytes = totalStorage,
            cores = cores,
            has64Bit = has64,
            maxCpuMhz = maxCpuMhz,
            maxRefreshHz = maxHz,
            screenShortPx = shortPx,
            hardware = hardware,
            system = system,
            sensors = sensors,
        )
    }

    // ---------- Datos en vivo ----------

    private fun batteryStatusText(code: Int): String =
        when (code) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "Cargando"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "Descargando"
            BatteryManager.BATTERY_STATUS_FULL -> "Completa"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Sin cargar"
            else -> "Desconocido"
        }

    private fun batteryHealthText(code: Int): String =
        when (code) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Buena"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Sobrecalentada"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Dañada"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Sobrevoltaje"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "Falla no especificada"
            BatteryManager.BATTERY_HEALTH_COLD -> "Muy fría"
            else -> "Desconocida"
        }

    private fun batterySourceText(plugged: Int): String {
        val parts = mutableListOf<String>()
        if (plugged and BatteryManager.BATTERY_PLUGGED_AC != 0) parts += "Cargador"
        if (plugged and BatteryManager.BATTERY_PLUGGED_USB != 0) parts += "USB"
        if (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0) parts += "Inalámbrica"
        return if (parts.isEmpty()) "Batería" else parts.joinToString(" + ")
    }

    private fun networkInfo(ctx: Context): Pair<String, List<Spec>> =
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork
            val caps = if (net != null) cm.getNetworkCapabilities(net) else null
            if (net == null || caps == null) {
                "Sin conexión" to listOf(Spec("Conexión", "Sin conexión a internet"))
            } else {
                val kinds = mutableListOf<String>()
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) kinds += "Wi-Fi"
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) kinds += "Datos móviles"
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) kinds += "Ethernet"
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) kinds += "Bluetooth"
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) kinds += "VPN"
                val kind = if (kinds.isEmpty()) "Otra" else kinds.joinToString(" + ")
                val down = caps.linkDownstreamBandwidthKbps / 1000
                val up = caps.linkUpstreamBandwidthKbps / 1000
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                val dns = cm.getLinkProperties(net)
                    ?.dnsServers
                    ?.mapNotNull { it.hostAddress }
                    ?.joinToString(", ")
                    .orEmpty()
                kind to listOf(
                    Spec("Conexión activa", kind),
                    Spec("Internet verificado", if (validated) "Sí" else "No"),
                    Spec("Red con límite de datos", if (metered) "Sí" else "No"),
                    Spec("Ancho de banda estimado", "↓ $down Mbps, ↑ $up Mbps"),
                    Spec("Servidores DNS", dns.ifBlank { "No disponible" }),
                )
            }
        } catch (t: Throwable) {
            "No disponible" to listOf(Spec("Conexión", "No disponible"))
        }

    fun collectLive(ctx: Context): LiveInfo {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }

        var storageTotal = 0L
        var storageFree = 0L
        safe(Unit) {
            val st = StatFs(Environment.getDataDirectory().path)
            storageTotal = st.totalBytes
            storageFree = st.availableBytes
            Unit
        }

        val bi: Intent? = safe<Intent?>(null) {
            ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
        val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) ((level * 100f) / scale).roundToInt() else -1
        val status = bi?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val health = bi?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            ?: BatteryManager.BATTERY_HEALTH_UNKNOWN
        val plugged = bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val tempRaw = bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val tempC = if (tempRaw == Int.MIN_VALUE) null else tempRaw / 10f
        val voltage = (bi?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0).takeIf { it > 0 }
        val tech = bi?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)?.takeIf { it.isNotBlank() }

        // Android 14+: algunos fabricantes informan ciclos y capacidad restante.
        val cycles: Int? = if (Build.VERSION.SDK_INT >= 34) {
            bi?.getIntExtra("android.os.extra.CYCLE_COUNT", -1)?.takeIf { it > 0 }
        } else {
            null
        }
        val soh: Int? = if (Build.VERSION.SDK_INT >= 34) {
            safe<Int?>(null) {
                val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                // 10 = BATTERY_PROPERTY_STATE_OF_HEALTH
                bm.getIntProperty(10).takeIf { it in 1..100 }
            }
        } else {
            null
        }

        val (netSummary, netSpecs) = networkInfo(ctx)

        return LiveInfo(
            ramTotal = mi.totalMem,
            ramAvail = mi.availMem,
            lowMemory = mi.lowMemory,
            storageTotal = storageTotal,
            storageFree = storageFree,
            batteryPct = pct,
            batteryStatus = batteryStatusText(status),
            batterySource = batterySourceText(plugged),
            batteryHealthCode = health,
            batteryHealth = batteryHealthText(health),
            batteryTempC = tempC,
            batteryVoltageMv = voltage,
            batteryTech = tech,
            batteryCycles = cycles,
            batterySoh = soh,
            networkSummary = netSummary,
            networkSpecs = netSpecs,
            uptimeMs = SystemClock.elapsedRealtime(),
        )
    }

    fun batteryGroup(l: LiveInfo): SpecGroup {
        val items = mutableListOf<Spec>()
        items += Spec("Nivel", if (l.batteryPct >= 0) "${l.batteryPct} %" else "No disponible")
        items += Spec("Estado", l.batteryStatus)
        items += Spec("Fuente", l.batterySource)
        items += Spec("Salud", l.batteryHealth)
        if (l.batteryTempC != null) items += Spec("Temperatura", "${f1(l.batteryTempC.toDouble())} °C")
        if (l.batteryVoltageMv != null) items += Spec("Voltaje", "${l.batteryVoltageMv} mV")
        if (l.batteryTech != null) items += Spec("Tecnología", l.batteryTech)
        if (l.batterySoh != null) items += Spec("Capacidad restante", "${l.batterySoh} %")
        if (l.batteryCycles != null) items += Spec("Ciclos de carga", "${l.batteryCycles}")
        return SpecGroup(
            "Batería",
            items,
            note = "La capacidad restante y los ciclos solo aparecen en Android 14 o superior, y si el fabricante los informa.",
        )
    }

    fun liveSystemGroups(l: LiveInfo): List<SpecGroup> =
        listOf(
            SpecGroup("Estado actual", listOf(Spec("Tiempo encendido", uptimeText(l.uptimeMs)))),
            SpecGroup(
                "Red",
                l.networkSpecs,
                note = "El ancho de banda es una estimación del sistema, no una prueba de velocidad.",
            ),
        )

    // ============================================================
    //  VEREDICTO: ¿ES RECOMENDABLE ESTE DISPOSITIVO?
    // ============================================================

    private fun makeCheck(title: String, detail: String, pts: Int, max: Int, tip: String?): Check {
        val ratio = if (max <= 0) 0f else pts.toFloat() / max
        val level = when {
            ratio >= 0.7f -> Level.GOOD
            ratio >= 0.4f -> Level.WARN
            else -> Level.BAD
        }
        return Check(title, detail, pts, max, level, if (level == Level.GOOD) null else tip)
    }

    fun evaluate(s: StaticInfo, l: LiveInfo): Verdict {
        val checks = mutableListOf<Check>()
        var cap = 100
        val critical = mutableListOf<String>()

        // 1) Versión de Android (25 puntos)
        val api = s.sdkInt
        val androidPts = when {
            api >= 35 -> 25
            api == 34 -> 21
            api == 33 -> 16
            api >= 31 -> 11
            api == 30 -> 6
            api == 29 -> 3
            else -> 0
        }
        if (api < 29) {
            cap = min(cap, 40)
            critical += "su versión de Android ya no recibe parches de Google"
        }
        checks += makeCheck(
            "Versión de Android",
            "Android ${s.androidRelease} (API $api)",
            androidPts,
            25,
            "Busca actualizaciones en Ajustes > Sistema. Si ya no llegan, el fabricante dejó de dar soporte a este modelo.",
        )

        // 2) Parche de seguridad (20 puntos)
        val months = patchAgeMonths(s.securityPatch)
        if (months != null) {
            val pts = when {
                months <= 3 -> 20
                months <= 6 -> 16
                months <= 12 -> 10
                months <= 24 -> 4
                else -> 0
            }
            if (months > 24) {
                cap = min(cap, 55)
                critical += "hace más de 2 años que no recibe parches de seguridad"
            }
            checks += makeCheck(
                "Parche de seguridad",
                "${s.securityPatch}, ${ageText(months)}",
                pts,
                20,
                "Un parche viejo deja fallos sin corregir, algo delicado para banca y pagos. Actualiza el sistema; si no hay más, considera cambiar de equipo.",
            )
        } else {
            checks += Check(
                "Parche de seguridad",
                "Este equipo no informa la fecha de su último parche.",
                0,
                0,
                Level.UNKNOWN,
                null,
            )
        }

        // 3) Memoria RAM (20 puntos)
        val gib = s.totalRamBytes / GIB
        val ramPts = when {
            gib >= 7.0 -> 20
            gib >= 5.0 -> 16
            gib >= 3.5 -> 11
            gib >= 2.5 -> 6
            gib >= 1.5 -> 2
            else -> 0
        }
        checks += makeCheck(
            "Memoria RAM",
            "${gibText(s.totalRamBytes)} (≈ ${ramMarketingGb(s.totalRamBytes)} GB comerciales)",
            ramPts,
            20,
            "Con poca RAM las apps se recargan al cambiar entre ellas y todo va más lento. Cierra las que no uses y evita juegos pesados.",
        )

        // 4) Almacenamiento (10 puntos)
        if (l.storageTotal > 0) {
            val capGb = storageMarketingGb(l.storageTotal)
            val freePct = (l.storageFree * 100.0 / l.storageTotal).roundToInt()
            val capPts = when {
                capGb >= 256 -> 5
                capGb >= 128 -> 4
                capGb >= 64 -> 3
                capGb >= 32 -> 1
                else -> 0
            }
            val freePts = when {
                freePct >= 25 -> 5
                freePct >= 15 -> 3
                freePct >= 8 -> 1
                else -> 0
            }
            val tips = mutableListOf<String>()
            if (freePct < 15) {
                tips += "Libera espacio (fotos, videos y apps sin usar): con poco espacio libre el teléfono se alenta y no puede actualizarse."
            }
            if (capGb < 64) {
                tips += "La capacidad es pequeña para el uso actual. Respalda tus fotos en la nube o usa una tarjeta microSD si tu equipo la admite."
            }
            checks += makeCheck(
                "Almacenamiento",
                "$capGb GB comerciales, $freePct % libre",
                capPts + freePts,
                10,
                tips.joinToString(" "),
            )
        } else {
            checks += Check("Almacenamiento", "No se pudo leer el espacio disponible.", 0, 0, Level.UNKNOWN, null)
        }

        // 5) Procesador (10 puntos, o 7 si no se puede leer la frecuencia)
        val (cpuPts, cpuMax) = if (!s.has64Bit) {
            cap = min(cap, 35)
            critical += "su procesador no admite 64 bits y muchas apps ya no lo soportan"
            Pair(0, 10)
        } else {
            val corePts = when {
                s.cores >= 8 -> 7
                s.cores >= 6 -> 5
                s.cores >= 4 -> 3
                else -> 1
            }
            val mhz = s.maxCpuMhz
            if (mhz != null) {
                val freqPts = when {
                    mhz >= 2800 -> 3
                    mhz >= 2200 -> 2
                    mhz >= 1800 -> 1
                    else -> 0
                }
                Pair(corePts + freqPts, 10)
            } else {
                Pair(corePts, 7)
            }
        }
        val cpuDetail = buildString {
            append("${s.cores} núcleos")
            if (s.maxCpuMhz != null) append(", hasta ${f1(s.maxCpuMhz / 1000.0)} GHz")
            if (!s.has64Bit) append(", sin 64 bits")
        }
        checks += makeCheck(
            "Procesador",
            cpuDetail,
            cpuPts,
            cpuMax,
            "Es un procesador modesto: irá bien con mensajería, redes sociales y video, pero sufrirá con juegos y apps exigentes.",
        )

        // 6) Batería (hasta 10 puntos)
        var batPts = 0
        var batMax = 0
        val batDetail = mutableListOf<String>()
        val batTips = mutableListOf<String>()
        if (l.batteryHealthCode != BatteryManager.BATTERY_HEALTH_UNKNOWN) {
            batMax += 5
            if (l.batteryHealthCode == BatteryManager.BATTERY_HEALTH_GOOD) {
                batPts += 5
            } else {
                batTips += "Android informa un problema con la batería. Si se calienta o se apaga sola, llévala a revisar."
            }
            batDetail += "salud ${l.batteryHealth.lowercase()}"
        }
        if (l.batterySoh != null) {
            batMax += 5
            batPts += when {
                l.batterySoh >= 90 -> 5
                l.batterySoh >= 80 -> 3
                l.batterySoh >= 70 -> 1
                else -> 0
            }
            batDetail += "${l.batterySoh} % de capacidad restante"
            if (l.batterySoh < 80) {
                batTips += "La batería ya perdió bastante capacidad. Cambiarla puede devolverle autonomía."
            }
        } else if (l.batteryCycles != null) {
            batMax += 5
            batPts += when {
                l.batteryCycles < 300 -> 5
                l.batteryCycles < 600 -> 3
                l.batteryCycles < 1000 -> 1
                else -> 0
            }
            batDetail += "${l.batteryCycles} ciclos de carga"
            if (l.batteryCycles >= 600) {
                batTips += "Tiene muchos ciclos de carga; es normal que dure menos que cuando era nueva."
            }
        } else {
            batDetail += "Android no informa el desgaste real en este equipo"
        }
        if (l.batteryTempC != null && l.batteryTempC >= 45f) {
            batDetail += "ahora está caliente (${f1(l.batteryTempC.toDouble())} °C)"
            batTips += "Deja que se enfríe antes de seguir usándolo o cargándolo."
        }
        if (batMax > 0) {
            val text = batDetail.joinToString(", ")
            checks += makeCheck(
                "Batería",
                text.replaceFirstChar { it.titlecase(Locale.getDefault()) },
                batPts,
                batMax,
                batTips.joinToString(" "),
            )
        } else {
            checks += Check(
                "Batería",
                "Android no informa la salud de la batería en este equipo.",
                0,
                0,
                Level.UNKNOWN,
                null,
            )
        }

        // 7) Pantalla (5 puntos)
        val hzPts = when {
            s.maxRefreshHz >= 118f -> 3
            s.maxRefreshHz >= 88f -> 2
            else -> 1
        }
        val resPts = when {
            s.screenShortPx >= 1080 -> 2
            s.screenShortPx >= 720 -> 1
            else -> 0
        }
        val dispPts = hzPts + resPts
        checks += makeCheck(
            "Pantalla",
            "Hasta ${f0(s.maxRefreshHz.toDouble())} Hz, ${s.screenShortPx} px de ancho",
            dispPts,
            5,
            "La resolución es baja: textos y fotos se ven menos nítidos.",
        )

        // Puntaje final
        val sumPts = checks.sumOf { it.points }
        val sumMax = checks.sumOf { it.max }
        val raw = if (sumMax > 0) (sumPts * 100.0 / sumMax).roundToInt() else 0
        val score = min(raw, cap)

        val level = when {
            score >= 62 -> Level.GOOD
            score >= 42 -> Level.WARN
            else -> Level.BAD
        }
        val label = when {
            score >= 80 -> "Muy recomendable"
            score >= 62 -> "Recomendable"
            score >= 42 -> "Aceptable, con reservas"
            else -> "No recomendable"
        }

        // Gama estimada (solo hardware: RAM, procesador y pantalla)
        val hwRatio = (ramPts + cpuPts + dispPts).toFloat() / (20 + cpuMax + 5)
        val tier = when {
            hwRatio >= 0.85f -> "gama alta"
            hwRatio >= 0.70f -> "gama media-alta"
            hwRatio >= 0.50f -> "gama media"
            else -> "gama de entrada"
        }

        val weak = checks
            .filter { (it.level == Level.BAD || it.level == Level.WARN) && it.max > 0 }
            .sortedBy { it.points.toFloat() / it.max }
            .take(2)
            .map { it.title.lowercase() }

        val summary = buildString {
            append(
                when {
                    score >= 80 -> "Está en muy buen estado y tiene margen para seguir usándose. "
                    score >= 62 -> "Cumple bien para el uso diario. "
                    score >= 42 -> "Funciona, pero tiene limitaciones claras. "
                    else -> "Hoy tiene más desventajas que ventajas. "
                },
            )
            if (weak.isNotEmpty()) {
                append("Lo que más le resta: ${weak.joinToString(" y ")}.")
            } else {
                append("No se detectaron puntos débiles.")
            }
            if (critical.isNotEmpty()) {
                append(" Aviso importante: ${critical.joinToString("; ")}.")
            }
        }

        return Verdict(score, level, label, tier, summary, checks)
    }

    // ============================================================
    //  INFORME PARA COMPARTIR (sin identificadores personales)
    // ============================================================

    fun buildReport(s: StaticInfo, l: LiveInfo, v: Verdict): String =
        buildString {
            appendLine("SpecMóvil: informe del dispositivo")
            appendLine(SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date()))
            appendLine()
            appendLine("${s.title} (${s.deviceType}, ${v.tier} estimada)")
            appendLine("Veredicto: ${v.label}, ${v.score}/100")
            appendLine(v.summary)
            appendLine()
            appendLine("== Evaluación ==")
            for (c in v.checks) {
                val pts = if (c.max > 0) " [${c.points}/${c.max}]" else ""
                appendLine("- ${c.title}: ${c.detail}$pts")
            }
            appendLine()
            appendLine("== En vivo ==")
            val ramUsed = l.ramTotal - l.ramAvail
            appendLine("RAM: ${gibText(ramUsed)} usados de ${gibText(l.ramTotal)}")
            appendLine("Almacenamiento: ${gbText(l.storageFree)} libres de ${gbText(l.storageTotal)}")
            appendLine("Batería: ${l.batteryPct} %, ${l.batteryStatus}")

            val groups = s.hardware + batteryGroup(l) + s.system + liveSystemGroups(l)
            for (g in groups) {
                appendLine()
                appendLine("== ${g.title} ==")
                for (item in g.items) appendLine("${item.label}: ${item.value}")
            }

            appendLine()
            appendLine("== Sensores (${s.sensors.size}) ==")
            for (sn in s.sensors) appendLine("- ${sn.typeName}: ${sn.name} (${sn.vendor})")
        }
}
