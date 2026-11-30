package com.example.fieldtracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.media.AudioManager
import android.media.ToneGenerator
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

const val FIELD = 800          // طول و عرض زمین به متر
const val HALF = FIELD / 2     // نقطه شروع (جای تو) وسط زمین است

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme {
                    Surface(Modifier.fillMaxSize()) { FieldScreen() }
                }
            }
        }
    }
}

class LatLon(val lat: Double, val lon: Double)

/** تبدیل مختصات GPS به متر نسبت به نقطه شروع: (شرق, شمال) */
fun toLocal(o: LatLon, p: LatLon): Pair<Double, Double> {
    val r = 6371000.0
    val dLat = Math.toRadians(p.lat - o.lat)
    val dLon = Math.toRadians(p.lon - o.lon)
    return Pair(dLon * r * cos(Math.toRadians(o.lat)), dLat * r)
}

fun metersBetween(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val dN = (lat2 - lat1) * 111320.0
    val dE = (lon2 - lon1) * 111320.0 * cos(Math.toRadians(lat1))
    return hypot(dE, dN)
}

/** سه بوق پشت سر هم */
suspend fun playThreeBeeps() {
    val tg = try { ToneGenerator(AudioManager.STREAM_ALARM, 100) } catch (e: RuntimeException) { return }
    try {
        repeat(3) {
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 350)
            delay(600)
        }
    } finally {
        tg.release()
    }
}

/** عدد برای نوشتن توی کادر (همیشه با رقم انگلیسی، مثل 12.5 یا 40) */
fun fmtMeters(x: Double): String =
    String.format(Locale.US, "%.1f", x).removeSuffix(".0")

/** رقم‌های فارسی/عربی و ممیز فارسی رو به عدد معمولی تبدیل می‌کنه */
fun normalizeNumber(t: String): String {
    val sb = StringBuilder()
    for (ch in t.trim()) {
        sb.append(
            when (ch) {
                in '۰'..'۹' -> '0' + (ch - '۰')
                in '٠'..'٩' -> '0' + (ch - '٠')
                '٫', '،', ',' -> '.'
                else -> ch
            }
        )
    }
    return sb.toString()
}

fun directionName(deg: Float): String {
    val names = listOf("شمال", "شمال‌شرق", "شرق", "جنوب‌شرق", "جنوب", "جنوب‌غرب", "غرب", "شمال‌غرب")
    return names[(((deg + 22.5f) % 360f) / 45f).toInt() % 8]
}

/** میانگین‌گیری زاویه (با در نظر گرفتن دور زدن ۳۶۰ درجه) */
fun smoothAngle(old: Float, new: Float, alpha: Float): Float {
    val diff = ((new - old + 540f) % 360f) - 180f
    return (old + alpha * diff + 360f) % 360f
}

/**
 * فیلتر پایدارسازی موقعیت GPS:
 *  1) نقطه‌های ضعیف (دقت بدتر از ۳۰ متر) نادیده گرفته می‌شن
 *  2) پرش‌های ناگهانی و غیرواقعی رد می‌شن
 *  3) فیلتر کالمن بر اساس دقت هر نقطه، لرزش رو خیلی کم می‌کنه
 *  4) وقتی راه می‌ری، موقعیت با سرعت و جهت GPS جلو برده می‌شه تا عقب نمونه
 *  5) وقتی ایستاده‌ای، تغییرات کمتر از نیم متر نمایش داده نمی‌شه
 */
class PositionFilter {
    private var lat = 0.0
    private var lon = 0.0
    private var variance = -1f
    private var lastTimeNs = 0L
    private var shownLat = 0.0
    private var shownLon = 0.0
    private var rejects = 0

    fun update(loc: Location): LatLon? {
        val acc = max(loc.accuracy, 3f)
        if (acc > 30f) return null
        val tNs = loc.elapsedRealtimeNanos

        if (variance < 0f) {
            lat = loc.latitude; lon = loc.longitude
            shownLat = lat; shownLon = lon
            variance = acc * acc
            lastTimeNs = tNs
            return LatLon(shownLat, shownLon)
        }

        val dt = (tNs - lastTimeNs) / 1e9f
        if (dt <= 0f) return null
        lastTimeNs = tNs

        val speed = if (loc.hasSpeed()) loc.speed else 0f

        // پیش‌بینی حرکت
        if (loc.hasBearing() && speed >= 0.7f) {
            val d = speed * min(dt, 3f)
            val b = Math.toRadians(loc.bearing.toDouble())
            lat += d * cos(b) / 111320.0
            lon += d * sin(b) / (111320.0 * cos(Math.toRadians(lat)))
        }
        val q = 0.3f + 0.3f * speed
        variance += dt * q * q

        // رد کردن پرش‌های غیرواقعی
        val jump = metersBetween(lat, lon, loc.latitude, loc.longitude)
        if (jump > max(25.0, 4.0 * acc) && rejects < 3) {
            rejects++
            return LatLon(shownLat, shownLon)
        }
        rejects = 0

        val k = variance / (variance + acc * acc)
        lat += k * (loc.latitude - lat)
        lon += k * (loc.longitude - lon)
        variance = (1f - k) * variance

        // ناحیه‌ی مرده: تغییر کمتر از نیم متر نمایش داده نمی‌شه
        if (metersBetween(shownLat, shownLon, lat, lon) > 0.5) {
            shownLat = lat; shownLon = lon
        }
        return LatLon(shownLat, shownLon)
    }
}

@SuppressLint("MissingPermission")
@Composable
fun FieldScreen() {
    val context = LocalContext.current

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { res -> hasPermission = res[Manifest.permission.ACCESS_FINE_LOCATION] == true }

    LaunchedEffect(Unit) {
        if (!hasPermission) launcher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        )
    }

    val filter = remember { PositionFilter() }
    var fix by remember { mutableStateOf<LatLon?>(null) }          // موقعیت پایدارشده
    var accuracy by remember { mutableStateOf<Float?>(null) }
    var gpsHeading by remember { mutableStateOf<Float?>(null) }    // جهت حرکت از GPS
    var heading by remember { mutableStateOf(0f) }                 // جهت قطب‌نما
    var showCompass by remember { mutableStateOf(true) }
    var resetCount by remember { mutableStateOf(0) }   // هر بار «فیکس» زده بشه یکی زیاد می‌شه
    var origin by remember { mutableStateOf<LatLon?>(null) }
    var target by remember { mutableStateOf<Pair<Double, Double>?>(null) }

    var eastText by remember { mutableStateOf("") }
    var northText by remember { mutableStateOf("") }
    var isEast by remember { mutableStateOf(true) }
    var isNorth by remember { mutableStateOf(true) }
    var msg by remember { mutableStateOf("") }

    // GPS و قطب‌نما
    DisposableEffect(hasPermission) {
        if (!hasPermission) return@DisposableEffect onDispose { }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val locListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                accuracy = location.accuracy
                val sp = if (location.hasSpeed()) location.speed else 0f
                if (location.hasBearing() && sp >= 1.2f) {
                    val old = gpsHeading
                    gpsHeading = if (old == null) location.bearing else smoothAngle(old, location.bearing, 0.4f)
                } else {
                    gpsHeading = null
                }
                filter.update(location)?.let { fix = it }
            }
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener)
        } catch (e: SecurityException) { }

        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val sensorListener = object : SensorEventListener {
            val r = FloatArray(9)
            val r2 = FloatArray(9)
            val o = FloatArray(3)
            override fun onSensorChanged(e: SensorEvent) {
                SensorManager.getRotationMatrixFromVector(r, e.values)
                SensorManager.getOrientation(r, o)
                val pitch = Math.toDegrees(o[1].toDouble())
                var az: Float
                if (abs(pitch) > 50.0) {
                    // گوشی تقریباً سرپاست: جهتی که پشت گوشی بهش اشاره می‌کنه
                    SensorManager.remapCoordinateSystem(r, SensorManager.AXIS_X, SensorManager.AXIS_Z, r2)
                    SensorManager.getOrientation(r2, o)
                    az = Math.toDegrees(o[0].toDouble()).toFloat()
                } else {
                    // گوشی افقیه: جهتی که بالای گوشی بهش اشاره می‌کنه
                    az = Math.toDegrees(o[0].toDouble()).toFloat()
                }
                val f = fix
                if (f != null) {
                    az += GeomagneticField(
                        f.lat.toFloat(), f.lon.toFloat(), 0f, System.currentTimeMillis()
                    ).declination
                }
                heading = smoothAngle(heading, (az + 360f) % 360f, 0.12f)
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        if (rot != null) sm.registerListener(sensorListener, rot, SensorManager.SENSOR_DELAY_UI)

        onDispose {
            lm.removeUpdates(locListener)
            sm.unregisterListener(sensorListener)
        }
    }

    // محاسبات
    val cur = fix
    val org = origin
    val me: Pair<Double, Double>? = if (cur != null && org != null) toLocal(org, cur) else null
    val usedHeading: Float = gpsHeading ?: heading
    val tgt = target
    val dist: Double? = if (me != null && tgt != null) hypot(tgt.first - me.first, tgt.second - me.second) else null
    val bearing: Double? = if (me != null && tgt != null)
        (Math.toDegrees(atan2(tgt.first - me.first, tgt.second - me.second)) + 360) % 360 else null

    // اعلان رسیدن به ۵ متری هدف: ۳ بوق، فقط یک بار برای هر هدف
    val scope = rememberCoroutineScope()
    var alerted by remember { mutableStateOf(false) }
    val near = dist != null && dist <= 5.0
    LaunchedEffect(tgt) { alerted = false }
    LaunchedEffect(near, tgt) {
        if (near) {
            if (!alerted) {
                alerted = true
                scope.launch { playThreeBeeps() }
            }
        } else if (dist == null || dist > 7.0) {
            alerted = false   // اگر دوباره از هدف دور شدی، دفعه‌ی بعد دوباره اعلام می‌شه
        }
    }

    fun applyTarget() {
        val e = normalizeNumber(eastText).toDoubleOrNull()
        val n = normalizeNumber(northText).toDoubleOrNull()
        if (e == null || n == null) { msg = "هر دو فاصله را به عدد وارد کن"; return }
        val ee = if (isEast) e else -e
        val nn = if (isNorth) n else -n
        if (abs(ee) > HALF || abs(nn) > HALF) { msg = "فاصله باید حداکثر $HALF متر باشد"; return }
        target = Pair(ee, nn)
        msg = ""
    }

    Column(Modifier.fillMaxSize().padding(8.dp)) {
        // وضعیت
        val status = when {
            !hasPermission -> "اجازه‌ی مکان داده نشده است"
            cur == null -> "در انتظار سیگنال GPS... (بیرون از ساختمان باش)"
            else -> "دقت GPS: حدود ${"%.1f".format(accuracy ?: 0f)} متر"
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(status, style = MaterialTheme.typography.bodyMedium)
                if (showCompass) {
                    Text(
                        "جهت گوشی: ${"%.0f".format(heading)}° (${directionName(heading)})",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            OutlinedButton(
                onClick = { showCompass = !showCompass },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
            ) { Text(if (showCompass) "برداشتن قطب‌نما" else "گذاشتن قطب‌نما") }
        }
        if (org == null) {
            Text("اول جایی که ایستاده‌ای «ثبت نقطه شروع» را بزن.", color = Color(0xFFB00020))
        }

        Box(Modifier.weight(1f).fillMaxWidth().padding(vertical = 6.dp)) {
            FieldMap(
                me = me,
                target = tgt,
                showCompass = showCompass,
                heading = heading,
                resetKey = resetCount,
                modifier = Modifier.fillMaxSize(),
                onPick = { e, n ->
                    // با ضربه روی نقشه، کادرهای متراژ و جهت خودکار پر می‌شن
                    target = Pair(e, n)
                    isEast = e >= 0
                    isNorth = n >= 0
                    eastText = fmtMeters(abs(e))
                    northText = fmtMeters(abs(n))
                    msg = ""
                }
            )
            // دکمه‌ی شناور قطب‌نما: روی نقشه می‌مونه، حتی وقتی زوم کرده‌ای
            Button(
                onClick = { showCompass = !showCompass },
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) { Text(if (showCompass) "🧭 برداشتن" else "🧭 گذاشتن") }
        }

        // راهنما
        if (dist != null && bearing != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Arrow(angle = (bearing - usedHeading).toFloat(), modifier = Modifier.size(80.dp))
                Spacer(Modifier.width(12.dp))
                Column {
                    if (dist <= 1.0) {
                        Text("به نقطه رسیدی ✅", style = MaterialTheme.typography.titleLarge)
                    } else {
                        // هرچه نزدیک‌تر بشی، عدد فاصله بزرگ‌تر می‌شه؛ از ۲۰ متر به پایین قرمز و پررنگ
                        val closeness = (1.0 - dist / 30.0).coerceIn(0.0, 1.0)
                        val isClose = dist <= 20.0
                        Text(
                            "فاصله تا هدف: ${"%.1f".format(dist)} متر",
                            fontSize = (20.0 + 18.0 * closeness).sp,
                            fontWeight = if (isClose) FontWeight.Bold else FontWeight.Normal,
                            color = if (isClose) Color(0xFFD32F2F) else Color.Unspecified
                        )
                        if (dist <= 5.0) {
                            Text("به ۵ متری مقصد رسیدی 🔔", color = Color(0xFF2E7D32), style = MaterialTheme.typography.titleSmall)
                        }
                    }
                    Text("جهت: ${"%.0f".format(bearing)}° از شمال", style = MaterialTheme.typography.bodySmall)
                    Text("(گوشی را افقی نگه دار)", style = MaterialTheme.typography.bodySmall)
                }
            }
        } else if (tgt != null) {
            Text("هدف: ${"%.1f".format(tgt.first)} متر شرق، ${"%.1f".format(tgt.second)} متر شمال از نقطه شروع")
        }

        if (msg.isNotEmpty()) Text(msg, color = Color(0xFFB00020))

        // ورودی فاصله
        Row(verticalAlignment = Alignment.CenterVertically) {
            Choice("شرق", isEast) { isEast = true }
            Spacer(Modifier.width(4.dp))
            Choice("غرب", !isEast) { isEast = false }
            Spacer(Modifier.width(8.dp))
            OutlinedTextField(
                value = eastText, onValueChange = { eastText = it },
                label = { Text("متر") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Choice("شمال", isNorth) { isNorth = true }
            Spacer(Modifier.width(4.dp))
            Choice("جنوب", !isNorth) { isNorth = false }
            Spacer(Modifier.width(8.dp))
            OutlinedTextField(
                value = northText, onValueChange = { northText = it },
                label = { Text("متر") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = {
                if (fix == null) msg = "GPS هنوز آماده نیست"
                else { origin = fix; msg = "" }
            }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("ثبت نقطه شروع") }
            Button(onClick = { applyTarget() },
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFD32F2F),
                    contentColor = Color.White
                ),
                modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("نمایش نقطه قرمز") }
            OutlinedButton(onClick = { target = null; eastText = ""; northText = "" },
                modifier = Modifier.weight(0.7f), contentPadding = PaddingValues(4.dp)) { Text("پاک") }
            OutlinedButton(onClick = { resetCount++ },
                modifier = Modifier.weight(0.7f), contentPadding = PaddingValues(4.dp)) { Text("فیکس") }
        }
    }
}

@Composable
fun Choice(text: String, selected: Boolean, onClick: () -> Unit) {
    val pad = PaddingValues(horizontal = 12.dp)
    if (selected) Button(onClick = onClick, contentPadding = pad) { Text(text) }
    else OutlinedButton(onClick = onClick, contentPadding = pad) { Text(text) }
}

@Composable
fun Arrow(angle: Float, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        rotate(angle) {
            val w = size.width
            val h = size.height
            val path = Path().apply {
                moveTo(w * 0.5f, h * 0.05f)
                lineTo(w * 0.85f, h * 0.55f)
                lineTo(w * 0.62f, h * 0.55f)
                lineTo(w * 0.62f, h * 0.95f)
                lineTo(w * 0.38f, h * 0.95f)
                lineTo(w * 0.38f, h * 0.55f)
                lineTo(w * 0.15f, h * 0.55f)
                close()
            }
            drawPath(path, Color(0xFFD32F2F))
        }
    }
}

/**
 * نقشه‌ی زمین ۴۰۰×۴۰۰ متری. هر خانه ۱ متر مربع.
 * با دو انگشت زوم کن؛ با یک انگشت جابه‌جا کن؛ روی یک خانه ضربه بزن تا هدف شود.
 */
@Composable
fun FieldMap(
    me: Pair<Double, Double>?,
    target: Pair<Double, Double>?,
    showCompass: Boolean,
    heading: Float,
    resetKey: Int,
    modifier: Modifier = Modifier,
    onPick: (Double, Double) -> Unit
) {
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableStateOf(0f) }          // پیکسل بر متر
    var pan by remember { mutableStateOf(Offset.Zero) }

    // دکمه‌ی فیکس: برگشت زوم و جابه‌جایی به حالت اول
    LaunchedEffect(resetKey) {
        scale = 0f
        pan = Offset.Zero
    }
    val pick by rememberUpdatedState(onPick)
    val numPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
            color = android.graphics.Color.argb(255, 60, 60, 60)
        }
    }
    val letterPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            isFakeBoldText = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }

    // حرکت نرم نقطه‌ی آبی بین دو به‌روزرسانی GPS
    val animE by animateFloatAsState((me?.first ?: 0.0).toFloat(), tween(900, easing = LinearEasing), label = "e")
    val animN by animateFloatAsState((me?.second ?: 0.0).toFloat(), tween(900, easing = LinearEasing), label = "n")

    fun minScale(): Float =
        if (canvasSize.width > 0) minOf(canvasSize.width, canvasSize.height) / (FIELD + 10f) else 1f
    fun curScale(): Float = max(scale, minScale())

    Canvas(
        modifier = modifier
            .background(Color(0xFFDDDDDD))
            .pointerInput(Unit) {
                detectTransformGestures { centroid, panChange, zoom, _ ->
                    val old = curScale()
                    val new = (old * zoom).coerceIn(minScale(), 80f)
                    val c = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
                    val np = centroid + panChange - c - (centroid - c - pan) * (new / old)
                    val lim = HALF * new
                    pan = Offset(np.x.coerceIn(-lim, lim), np.y.coerceIn(-lim, lim))
                    scale = new
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { p ->
                    val s = curScale()
                    val c = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
                    val e = (p.x - c.x - pan.x) / s
                    val n = -(p.y - c.y - pan.y) / s
                    if (abs(e) <= HALF && abs(n) <= HALF) {
                        pick(floor(e).toDouble() + 0.5, floor(n).toDouble() + 0.5)
                    }
                }
            }
    ) {
        canvasSize = IntSize(size.width.toInt(), size.height.toInt())
        val s = curScale()
        val cx = size.width / 2f
        val cy = size.height / 2f
        fun sx(e: Double) = cx + pan.x + (e * s).toFloat()
        fun sy(n: Double) = cy + pan.y - (n * s).toFloat()

        // زمین
        drawRect(
            Color(0xFFEFF7EA),
            topLeft = Offset(sx(-HALF.toDouble()), sy(HALF.toDouble())),
            size = Size(FIELD * s, FIELD * s)
        )

        // خطوط شبکه (هرچه زوم بیشتر، ریزتر تا خانه‌های ۱ متری)
        val step = listOf(1, 5, 10, 25, 50).firstOrNull { it * s >= 14f } ?: 50
        val top = sy(HALF.toDouble())
        val bottom = sy(-HALF.toDouble())
        val left = sx(-HALF.toDouble())
        val right = sx(HALF.toDouble())
        for (k in -HALF..HALF) {
            if (k % step != 0) continue
            val major = k % 50 == 0
            val col = if (major) Color(0xFF6D8B6D) else Color(0xFFB5C9B5)
            val w = if (major) 2.5f else 1f
            val x = sx(k.toDouble())
            if (x in -10f..size.width + 10f)
                drawLine(col, Offset(x, top), Offset(x, bottom), strokeWidth = w)
            val y = sy(k.toDouble())
            if (y in -10f..size.height + 10f)
                drawLine(col, Offset(left, y), Offset(right, y), strokeWidth = w)
        }
        // کادر زمین
        drawRect(Color.Black, Offset(left, top), Size(FIELD * s, FIELD * s), style = Stroke(4f))

        // نقطه شروع
        drawCircle(Color.Black, 6f, Offset(sx(0.0), sy(0.0)))

        // ---------- قطب‌نما ----------
        if (showCompass) {
            val rr = min(size.width, size.height) / 2f - 6f
            val c = Offset(cx, cy)
            fun dir(deg: Float): Offset {
                val t = Math.toRadians(deg.toDouble())
                return Offset(sin(t).toFloat(), -cos(t).toFloat())
            }
            // حلقه‌ی صفحه‌ی درجه
            drawCircle(Color(0xB3FFFFFF), rr - 15f, c, style = Stroke(30f))
            drawCircle(Color.Black, rr, c, style = Stroke(3f))
            drawCircle(Color.Black, rr - 30f, c, style = Stroke(2f))
            // خط‌های درجه (هر ۱ درجه)
            for (deg in 0 until 360) {
                val len = if (deg % 10 == 0) 22f else if (deg % 5 == 0) 15f else 9f
                val w = if (deg % 10 == 0) 2.5f else 1.2f
                val d = dir(deg.toFloat())
                drawLine(Color.Black, c + d * (rr - 1f), c + d * (rr - 1f - len), strokeWidth = w)
            }
            val nc = drawContext.canvas.nativeCanvas
            // عددهای درجه (هر ۱۰ درجه)
            numPaint.textSize = rr * 0.05f
            for (deg in 10..360 step 10) {
                nc.save()
                nc.rotate(deg.toFloat(), cx, cy)
                nc.drawText(deg.toString(), cx, cy - (rr - 44f) + numPaint.textSize * 0.35f, numPaint)
                nc.restore()
            }
            // حرف‌های جهت
            letterPaint.textSize = rr * 0.12f
            val lr = rr * 0.76f
            fun letter(t: String, deg: Float, col: Int) {
                val p = c + dir(deg) * lr
                letterPaint.color = col
                nc.drawText(t, p.x, p.y + letterPaint.textSize * 0.35f, letterPaint)
            }
            letter("N", 0f, android.graphics.Color.rgb(210, 0, 0))
            letter("E", 90f, android.graphics.Color.BLACK)
            letter("S", 180f, android.graphics.Color.rgb(70, 120, 230))
            letter("W", 270f, android.graphics.Color.BLACK)
            // عقربه‌ی قرمز: به سمتی که گوشی بهش اشاره می‌کنه
            val hd = dir(heading)
            val perp = Offset(-hd.y, hd.x)
            val tip = c + hd * (rr - 34f)
            val tail = c - hd * (rr * 0.22f)
            val needle = Path().apply {
                moveTo(tip.x, tip.y)
                lineTo(c.x + perp.x * 7f, c.y + perp.y * 7f)
                lineTo(tail.x, tail.y)
                lineTo(c.x - perp.x * 7f, c.y - perp.y * 7f)
                close()
            }
            drawPath(needle, Color(0xFFE53935))
            drawPath(needle, Color(0xFF7F0000), style = Stroke(2f))
            drawCircle(Color.Black, 7f, c)
        }

        val mp: Offset? = if (me != null) Offset(sx(animE.toDouble()), sy(animN.toDouble())) else null

        // خانه‌ی هدف + نقطه قرمز
        if (target != null) {
            val ce = floor(target.first)
            val cn = floor(target.second)
            if (s >= 4f) {
                drawRect(
                    Color(0x66FF0000),
                    topLeft = Offset(sx(ce), sy(cn + 1)),
                    size = Size(s, s)
                )
            }
            val tp = Offset(sx(target.first), sy(target.second))
            if (mp != null) {
                // خط‌چین نازک از تو تا هدف
                drawLine(
                    Color(0xAAD32F2F), mp, tp,
                    strokeWidth = 2.5f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(18f, 12f))
                )
                // فلش قرمز ثابت‌اندازه که از نقطه‌ی آبی به سمت هدف می‌ره
                val d = tp - mp
                val len = d.getDistance()
                if (len > 40f) {
                    val u = Offset(d.x / len, d.y / len)
                    val perp = Offset(-u.y, u.x)
                    val startA = mp + u * 20f
                    val tip = mp + u * (20f + min(len - 30f, 70f))
                    val neck = tip - u * 22f
                    val head = Path().apply {
                        moveTo(tip.x, tip.y)
                        lineTo(neck.x + perp.x * 14f, neck.y + perp.y * 14f)
                        lineTo(neck.x - perp.x * 14f, neck.y - perp.y * 14f)
                        close()
                    }
                    drawLine(Color.White, startA, neck, strokeWidth = 11f)
                    drawPath(head, Color.White, style = Stroke(6f))
                    drawLine(Color(0xFFD32F2F), startA, neck, strokeWidth = 6f)
                    drawPath(head, Color(0xFFD32F2F))
                }
            }
            drawCircle(Color.White, 15f, tp)
            drawCircle(Color.Red, 11f, tp)
        }

        // موقعیت تو (نقطه‌ی آبی)
        if (mp != null) {
            drawCircle(Color.White, 17f, mp)
            drawCircle(Color(0xFF1976D2), 12f, mp)
        }
    }
}
