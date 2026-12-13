package com.example.demhaic.presentation // <-- Cambia esto si tu paquete es distinto

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.example.demhaic.R // <-- Cambia al paquete raíz de tu app para acceder a R
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// =========================================================================================
// 1. ESTADO GLOBAL (Comunica el Servicio con la UI)
// =========================================================================================
object AppState {
    var heartRate by mutableStateOf<Float?>(null)
    var showQuestionnaire by mutableStateOf(false)

    var pendingStressAnswer by mutableStateOf<Int?>(null)
    var pendingFocusAnswer by mutableStateOf<Int?>(null)
}

// =========================================================================================
// 2. ACTIVIDAD PRINCIPAL (Maneja Permisos e inicia el Servicio)
// =========================================================================================
class MainActivity : ComponentActivity() {

    private val requestBackgroundSensorsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            startTrackingService()
        }

    private val requestPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val sensorsGranted = permissions[Manifest.permission.BODY_SENSORS] ?: (
                    ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED
                    )

            if (sensorsGranted) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS_BACKGROUND) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestBackgroundSensorsLauncher.launch(Manifest.permission.BODY_SENSORS_BACKGROUND)
                } else {
                    startTrackingService()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        checkPermissionsAndStart()

        setContent {
            MaterialTheme {
                Crossfade(targetState = AppState.showQuestionnaire, label = "ScreenTransition") { isQuestionnaire ->
                    if (isQuestionnaire) {
                        QuestionnaireScreen(
                            onSubmit = { stress, focus ->
                                AppState.pendingStressAnswer = stress
                                AppState.pendingFocusAnswer = focus
                                AppState.showQuestionnaire = false

                                val intent = Intent(this, TrackingService::class.java).apply {
                                    action = "ACTION_SEND_QUESTIONNAIRE"
                                    putExtra("stress", stress)
                                    putExtra("focus", focus)
                                }
                                ContextCompat.startForegroundService(this, intent)
                            }
                        )
                    } else {
                        HeartRateScreen(heartRate = AppState.heartRate)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    private fun checkPermissionsAndStart() {
        val foregroundPermissions = mutableListOf(Manifest.permission.BODY_SENSORS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            foregroundPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missingForeground = foregroundPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missingForeground.isNotEmpty()) {
            requestPermissionsLauncher.launch(missingForeground.toTypedArray())
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS_BACKGROUND) != PackageManager.PERMISSION_GRANTED
        ) {
            requestBackgroundSensorsLauncher.launch(Manifest.permission.BODY_SENSORS_BACKGROUND)
        } else {
            startTrackingService()
        }
    }

    private fun startTrackingService() {
        val intent = Intent(this, TrackingService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }
}

// =========================================================================================
// 3. SERVICIO EN PRIMER PLANO (Mantiene la CPU despierta y envía datos)
// =========================================================================================
class TrackingService : Service(), SensorEventListener {

    companion object {
        private const val SERVER_URL = "https://det.gsic.uva.es/api/pixel-hr"
        private const val NOTIFICATION_CHANNEL_ID = "tracking_channel"
        private const val NOTIFICATION_ID = 1
    }

    private lateinit var sensorManager: SensorManager
    private lateinit var wakeLock: PowerManager.WakeLock

    private var accelValues: FloatArray? = null
    private var gyroValues: FloatArray? = null
    private var stepCount: Float? = null
    private var lightValue: Float? = null
    private var pressureValue: Float? = null
    private var magnetValues: FloatArray? = null

    private val handler = Handler(Looper.getMainLooper())
    private val postIntervalMs = 5_000L // 5 segundos
    private val questionnaireIntervalMs = 60_000L // 1 minuto (60,000 ms)

    override fun onCreate() {
        super.onCreate()

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TrackingService::WakeLock")
        wakeLock.acquire()

        createNotificationChannel()
        val notification: Notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Monitorización Activa")
            .setContentText("Enviando datos en tiempo real...")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        registerSensors()

        handler.post(sendRunnable)
        handler.postDelayed(questionnaireRunnable, questionnaireIntervalMs)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "ACTION_SEND_QUESTIONNAIRE") {
            val stress = intent.getIntExtra("stress", -1).takeIf { it != -1 }
            val focus = intent.getIntExtra("focus", -1).takeIf { it != -1 }
            if (stress != null && focus != null) {
                sendToServer(immediateStress = stress, immediateFocus = focus)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        sensorManager.unregisterListener(this)
        handler.removeCallbacks(sendRunnable)
        handler.removeCallbacks(questionnaireRunnable)
        if (wakeLock.isHeld) {
            wakeLock.release()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private val sendRunnable = object : Runnable {
        override fun run() {
            sendToServer()
            handler.postDelayed(this, postIntervalMs)
        }
    }

    private val questionnaireRunnable = object : Runnable {
        override fun run() {
            triggerQuestionnaire()
            handler.postDelayed(this, questionnaireIntervalMs)
        }
    }

    private fun triggerQuestionnaire() {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibratorManager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

        if (vibrator.hasVibrator()) {
            vibrator.vibrate(VibrationEffect.createOneShot(1000, VibrationEffect.DEFAULT_AMPLITUDE))
        }

        AppState.showQuestionnaire = true

        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
    }

    private fun registerSensors() {
        sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)?.let { hrSensor ->
            sensorManager.registerListener(this, hrSensor, SensorManager.SENSOR_DELAY_FASTEST, 0)
        }

        val otherTypes = listOf(
            Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_LIGHT,
            Sensor.TYPE_PRESSURE, Sensor.TYPE_MAGNETIC_FIELD
        )
        otherTypes.forEach { type ->
            sensorManager.getDefaultSensor(type)?.let { sensor ->
                sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return
        val value = event.values.firstOrNull() ?: return

        when (event.sensor.type) {
            Sensor.TYPE_HEART_RATE -> {
                if (value > 0f) {
                    handler.post { AppState.heartRate = value }
                }
            }
            Sensor.TYPE_ACCELEROMETER -> accelValues = event.values.clone()
            Sensor.TYPE_GYROSCOPE -> gyroValues = event.values.clone()
            Sensor.TYPE_STEP_COUNTER -> stepCount = value
            Sensor.TYPE_LIGHT -> lightValue = value
            Sensor.TYPE_PRESSURE -> pressureValue = value
            Sensor.TYPE_MAGNETIC_FIELD -> magnetValues = event.values.clone()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun sendToServer(immediateStress: Int? = null, immediateFocus: Int? = null) {
        val hr = AppState.heartRate
        val acc = accelValues
        val gyro = gyroValues
        val steps = stepCount
        val light = lightValue
        val pressure = pressureValue
        val magnet = magnetValues

        val stress = immediateStress ?: AppState.pendingStressAnswer
        val focus = immediateFocus ?: AppState.pendingFocusAnswer

        if (immediateStress == null) {
            AppState.pendingStressAnswer = null
        }
        if (immediateFocus == null) {
            AppState.pendingFocusAnswer = null
        }

        Thread {
            try {
                val url = URL(SERVER_URL)
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true

                val payload = buildString {
                    append("{")
                    append("\"device_id\":\"pixel_watch_03EG\",")
                    append("\"heart_rate\":").append(hr ?: "null")

                    if (stress != null) {
                        append(",\"questionnaire_stress\":").append(stress)
                    }
                    if (focus != null) {
                        append(",\"questionnaire_focus\":").append(focus)
                    }

                    append(",\"accelerometer\":")
                    if (acc != null && acc.size >= 3) append("{\"x\":${acc[0]},\"y\":${acc[1]},\"z\":${acc[2]}}") else append("null")
                    append(",")

                    append("\"gyroscope\":")
                    if (gyro != null && gyro.size >= 3) append("{\"x\":${gyro[0]},\"y\":${gyro[1]},\"z\":${gyro[2]}}") else append("null")
                    append(",")

                    append("\"step_count\":").append(steps ?: "null").append(",")
                    append("\"light\":").append(light ?: "null").append(",")
                    append("\"pressure\":").append(pressure ?: "null").append(",")

                    append("\"magnetometer\":")
                    if (magnet != null && magnet.size >= 3) append("{\"x\":${magnet[0]},\"y\":${magnet[1]},\"z\":${magnet[2]}}") else append("null")
                    append("}")
                }

                conn.outputStream.use { os ->
                    os.write(payload.toByteArray(Charsets.UTF_8))
                }

                val code = conn.responseCode
                Log.d("HR_POST", "Payload enviado, HTTP $code")
                conn.disconnect()
            } catch (e: Exception) {
                Log.e("HR_POST", "Error enviando payload", e)
            }
        }.start()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Servicio de Monitorización",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }
}

// =========================================================================================
// 4. INTERFAZ DE USUARIO (Con Animación ECG en Tiempo Real y Latido Sincronizado)
// =========================================================================================

@Composable
fun HeartRateScreen(heartRate: Float?) {
    val detBlue = Color(0xFF3F7CD6)
    val pulseRed = Color(0xFFFF4060)
    val activeColor = if (heartRate != null) pulseRed else detBlue

    // Duración del latido sincronizada con los BPM reales (ej: 60 BPM = 1000ms por latido)
    val beatDurationMs = if (heartRate != null && heartRate > 30f) {
        (60_000f / heartRate.coerceIn(40f, 190f)).toInt()
    } else {
        1200
    }

    val infiniteTransition = rememberInfiniteTransition(label = "HeartAnimation")

    // 1. Fase de desplazamiento continuo para la onda del electrocardiograma (ECG)
    val ecgPhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "EcgPhase"
    )

    // 2. Escala con doble impulso (sístole/diástole) como un corazón real
    val heartScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = beatDurationMs
                1.0f at 0
                1.28f at (beatDurationMs * 0.14f).toInt()
                1.05f at (beatDurationMs * 0.28f).toInt()
                1.18f at (beatDurationMs * 0.42f).toInt()
                1.0f at (beatDurationMs * 0.70f).toInt()
            },
            repeatMode = RepeatMode.Restart
        ),
        label = "HeartScale"
    )

    // 3. Onda expansiva (Sonar) en cada latido
    val rippleProgress by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = beatDurationMs, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "RippleProgress"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF1E1324), Color(0xFF07090E))
                )
            )
            .clickable {
                if (AppState.heartRate == null) {
                    AppState.heartRate = 75f
                }
            },
        contentAlignment = Alignment.Center
    ) {
        // Anillo exterior + Ondas expansivas de sonar
        Canvas(modifier = Modifier.fillMaxSize().padding(6.dp)) {
            val stroke = 3.5.dp.toPx()
            val center = Offset(size.width / 2f, size.height / 2f)
            val maxRadius = size.minDimension / 2f

            // Ondas de choque concéntricas que salen del centro al ritmo del pulso
            drawCircle(
                color = activeColor.copy(alpha = (1f - rippleProgress) * 0.22f),
                radius = maxRadius * (0.35f + rippleProgress * 0.65f),
                center = center,
                style = Stroke(width = 2.dp.toPx())
            )

            // Anillo perimetral de referencia
            drawCircle(
                color = Color.White.copy(alpha = 0.07f),
                style = Stroke(width = stroke)
            )

            if (heartRate != null) {
                val sweep = ((heartRate.coerceIn(40f, 180f) - 40f) / 140f) * 360f
                drawArc(
                    color = pulseRed.copy(alpha = 0.75f),
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    style = Stroke(width = stroke, cap = StrokeCap.Round)
                )
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            // Logo superior compacto
            Box(
                modifier = Modifier
                    .background(Color.White.copy(alpha = 0.90f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.logo),
                    contentDescription = "DET logo",
                    modifier = Modifier.height(14.dp)
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Lectura Principal + Corazón Animado en Vivo
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                BeatingHeartCanvas(
                    scale = heartScale,
                    color = activeColor,
                    modifier = Modifier.size(26.dp)
                )

                Spacer(modifier = Modifier.width(8.dp))

                if (heartRate != null) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = "${heartRate.roundToInt()}",
                            fontSize = 34.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.width(3.dp))
                        Text(
                            text = "BPM",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = pulseRed,
                            modifier = Modifier.padding(bottom = 5.dp)
                        )
                    }
                } else {
                    Text(
                        text = "--",
                        fontSize = 30.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White.copy(alpha = 0.7f)
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            // Monitor de Onda ECG (Electrocardiograma en tiempo real)
            EcgWaveformCanvas(
                phase = ecgPhase,
                isTracking = heartRate != null,
                waveColor = activeColor,
                modifier = Modifier
                    .fillMaxWidth(0.82f)
                    .height(34.dp)
            )

            Spacer(modifier = Modifier.height(4.dp))

            // Etiqueta de estado inferior
            Text(
                text = if (heartRate != null) "Lectura cardíaca en vivo" else "Buscando sensor... (Toca)",
                textAlign = TextAlign.Center,
                fontSize = 9.sp,
                color = Color(0xFF90A4AE)
            )
        }
    }
}

/**
 * Dibuja un icono de corazón vectorial con halo luminoso que late según `scale`
 */
@Composable
fun BeatingHeartCanvas(
    scale: Float,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width * scale
        val h = size.height * scale
        val cx = size.width / 2f
        val cy = size.height / 2f

        // Halo suave detrás del corazón
        drawCircle(
            color = color.copy(alpha = 0.22f),
            radius = (w / 2f) * 1.25f,
            center = Offset(cx, cy)
        )

        val path = Path().apply {
            moveTo(cx, cy + h * 0.36f)
            cubicTo(
                cx - w * 0.55f, cy + h * 0.04f,
                cx - w * 0.50f, cy - h * 0.38f,
                cx, cy - h * 0.14f
            )
            cubicTo(
                cx + w * 0.50f, cy - h * 0.38f,
                cx + w * 0.55f, cy + h * 0.04f,
                cx, cy + h * 0.36f
            )
            close()
        }
        drawPath(path = path, color = color)
    }
}

/**
 * Dibuja la línea de Electrocardiograma (complejo P-Q-R-S-T) desplazándose en vivo
 */
@Composable
fun EcgWaveformCanvas(
    phase: Float,
    isTracking: Boolean,
    waveColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val midY = h * 0.55f

        // Línea base tenue de hospital
        drawLine(
            color = Color.White.copy(alpha = 0.08f),
            start = Offset(0f, midY),
            end = Offset(w, midY),
            strokeWidth = 1.dp.toPx()
        )

        val linePath = Path()
        val fillPath = Path()
        val steps = 95

        for (i in 0..steps) {
            val xRatio = i.toFloat() / steps
            val x = xRatio * w

            // Muestra 1.7 ciclos a lo largo de la pantalla desplazándose con `phase`
            val cyclePos = (xRatio * 1.7f - phase + 2f) % 1f

            val yOffset = if (isTracking) {
                ecgPqrstAmplitude(cyclePos) * (h * 0.44f)
            } else {
                // Onda sinusoidal suave cuando está buscando pulso
                sin((xRatio * 2f - phase) * 2.0 * Math.PI).toFloat() * (h * 0.16f)
            }

            val y = midY - yOffset
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, midY)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }

        fillPath.lineTo(w, midY)
        fillPath.close()

        // Relleno degradado bajo la curva ECG
        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(waveColor.copy(alpha = 0.28f), Color.Transparent),
                startY = 0f,
                endY = h
            )
        )

        // Trazo principal de la onda ECG
        drawPath(
            path = linePath,
            color = waveColor,
            style = Stroke(
                width = 2.2.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
        )

        // Punto láser brillante en el extremo derecho de lectura
        val headCycle = (1.7f - phase + 2f) % 1f
        val headOffset = if (isTracking) {
            ecgPqrstAmplitude(headCycle) * (h * 0.44f)
        } else {
            sin((2f - phase) * 2.0 * Math.PI).toFloat() * (h * 0.16f)
        }
        val headPos = Offset(w, midY - headOffset)

        drawCircle(
            color = waveColor.copy(alpha = 0.45f),
            radius = 5.5.dp.toPx(),
            center = headPos
        )
        drawCircle(
            color = Color.White,
            radius = 2.3.dp.toPx(),
            center = headPos
        )
    }
}

/**
 * Función matemática que modela el pulso P-Q-R-S-T de un electrocardiograma real
 */
private fun ecgPqrstAmplitude(t: Float): Float = when {
    // Onda P (pequeña elevación auricular)
    t in 0.18f..0.28f -> {
        val p = (t - 0.18f) / 0.10f
        0.22f * sin(p * Math.PI).toFloat()
    }
    // Valle Q (descenso rápido previo al pico)
    t in 0.34f..0.38f -> {
        val p = (t - 0.34f) / 0.04f
        -0.25f * sin(p * Math.PI).toFloat()
    }
    // Pico R (disparo principal alto del ventrículo)
    t in 0.38f..0.45f -> {
        val p = (t - 0.38f) / 0.07f
        1.0f * sin(p * Math.PI).toFloat()
    }
    // Valle S (caída negativa tras el pico R)
    t in 0.45f..0.50f -> {
        val p = (t - 0.45f) / 0.05f
        -0.38f * sin(p * Math.PI).toFloat()
    }
    // Onda T (recuperación suave ventricular)
    t in 0.60f..0.76f -> {
        val p = (t - 0.60f) / 0.16f
        0.32f * sin(p * Math.PI).toFloat()
    }
    else -> 0f
}

// =========================================================================================
// 5. CUESTIONARIO CIRCULAR PASO A PASO
// =========================================================================================

@Composable
fun QuestionnaireScreen(onSubmit: (stress: Int, focus: Int) -> Unit) {
    var currentStep by remember { mutableStateOf(1) }
    var stressLevel by remember { mutableStateOf(50f) }
    var focusLevel by remember { mutableStateOf(50f) }

    Crossfade(targetState = currentStep, label = "StepTransition") { step ->
        if (step == 1) {
            val stressColor = lerpColor3(
                start = Color(0xFF4DB6AC),
                mid = Color(0xFFFFB74D),
                end = Color(0xFFFF5252),
                fraction = stressLevel / 100f
            )
            CircularQuestionPage(
                stepIndex = 1,
                totalSteps = 2,
                question = "¿Qué nivel de estrés sentías antes del aviso?",
                descriptor = getStressDescriptor(stressLevel.roundToInt()),
                value = stressLevel,
                onValueChange = { stressLevel = it },
                buttonText = "Siguiente →",
                accentColor = stressColor,
                onButtonClick = { currentStep = 2 }
            )
        } else {
            val focusColor = lerpColor3(
                start = Color(0xFF9575CD),
                mid = Color(0xFF4DD0E1),
                end = Color(0xFF00E676),
                fraction = focusLevel / 100f
            )
            CircularQuestionPage(
                stepIndex = 2,
                totalSteps = 2,
                question = "¿En qué medida estabas concentrado en tu tarea?",
                descriptor = getFocusDescriptor(focusLevel.roundToInt()),
                value = focusLevel,
                onValueChange = { focusLevel = it },
                buttonText = "Guardar ✓",
                accentColor = focusColor,
                onButtonClick = {
                    onSubmit(stressLevel.roundToInt(), focusLevel.roundToInt())
                }
            )
        }
    }
}

@Composable
fun CircularQuestionPage(
    stepIndex: Int,
    totalSteps: Int,
    question: String,
    descriptor: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    buttonText: String,
    accentColor: Color,
    onButtonClick: () -> Unit
) {
    val startAngle = 135f
    val sweepAngle = 270f

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        accentColor.copy(alpha = 0.16f),
                        Color(0xFF080A0F)
                    )
                )
            )
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    updateValueFromTouch(offset, size, startAngle, sweepAngle)?.let {
                        onValueChange(it)
                    }
                }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    change.consume()
                    updateValueFromTouch(change.position, size, startAngle, sweepAngle)?.let {
                        onValueChange(it)
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(8.dp)) {
            val strokeWidth = 11.dp.toPx()
            val diameter = size.minDimension - strokeWidth
            val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
            val arcSize = Size(diameter, diameter)
            val center = Offset(size.width / 2f, size.height / 2f)
            val radius = diameter / 2f

            drawArc(
                color = Color(0xFF222834),
                startAngle = startAngle,
                sweepAngle = sweepAngle,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
            )

            for (i in 0..20) {
                val tickFraction = i / 20f
                val tickAngle = Math.toRadians((startAngle + tickFraction * sweepAngle).toDouble())
                val isMajor = i % 5 == 0
                val innerR = radius - strokeWidth * (if (isMajor) 1.15f else 0.9f)
                val outerR = radius - strokeWidth * 0.65f
                val startPt = Offset(
                    center.x + (innerR * cos(tickAngle)).toFloat(),
                    center.y + (innerR * sin(tickAngle)).toFloat()
                )
                val endPt = Offset(
                    center.x + (outerR * cos(tickAngle)).toFloat(),
                    center.y + (outerR * sin(tickAngle)).toFloat()
                )
                drawLine(
                    color = if (isMajor) Color.White.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.15f),
                    start = startPt,
                    end = endPt,
                    strokeWidth = if (isMajor) 2.dp.toPx() else 1.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            val activeSweep = (value / 100f) * sweepAngle
            drawArc(
                color = accentColor,
                startAngle = startAngle,
                sweepAngle = activeSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
            )

            val angleRad = Math.toRadians((startAngle + activeSweep).toDouble())
            val thumbCenter = Offset(
                center.x + (radius * cos(angleRad)).toFloat(),
                center.y + (radius * sin(angleRad)).toFloat()
            )

            drawCircle(
                color = accentColor.copy(alpha = 0.35f),
                radius = strokeWidth * 1.15f,
                center = thumbCenter
            )
            drawCircle(
                color = Color.White,
                radius = strokeWidth * 0.68f,
                center = thumbCenter
            )
            drawCircle(
                color = accentColor,
                radius = strokeWidth * 0.38f,
                center = thumbCenter
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 26.dp, vertical = 10.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (i in 1..totalSteps) {
                    Box(
                        modifier = Modifier
                            .height(5.dp)
                            .width(if (i == stepIndex) 14.dp else 5.dp)
                            .background(
                                color = if (i == stepIndex) accentColor else Color.DarkGray,
                                shape = CircleShape
                            )
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = question,
                textAlign = TextAlign.Center,
                fontSize = 11.sp,
                lineHeight = 13.sp,
                color = Color(0xFFECEFF1),
                maxLines = 2
            )

            Text(
                text = "${value.roundToInt()}",
                fontSize = 32.sp,
                fontWeight = FontWeight.ExtraBold,
                color = Color.White
            )

            Box(
                modifier = Modifier
                    .background(
                        color = accentColor.copy(alpha = 0.2f),
                        shape = RoundedCornerShape(50)
                    )
                    .padding(horizontal = 10.dp, vertical = 2.dp)
            ) {
                Text(
                    text = descriptor,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = accentColor
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Button(
                onClick = onButtonClick,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(backgroundColor = accentColor),
                modifier = Modifier
                    .height(30.dp)
                    .width(96.dp)
            ) {
                Text(
                    text = buttonText,
                    fontSize = 11.sp,
                    color = Color(0xFF090C10),
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

// =========================================================================================
// 6. FUNCIONES AUXILIARES DE DISEÑO Y MATEMÁTICAS
// =========================================================================================

private fun lerpColor3(start: Color, mid: Color, end: Color, fraction: Float): Color {
    val f = fraction.coerceIn(0f, 1f)
    return if (f < 0.5f) {
        lerp(start, mid, f * 2f)
    } else {
        lerp(mid, end, (f - 0.5f) * 2f)
    }
}

private fun getStressDescriptor(value: Int): String = when {
    value == 0 -> "0 · Nada de estrés"
    value < 25 -> "Estrés muy bajo"
    value < 50 -> "Estrés leve"
    value < 75 -> "Estrés moderado"
    value < 100 -> "Estrés muy alto"
    else -> "100 · El peor estrés"
}

private fun getFocusDescriptor(value: Int): String = when {
    value == 0 -> "0 · Mente en otra parte"
    value < 25 -> "Muy distraído"
    value < 50 -> "Algo distraído"
    value < 75 -> "Bastante enfocado"
    value < 100 -> "Muy concentrado"
    else -> "100 · Totalmente concentrado"
}

private fun updateValueFromTouch(
    touch: Offset,
    size: IntSize,
    startAngle: Float,
    sweepAngle: Float
): Float? {
    val centerX = size.width / 2f
    val centerY = size.height / 2f
    val dx = touch.x - centerX
    val dy = touch.y - centerY

    val distanceFromCenter = sqrt(dx * dx + dy * dy)
    val minDimension = minOf(size.width, size.height).toFloat()
    if (distanceFromCenter < minDimension * 0.25f) return null

    var angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
    if (angle < 0f) angle += 360f

    var relativeAngle = (angle - startAngle + 360f) % 360f

    if (relativeAngle > sweepAngle) {
        val deadZoneMid = sweepAngle + (360f - sweepAngle) / 2f
        relativeAngle = if (relativeAngle < deadZoneMid) sweepAngle else 0f
    }

    return ((relativeAngle / sweepAngle) * 100f).coerceIn(0f, 100f)
}