package com.um.feri.cs.pora.mapkotlinexample

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.view.View
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.LocationSettingsRequest
import com.google.android.gms.location.Priority
import com.um.feri.cs.pora.mapkotlinexample.databinding.ActivityMainBinding
import com.um.feri.cs.pora.mapkotlinexample.location.LocationProviderChangedReceiver
import com.um.feri.cs.pora.mapkotlinexample.location.MyEventLocationSettingsChange
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.OnMapReadyCallback
import org.maplibre.android.plugins.annotation.FillManager
import org.maplibre.android.plugins.annotation.FillOptions
import org.maplibre.android.plugins.annotation.Line
import org.maplibre.android.plugins.annotation.LineManager
import org.maplibre.android.plugins.annotation.LineOptions
import org.maplibre.android.plugins.annotation.Symbol
import org.maplibre.android.plugins.annotation.SymbolManager
import org.maplibre.android.plugins.annotation.SymbolOptions
import org.maplibre.android.utils.ColorUtils
import timber.log.Timber
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class MainActivity : AppCompatActivity(), OnMapReadyCallback {

    companion object {
        // ~15–16: ulice / imena v Mariboru; 18+ je že nivo stavb
        private const val DEFAULT_ZOOM = 15.5
        private const val ICON_POSITION = "icon-position"
        private const val RANDOM_STEP_DEG = 0.001 // ~100 m
    }

    private val locationRequest: LocationRequest
    private val locationCallback: LocationCallback
    private val permissionLauncher: ActivityResultLauncher<Array<String>>
    private val locationSettingsLauncher: ActivityResultLauncher<IntentSenderRequest>

    init {
        locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(500L)
            .setMinUpdateDistanceMeters(10f)
            .setMaxUpdateDelayMillis(1000L)
            .build()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(locationResult: LocationResult) {
                locationResult.lastLocation?.let { updateLocation(it) }
            }
        }

        permissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->
            // Android 12+: user can grant only approximate (coarse) location
            val granted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            Timber.d("Location permission granted $granted")
            if (granted) initCheckLocationSettings()
        }

        // Replaces deprecated startResolutionForResult + onActivityResult
        locationSettingsLauncher = registerForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult()
        ) { result ->
            Timber.d("Location settings result ${result.resultCode}")
            if (result.resultCode == RESULT_OK) startLocationTracking()
        }
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var mapView: MapView
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private val providerChangedReceiver: BroadcastReceiver = LocationProviderChangedReceiver()

    private var mapLibreMap: MapLibreMap? = null
    private var symbolManager: SymbolManager? = null
    private var lineManager: LineManager? = null
    private var fillManager: FillManager? = null

    private var currentPoint: LatLng = LatLng(46.55951, 15.63970) // Maribor
    private var marker: Symbol? = null
    private var path: Line? = null
    private val pathPoints = ArrayList<LatLng>()

    private var locationReady = false // permissions + settings OK
    private var requestingLocationUpdates = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        ContextCompat.registerReceiver(
            this,
            providerChangedReceiver,
            IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // Must be called before inflating a layout that contains MapView
        MapLibre.getInstance(this)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        mapView = binding.mapView
        mapView.onCreate(savedInstanceState)
        mapView.getMapAsync(this)

        // INTERNET / ACCESS_NETWORK_STATE are normal permissions (manifest only)
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        )
    }

    override fun onMapReady(map: MapLibreMap) {
        mapLibreMap = map
        map.uiSettings.isCompassEnabled = false // enabled via "Com." button
        map.cameraPosition = CameraPosition.Builder()
            .target(currentPoint)
            .zoom(DEFAULT_ZOOM)
            .build()

        // Image must be added after the remote style loads (Builder.withImage gets lost with fromUri)
        map.setStyle(getString(R.string.map_style_url)) { style ->
            style.addImage(ICON_POSITION, createPositionBitmap())

            symbolManager = SymbolManager(mapView, map, style).apply {
                iconAllowOverlap = true
                iconIgnorePlacement = true
            }
            lineManager = LineManager(mapView, map, style)
            fillManager = FillManager(mapView, map, style)

            // Location may have arrived before the style was ready
            moveMarkerTo(currentPoint)
        }
    }

    override fun onStart() {
        super.onStart()
        EventBus.getDefault().register(this)
        mapView.onStart()
    }

    override fun onResume() {
        super.onResume()
        mapView.onResume()
        if (locationReady) startLocationUpdates()
    }

    override fun onPause() {
        super.onPause()
        stopLocationUpdates()
        mapView.onPause()
    }

    override fun onStop() {
        super.onStop()
        EventBus.getDefault().unregister(this)
        mapView.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        mapView.onLowMemory()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(providerChangedReceiver)
        symbolManager?.onDestroy()
        lineManager?.onDestroy()
        fillManager?.onDestroy()
        mapView.onDestroy()
    }

    // ---------- Location ----------

    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onMsg(status: MyEventLocationSettingsChange) {
        if (status.on) {
            startLocationTracking()
        } else {
            Timber.i("GPS turned off")
            stopLocationUpdates()
        }
    }

    private fun initCheckLocationSettings() {
        val request = LocationSettingsRequest.Builder()
            .addLocationRequest(locationRequest)
            .build()
        LocationServices.getSettingsClient(this)
            .checkLocationSettings(request)
            .addOnSuccessListener {
                Timber.d("Location settings OK")
                MyEventLocationSettingsChange.globalState = true
                startLocationTracking()
            }
            .addOnFailureListener { exception ->
                if (exception is ResolvableApiException) {
                    // Show system dialog "Turn on location"
                    locationSettingsLauncher.launch(
                        IntentSenderRequest.Builder(exception.resolution).build()
                    )
                } else {
                    Timber.w(exception, "Location settings cannot be resolved")
                }
            }
    }

    private fun startLocationTracking() {
        if (!locationReady) {
            locationReady = true
            readLastKnownLocation()
        }
        startLocationUpdates()
    }

    @SuppressLint("MissingPermission") // permissions are checked before locationReady = true
    private fun readLastKnownLocation() {
        fusedLocationClient.lastLocation
            .addOnSuccessListener { location: Location? ->
                location?.let { updateLocation(it) }
            }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (requestingLocationUpdates) return
        requestingLocationUpdates = true
        fusedLocationClient.requestLocationUpdates(
            locationRequest,
            locationCallback,
            Looper.getMainLooper()
        )
    }

    private fun stopLocationUpdates() {
        if (!requestingLocationUpdates) return
        requestingLocationUpdates = false
        fusedLocationClient.removeLocationUpdates(locationCallback)
    }

    private fun updateLocation(newLocation: Location) {
        binding.tvLat.text = newLocation.latitude.toString()
        binding.tvLon.text = newLocation.longitude.toString()
        currentPoint = LatLng(newLocation.latitude, newLocation.longitude)
        moveMarkerTo(currentPoint)
        mapLibreMap?.animateCamera(CameraUpdateFactory.newLatLng(currentPoint))
    }

    // ---------- Map objects ----------

    private fun moveMarkerTo(point: LatLng) {
        val manager = symbolManager ?: return
        val m = marker
        if (m == null) {
            marker = manager.create(
                SymbolOptions()
                    .withLatLng(point)
                    .withIconImage(ICON_POSITION)
                    .withIconAnchor("bottom") // tip of the pin sits on the coordinate
            )
        } else {
            m.latLng = point
            manager.update(m)
        }
    }

    private fun randomStep(from: LatLng, moveLon: Boolean = true): LatLng = LatLng(
        from.latitude + (Random.nextDouble() - 0.5) * RANDOM_STEP_DEG,
        if (moveLon) from.longitude + (Random.nextDouble() - 0.5) * RANDOM_STEP_DEG else from.longitude
    )

    /** Classic map pin (oblaček) with semi-transparent magenta fill. */
    private fun createPositionBitmap(): Bitmap {
        val density = resources.displayMetrics.density
        val width = (40 * density).toInt().coerceAtLeast(48)
        val height = (56 * density).toInt().coerceAtLeast(68)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        val cx = width / 2f
        val headRadius = width * 0.32f
        val headCy = headRadius + width * 0.08f
        val tipY = height - width * 0.04f

        // Teardrop: circle + triangle to the tip
        val pin = Path().apply {
            addCircle(cx, headCy, headRadius, Path.Direction.CW)
            moveTo(cx - headRadius * 0.72f, headCy + headRadius * 0.55f)
            lineTo(cx, tipY)
            lineTo(cx + headRadius * 0.72f, headCy + headRadius * 0.55f)
            close()
        }

        paint.style = Paint.Style.FILL
        paint.color = Color.argb(140, 255, 0, 255)
        canvas.drawPath(pin, paint)

        paint.style = Paint.Style.STROKE
        paint.color = Color.argb(220, 180, 0, 180)
        paint.strokeWidth = width * 0.045f
        canvas.drawPath(pin, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.argb(200, 255, 255, 255)
        canvas.drawCircle(cx, headCy, headRadius * 0.38f, paint)

        return bitmap
    }

    /** Approximate circle around center (same role as OSMDroid Polygon.pointsAsCircle). */
    private fun circlePoints(center: LatLng, radiusMeters: Double, steps: Int = 64): List<LatLng> {
        val metersPerDegLat = 111_320.0
        val metersPerDegLon = metersPerDegLat * cos(Math.toRadians(center.latitude))
        val points = (0 until steps).map { i ->
            val angle = 2.0 * Math.PI * i / steps
            LatLng(
                center.latitude + radiusMeters * cos(angle) / metersPerDegLat,
                center.longitude + radiusMeters * sin(angle) / metersPerDegLon
            )
        }
        return points + points.first() // close ring
    }

    // ---------- Buttons ----------

    fun onClickDraw1(view: View?) {
        currentPoint = randomStep(currentPoint, moveLon = false)
        moveMarkerTo(currentPoint)
        mapLibreMap?.animateCamera(CameraUpdateFactory.newLatLng(currentPoint))
    }

    fun onClickDrawArea(view: View?) {
        val manager = fillManager ?: return
        currentPoint = randomStep(currentPoint, moveLon = false)
        val radiusMeters = 40.0 + Random.nextInt(100)
        manager.create(
            FillOptions()
                .withLatLngs(listOf(circlePoints(currentPoint, radiusMeters)))
                .withFillColor(ColorUtils.colorToRgbaString(Color.argb(60, 50, 50, 50)))
                .withFillOutlineColor(ColorUtils.colorToRgbaString(Color.GREEN))
        )
        mapLibreMap?.animateCamera(CameraUpdateFactory.newLatLng(currentPoint))
    }

    fun onClickDraw3(view: View?) {
        val map = mapLibreMap ?: return
        // Compass hides by default when bearing == north
        map.uiSettings.apply {
            isCompassEnabled = true
            setCompassFadeFacingNorth(false)
            isRotateGesturesEnabled = true
        }
        val pos = map.cameraPosition
        map.animateCamera(
            CameraUpdateFactory.newCameraPosition(
                CameraPosition.Builder(pos)
                    .bearing(if (pos.bearing == 0.0) 45.0 else 0.0)
                    .build()
            )
        )
    }

    fun onClickDrawAddLinePoint(view: View?) {
        val manager = lineManager ?: return

        // First click: current position + new point; afterwards only the new point
        if (pathPoints.isEmpty()) pathPoints.add(currentPoint)
        currentPoint = randomStep(currentPoint)
        pathPoints.add(currentPoint)

        val line = path
        if (line == null) {
            path = manager.create(
                LineOptions()
                    .withLatLngs(ArrayList(pathPoints))
                    .withLineColor(ColorUtils.colorToRgbaString(Color.RED))
                    .withLineWidth(5f)
            )
        } else {
            line.latLngs = ArrayList(pathPoints)
            manager.update(line)
        }

        moveMarkerTo(currentPoint)
        mapLibreMap?.animateCamera(CameraUpdateFactory.newLatLng(currentPoint))
    }
}
