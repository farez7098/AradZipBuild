package com.arad.navigator

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.*
import android.provider.ContactsContract
import android.provider.MediaStore
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.telephony.SmsManager
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.arad.navigator.databinding.ActivityMainBinding
import com.google.android.gms.location.*
import com.google.android.material.chip.Chip
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.annotations.Marker
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.annotations.PolylineOptions
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.offline.*
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit
import kotlin.math.*

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        const val NESHAN_API_KEY = "Service.510c3100ea9d45b59b46976f3a80ef5a"
    }

    private lateinit var binding: ActivityMainBinding
    private var mapLibreMap: MapLibreMap? = null
    private var tts: TextToSpeech? = null
    private var isSystemPersianTtsSupported = false
    private var onlineVoicePlayer: MediaPlayer? = null
    private var musicPlayer: MediaPlayer? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private lateinit var fusedLocationClient: FusedLocationProviderClient

    private var currentLocation: LatLng? = null
    private var lastTrackedLocation: Location? = null
    private var myLocationMarker: Marker? = null
    private var destinationLocation: LatLng? = null
    private var activeRoutePoints: List<LatLng> = emptyList()

    private var isNavigating = false
    private var isFullRouteOverview = false
    private var isSoftWhisperMode = false
    private var firstGpsFixDone = false
    private var drivingStartTime = 0L
    private var lastRerouteTime = 0L
    private var lastEtaVoiceTime = 0L

    private var avoidTrafficZone = true
    private var avoidPollutionZone = true
    private var routePreference = "fastest"
    private var vehicleType = "car"
    private var isOfflineMode = false
    private var isFatigueAlertEnabled = true

    private var awaitingMusicGenre = false
    private var musicDialog: AlertDialog? = null
    private var searchDebounceRunnable: Runnable? = null
    private val handler = Handler(Looper.getMainLooper())

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    data class PlaceCandidate(val title: String, val address: String, val lat: Double, val lng: Double, val distanceMeters: Float)
    private val currentSearchCandidates = mutableListOf<PlaceCandidate>()

    data class RouteOption(val label: String, val distText: String, val durText: String, val points: List<LatLng>, val steps: List<NavStep>)
    private val availableRouteOptions = mutableListOf<RouteOption>()

    data class NavStep(val instruction: String, val startLat: Double, val startLng: Double, var announcedFar: Boolean = false, var announcedNear: Boolean = false)
    private val navSteps = mutableListOf<NavStep>()

    data class RoadAlert(val lat: Double, val lng: Double, val type: String, val speedLimit: Int, var alerted: Boolean = false)
    private val roadAlerts = mutableListOf<RoadAlert>()

    private val pickImageLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            binding.imgFamily.setImageURI(it)
            getSharedPreferences("AradPrefs", Context.MODE_PRIVATE).edit().putString("family_photo_uri", it.toString()).apply()
            speak("عکس عزیزانت ثبت شد رفیق. همیشه به سلامت برگردی.")
        }
    }

    private val pickAudioLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { playAudioFromUri(it, "آهنگ انتخابی شما") }
    }

    private val pickContactLauncher = registerForActivityResult(ActivityResultContracts.PickContact()) { uri: Uri? ->
        uri?.let { handlePickedContactForLiveLocation(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        tts = TextToSpeech(this, this)
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        ensureMyFamilyShareCode()
        loadSettings()
        loadSavedFamilyPhoto()
        setupMap(savedInstanceState)
        setupPoiChips()
        setupLiveSearchAutocomplete()
        setupMainMenuListeners()
        setupNavigationListeners()
        requestAppPermissions()
        startFatigueMonitor()
        startFamilyBackgroundBroadcast()
    }

    // =========================================================================
    // موتور صوتی دوگانه تضمینی (حل قطعی مشکل سکوت و پخش صدای فارسی)
    // =========================================================================
    private fun speak(text: String) {
        runOnUiThread { Toast.makeText(this, "🔊 $text", Toast.LENGTH_SHORT).show() }
        musicPlayer?.setVolume(0.15f, 0.15f)
        handler.postDelayed({ musicPlayer?.setVolume(0.45f, 0.45f) }, 4500)

        if (isSystemPersianTtsSupported && tts != null) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ARAD_TTS")
        } else {
            playOnlinePersianVoiceFallback(text)
        }
    }

    private fun playOnlinePersianVoiceFallback(text: String) {
        try {
            onlineVoicePlayer?.release()
            val cleanText = Uri.encode(text.take(190))
            val url = "https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=fa&q=$cleanText"
            onlineVoicePlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .build()
                )
                setDataSource(url)
                setVolume(1.0f, 1.0f)
                prepareAsync()
                setOnPreparedListener { start() }
                setOnCompletionListener { release() }
                setOnErrorListener { mp, _, _ -> mp.release(); true }
            }
        } catch (_: Exception) {}
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.setSpeechRate(0.95f)
            val resIr = tts?.setLanguage(Locale("fa", "IR"))
            val resFa = if (resIr == TextToSpeech.LANG_MISSING_DATA || resIr == TextToSpeech.LANG_NOT_SUPPORTED) tts?.setLanguage(Locale("fa")) else resIr
            isSystemPersianTtsSupported = (resFa != TextToSpeech.LANG_MISSING_DATA && resFa != TextToSpeech.LANG_NOT_SUPPORTED)
        }
    }

    // =========================================================================
    // جستجوی زنده با نمایش چند پیشنهاد (دقیقاً مثل نشان)
    // =========================================================================
    private fun setupLiveSearchAutocomplete() {
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchDebounceRunnable?.let { handler.removeCallbacks(it) }
                val q = s?.toString()?.trim() ?: ""
                if (q.length < 2) {
                    binding.cardSearchSuggestions.visibility = View.GONE
                    return
                }
                searchDebounceRunnable = Runnable { fetchSearchSuggestionsList(q) }
                handler.postDelayed(searchDebounceRunnable!!, 450L)
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.lvSearchSuggestions.setOnItemClickListener { _, _, position, _ ->
            if (position < currentSearchCandidates.size) {
                val chosen = currentSearchCandidates[position]
                binding.cardSearchSuggestions.visibility = View.GONE
                binding.etSearch.setText(chosen.title)
                hideKeyboard()
                setDestinationAndRoute(LatLng(chosen.lat, chosen.lng), chosen.title)
                speak("مقصد ${chosen.title} انتخاب شد رفیق. دکمه شروع رو بزن تا بریم.")
            }
        }
    }

    private fun fetchSearchSuggestionsList(query: String) {
        if (isOfflineMode) return
        val userPos = currentLocation ?: LatLng(35.6892, 51.3890)
        val url = "https://api.neshan.org/v1/search?term=${Uri.encode(query)}&lat=${userPos.latitude}&lng=${userPos.longitude}"
        val req = Request.Builder().url(url).header("Api-Key", NESHAN_API_KEY).build()

        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string() ?: return
                try {
                    val items = JSONObject(body).getJSONArray("items")
                    val userLoc = Location("").apply { latitude = userPos.latitude; longitude = userPos.longitude }
                    val list = mutableListOf<PlaceCandidate>()

                    for (i in 0 until min(items.length(), 8)) {
                        val item = items.getJSONObject(i)
                        val title = item.getString("title")
                        val addr = item.optString("address", item.optString("neighbourhood", "ایران"))
                        val locObj = item.getJSONObject("location")
                        val lat = locObj.getDouble("y")
                        val lng = locObj.getDouble("x")
                        val dist = userLoc.distanceTo(Location("").apply { latitude = lat; longitude = lng })
                        list.add(PlaceCandidate(title, addr, lat, lng, dist))
                    }

                    // مرتب‌سازی بر اساس نزدیک‌ترین فاصله به کاربر
                    list.sortBy { it.distanceMeters }

                    runOnUiThread {
                        currentSearchCandidates.clear()
                        currentSearchCandidates.addAll(list)
                        if (list.isNotEmpty()) {
                            val displayStrings = list.map { c ->
                                val dStr = if (c.distanceMeters >= 1000) String.format("%.1f کیلومتر", c.distanceMeters / 1000f) else "${c.distanceMeters.toInt()} متر"
                                "📍 ${c.title} ($dStr)\n    ${c.address}"
                            }
                            binding.lvSearchSuggestions.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_list_item_1, displayStrings)
                            binding.cardSearchSuggestions.visibility = View.VISIBLE
                        } else {
                            binding.cardSearchSuggestions.visibility = View.GONE
                        }
                    }
                } catch (_: Exception) {}
            }
        })
    }

    // جستجوی مکان‌های اطراف (پمپ بنزین، مسجد و...) با نمایش چند پیشنهاد نزدیک‌ترین موارد
    private fun setupPoiChips() {
        val places = listOf(
            "⛽ پمپ بنزین" to "پمپ بنزین",
            "🔥 پمپ گاز CNG" to "جایگاه CNG",
            "🏥 بیمارستان" to "بیمارستان",
            "🕌 مسجد" to "مسجد",
            "🛏️ استراحتگاه" to "مجتمع رفاهی",
            "🏧 عابر بانک" to "عابر بانک",
            "🅿️ پارکینگ" to "پارکینگ",
            "💊 داروخانه" to "داروخانه",
            "🔧 تعمیرگاه" to "تعمیرگاه خودرو",
            "🛒 سوپر مارکت" to "سوپرمارکت"
        )
        for ((label, term) in places) {
            binding.layoutPoiChips.addView(Chip(this).apply {
                text = label
                setOnClickListener { showNearestPoiSelectionDialog(term) }
            })
        }
    }

    private fun showNearestPoiSelectionDialog(term: String) {
        val userPos = currentLocation
        if (userPos == null) {
            speak("صبر کن موقعیتت رو پیدا کنم رفیق.")
            return
        }
        speak("دارم نزدیک‌ترین $term های اطرافت رو پیدا می‌کنم...")
        val url = "https://api.neshan.org/v1/search?term=${Uri.encode(term)}&lat=${userPos.latitude}&lng=${userPos.longitude}"
        client.newCall(Request.Builder().url(url).header("Api-Key", NESHAN_API_KEY).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string() ?: return
                try {
                    val items = JSONObject(body).getJSONArray("items")
                    val userLoc = Location("").apply { latitude = userPos.latitude; longitude = userPos.longitude }
                    val candidates = mutableListOf<PlaceCandidate>()
                    for (i in 0 until min(items.length(), 6)) {
                        val item = items.getJSONObject(i)
                        val loc = item.getJSONObject("location")
                        val lat = loc.getDouble("y"); val lng = loc.getDouble("x")
                        val d = userLoc.distanceTo(Location("").apply { latitude = lat; longitude = lng })
                        candidates.add(PlaceCandidate(item.getString("title"), item.optString("address", ""), lat, lng, d))
                    }
                    candidates.sortBy { it.distanceMeters }
                    if (candidates.isEmpty()) return

                    val labels = candidates.map { c ->
                        val dStr = if (c.distanceMeters >= 1000) String.format("%.1f کیلومتر", c.distanceMeters / 1000f) else "${c.distanceMeters.toInt()} متر"
                        "📍 ${c.title} — فاصله: $dStr\n   (${c.address})"
                    }.toTypedArray()

                    runOnUiThread {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("نزدیک‌ترین $term ها به شما")
                            .setItems(labels) { _, which ->
                                val chosen = candidates[which]
                                setDestinationAndRoute(LatLng(chosen.lat, chosen.lng), chosen.title)
                                speak("مسیریابی به ${chosen.title} آماده شد رفیق.")
                            }
                            .show()
                    }
                } catch (_: Exception) {}
            }
        })
    }

    // =========================================================================
    // مسیریابی چندمسیره نشان (پیشنهاد چند مسیر جایگزین)
    // =========================================================================
    private fun calculateRoute(start: LatLng, end: LatLng) {
        val cacheKey = "${String.format(Locale.US, "%.3f", start.latitude)}_${String.format(Locale.US, "%.3f", start.longitude)}_${String.format(Locale.US, "%.3f", end.latitude)}_${String.format(Locale.US, "%.3f", end.longitude)}"
        if (isOfflineMode) {
            val cached = getSharedPreferences("AradOfflineRoutes", Context.MODE_PRIVATE).getString(cacheKey, null)
            if (cached != null) {
                val arr = JSONArray(cached); val pts = ArrayList<LatLng>()
                for (i in 0 until arr.length()) { val p = arr.getJSONArray(i); pts.add(LatLng(p.getDouble(0), p.getDouble(1))) }
                drawRouteOnMap(pts)
            } else drawRouteOnMap(listOf(start, end))
            return
        }

        val type = if (vehicleType == "motorcycle") "motorcycle" else "car"
        val url = "https://api.neshan.org/v4/direction?type=$type&origin=${start.latitude},${start.longitude}&destination=${end.latitude},${end.longitude}&avoidTrafficZone=$avoidTrafficZone&avoidOddEvenZone=$avoidPollutionZone&alternative=true"

        client.newCall(Request.Builder().url(url).header("Api-Key", NESHAN_API_KEY).build()).enqueue(object : Callback {
            override fun onFailure(c: Call, e: IOException) {}
            override fun onResponse(c: Call, r: Response) {
                try {
                    val routes = JSONObject(r.body?.string() ?: "").getJSONArray("routes")
                    if (routes.length() > 0) {
                        availableRouteOptions.clear()
                        for (rIdx in 0 until routes.length()) {
                            val rObj = routes.getJSONObject(rIdx)
                            val leg = rObj.getJSONArray("legs").getJSONObject(0)
                            val distTxt = leg.getJSONObject("distance").getString("text")
                            val durTxt = leg.getJSONObject("duration").getString("text")
                            val stepsJson = leg.getJSONArray("steps")
                            val stepList = mutableListOf<NavStep>()
                            for (sIdx in 0 until stepsJson.length()) {
                                val st = stepsJson.getJSONObject(sIdx)
                                val sl = st.getJSONArray("start_location")
                                stepList.add(NavStep(st.optString("instruction", "در مسیر مستقیم ادامه بده"), sl.getDouble(1), sl.getDouble(0)))
                            }
                            val pts = decodePolyline(rObj.getJSONObject("overview_polyline").getString("points"))
                            val rLabel = if (rIdx == 0) "مسیر پیشنهادی اول (سریع‌ترین)" else "مسیر جایگزین ${rIdx + 1}"
                            availableRouteOptions.add(RouteOption(rLabel, distTxt, durTxt, pts, stepList))
                        }

                        val primary = availableRouteOptions[0]
                        navSteps.clear()
                        navSteps.addAll(primary.steps)
                        saveRouteToOfflineCache(cacheKey, primary.points)
                        runOnUiThread {
                            drawRouteOnMap(primary.points)
                            binding.btnAltRoutes.text = "🔀 ${availableRouteOptions.size} مسیر"
                        }
                    }
                } catch (_: Exception) {}
            }
        })
    }

    private fun showAlternativeRoutesDialog() {
        if (availableRouteOptions.size <= 1) {
            speak("در حال حاضر بهترین مسیر روی نقشه رسم شده رفیق.")
            return
        }
        val items = availableRouteOptions.map { "${it.label}\n⏱️ زمان: ${it.durText} | 📏 مسافت: ${it.distText}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("انتخاب از بین مسیرهای پیشنهادی")
            .setItems(items) { _, which ->
                val chosen = availableRouteOptions[which]
                navSteps.clear()
                navSteps.addAll(chosen.steps)
                mapLibreMap?.clear()
                currentLocation?.let { myLocationMarker = mapLibreMap?.addMarker(MarkerOptions().position(it).title("خودروی من")) }
                destinationLocation?.let { mapLibreMap?.addMarker(MarkerOptions().position(it).title("مقصد")) }
                drawRouteOnMap(chosen.points)
                speak("${chosen.label} انتخاب شد رفیق.")
            }
            .show()
    }

    // =========================================================================
    // بقیه متدهای مدیریتی، خانواده، HUD، سلامت خودرو و آفلاین
    // =========================================================================
    private fun ensureMyFamilyShareCode() {
        val prefs = getSharedPreferences("AradPrefs", Context.MODE_PRIVATE)
        if (!prefs.contains("my_family_code")) prefs.edit().putString("my_family_code", "ARAD-" + (100000..999999).random()).apply()
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences("AradPrefs", Context.MODE_PRIVATE)
        avoidTrafficZone = prefs.getBoolean("avoid_traffic", true)
        avoidPollutionZone = prefs.getBoolean("avoid_pollution", true)
        routePreference = prefs.getString("route_pref", "fastest") ?: "fastest"
        isFatigueAlertEnabled = prefs.getBoolean("fatigue_alert", true)
        binding.switchFatigueAlert.isChecked = isFatigueAlertEnabled
        updateCarParkStatusText()
    }

    private fun requestAppPermissions() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS, Manifest.permission.SEND_SMS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms.add(Manifest.permission.READ_MEDIA_AUDIO) else perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 100)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startLocationUpdates()
    }

    private fun setupMainMenuListeners() {
        binding.cardMenuStartNav.setOnClickListener { isOfflineMode = false; openNavigationScreen() }
        binding.cardMenuOffline.setOnClickListener { showOfflineMenuDialog() }
        binding.cardMenuCarPark.setOnClickListener { showCarParkDialog() }
        binding.cardMenuFamilyTrack.setOnClickListener { showFamilyTrackingDialog() }
        binding.cardMenuSendLocation.setOnClickListener { showSendLiveLocationDialog() }
        binding.cardMenuSavedPlaces.setOnClickListener { showSavedPlacesManagerDialog() }
        binding.cardMenuCarHealth.setOnClickListener { showCarHealthAndServiceDialog() }
        binding.cardMenuSettings.setOnClickListener { showNavigationSettingsDialog() }
        binding.switchFatigueAlert.setOnCheckedChangeListener { _, isChecked ->
            isFatigueAlertEnabled = isChecked
            getSharedPreferences("AradPrefs", Context.MODE_PRIVATE).edit().putBoolean("fatigue_alert", isChecked).apply()
            speak(if (isChecked) "هشدار بیدارباش دو ساعته روشن شد رفیق." else "هشدار بیدارباش خاموش شد.")
        }
        binding.btnMenuLanguage.setOnClickListener { showLanguageSelectorDialog() }
        binding.btnMenuGuide.setOnClickListener { showFullAppGuideDialog() }
        binding.btnMenuSos.setOnClickListener { showRoadsideSosDialog() }
        binding.btnMenuAbout.setOnClickListener {
            AlertDialog.Builder(this).setTitle("درباره مسیریاب هوشمند آراد پرو")
                .setMessage("مسیریاب آراد پرو (نسخه ۷.۰ نهایی)\n\n• جستجوی زنده چندپیشنهادی و چندمسیره نشان\n• گوینده فارسی صمیمی با پشتیبان صوتی دوگانه\n• مسیریابی آفلاین واقعی و اشتراک موقعیت خانواده")
                .setPositiveButton("بسیار عالی", null).show()
        }
        binding.btnMenuContact.setOnClickListener {
            AlertDialog.Builder(this).setTitle("تماس با پشتیبانی")
                .setItems(arrayOf("📧 ایمیل: sj807002@gmail.com", "📱 تماس: 09107500643")) { _, w ->
                    if (w == 0) try { startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:sj807002@gmail.com"))) } catch (_: Exception) {}
                    else startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:09107500643")))
                }.show()
        }
    }

    private fun setupNavigationListeners() {
        binding.btnBackToMenu.setOnClickListener { backToMainMenu() }
        binding.btnBackToMenuFromNav.setOnClickListener { backToMainMenu() }
        binding.btnChangePhoto.setOnClickListener { pickImageLauncher.launch("image/*") }
        binding.btnVoiceMic.setOnClickListener { startVoiceRecognition() }
        binding.btnSavedList.setOnClickListener { showQuickSavedPickerInNav() }
        binding.fabRoadReport.setOnClickListener { showUserRoadReportDialog() }
        binding.fabHudMode.setOnClickListener { toggleHudWindshieldMode(true) }
        binding.btnExitHud.setOnClickListener { toggleHudWindshieldMode(false) }
        binding.fabMusic.setOnClickListener { openMusicGenreSelector() }
        binding.btnOverviewToggle.setOnClickListener { toggleFullRouteOverview() }
        binding.btnAltRoutes.setOnClickListener { showAlternativeRoutesDialog() }

        binding.fabSoftMode.setOnClickListener {
            isSoftWhisperMode = !isSoftWhisperMode
            speak(if (isSoftWhisperMode) "حالت زمزمه ملایم روشن شد رفیق." else "صدای دستیار به حالت عادی برگشت.")
        }

        binding.fabMyLocation.setOnClickListener {
            isFullRouteOverview = false
            binding.btnOverviewToggle.text = "🗺️ کل مسیر"
            currentLocation?.let { loc -> mapLibreMap?.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(loc).zoom(17.8).tilt(65.0).build())) }
        }

        binding.btnSearchGo.setOnClickListener {
            hideKeyboard(); binding.cardSearchSuggestions.visibility = View.GONE
            val q = binding.etSearch.text.toString().trim()
            if (q.isNotEmpty()) handleTextOrVoiceQuery(q)
        }

        binding.etSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                hideKeyboard(); binding.cardSearchSuggestions.visibility = View.GONE
                val q = v.text.toString().trim()
                if (q.isNotEmpty()) handleTextOrVoiceQuery(q)
                true
            } else false
        }

        binding.btnStartNavigation.setOnClickListener {
            if (destinationLocation == null) { speak("اول مقصد رو انتخاب کن رفیق."); return@setOnClickListener }
            if (!isNavigating) startActiveNavigation("بزن بریم رفیق! سفرت بی‌خطر.")
            else { isNavigating = false; binding.btnStartNavigation.text = "شروع مسیریابی"; binding.cardTurnBanner.visibility = View.GONE; binding.cardNavSearch.visibility = View.VISIBLE; speak("مسیریابی متوقف شد رفیق.") }
        }

        binding.chipGroupVehicle.setOnCheckedStateChangeListener { _, checkedIds ->
            vehicleType = when (checkedIds.firstOrNull()) { R.id.chipMoto -> "motorcycle"; R.id.chipBike -> "bike"; R.id.chipWalk -> "foot"; R.id.chipTransit -> "transit"; else -> "car" }
            currentLocation?.let { s -> destinationLocation?.let { e -> calculateRoute(s, e) } }
        }
    }

    private fun startActiveNavigation(welcomeSpeech: String) {
        isNavigating = true; isFullRouteOverview = false; binding.btnOverviewToggle.text = "🗺️ کل مسیر"
        drivingStartTime = System.currentTimeMillis(); lastEtaVoiceTime = System.currentTimeMillis()
        binding.btnStartNavigation.text = "توقف مسیریابی"; binding.cardTurnBanner.visibility = View.VISIBLE; binding.cardNavSearch.visibility = View.GONE
        speak(welcomeSpeech)
        destinationLocation?.let { if (!isOfflineMode) checkRouteWeatherForecast(it) }
    }

    private fun handleTextOrVoiceQuery(query: String) {
        val text = query.trim()
        if (awaitingMusicGenre) {
            awaitingMusicGenre = false
            when { text.contains("رپ") -> playMusicByGenre("rap", "آهنگ رپ"); text.contains("شاد") -> playMusicByGenre("happy", "آهنگ شاد"); text.contains("غمگین") -> playMusicByGenre("sad", "آهنگ غمگین"); text.contains("قدیمی") -> playMusicByGenre("classic", "آهنگ قدیمی"); else -> playMusicByGenre("happy", "آهنگ پیشنهادی") }
            return
        }
        if (text.contains("آهنگ") || text.contains("موزیک")) { openMusicGenreSelector(); return }
        if (text.contains("ماشین") || text.contains("پارک")) {
            getSharedPreferences("AradPrefs", Context.MODE_PRIVATE).getString("car_park_coords", null)?.split(",")?.let {
                setDestinationAndRoute(LatLng(it[0].toDouble(), it[1].toDouble()), "جای پارک خودرو"); startActiveNavigation("بریم پیش ماشینت رفیق!"); return
            }
        }
        val prefs = getSharedPreferences("AradPlaces", Context.MODE_PRIVATE)
        val cleanName = text.replace("بریم به", "").replace("بریم", "").replace("برو به", "").replace("مسیریابی به", "").trim()
        prefs.all.keys.firstOrNull { it.equals(cleanName, true) || cleanName.contains(it, true) }?.let { key ->
            val p = prefs.getString(key, "")!!.split(",")
            setDestinationAndRoute(LatLng(p[0].toDouble(), p[1].toDouble()), key); startActiveNavigation("مسیر به سمت $key آماده شد. بزن بریم رفیق!"); return
        }
        fetchSearchSuggestionsList(cleanName)
    }

    private fun setDestinationAndRoute(target: LatLng, title: String) {
        destinationLocation = target; mapLibreMap?.clear()
        currentLocation?.let { myLocationMarker = mapLibreMap?.addMarker(MarkerOptions().position(it).title("خودروی من")) }
        mapLibreMap?.addMarker(MarkerOptions().position(target).title(title))
        binding.tvEtaAndDistance.text = "مقصد: $title"
        val start = currentLocation ?: LatLng(35.6892, 51.3890)
        calculateRoute(start, target)
        if (!isOfflineMode) fetchRealRoadAlertsAlongRoute(start, target)
    }

    private fun updateUserPositionOnMap(loc: Location, moveCamera: Boolean) {
        lastTrackedLocation?.let { prev ->
            val deltaKm = prev.distanceTo(loc) / 1000f
            if (deltaKm in 0.005f..2.0f) {
                val prefs = getSharedPreferences("AradCarHealth", Context.MODE_PRIVATE)
                prefs.edit().putFloat("odometer_km", prefs.getFloat("odometer_km", 0f) + deltaKm).apply()
            }
        }
        lastTrackedLocation = loc
        val pos = LatLng(loc.latitude, loc.longitude)
        currentLocation = pos
        val speedKmh = (loc.speed * 3.6).toInt()
        binding.tvCurrentSpeed.text = speedKmh.toString()
        binding.tvHudSpeed.text = "$speedKmh KM/H"

        if (!firstGpsFixDone) { firstGpsFixDone = true; binding.tvEtaAndDistance.text = "موقعیت شما تثبیت شد ✅" }

        mapLibreMap?.let { map ->
            myLocationMarker?.remove()
            myLocationMarker = map.addMarker(MarkerOptions().position(pos).title("خودروی من"))
            if (moveCamera) {
                map.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(pos)
                    .zoom(if (isNavigating) 18.3 else 16.2).tilt(if (isNavigating) 67.5 else 35.0)
                    .bearing(if (isNavigating && loc.hasBearing()) loc.bearing.toDouble() else 0.0).build()), 450)
            }
        }

        if (isNavigating) {
            updateLiveTripProgress(loc); processTurnByTurnNavigation(loc); checkRoadAlerts(loc, speedKmh); checkOffRouteAndReroute(pos)
        }
    }

    private fun updateLiveTripProgress(userLoc: Location) {
        val dest = destinationLocation ?: return
        val remainingMeters = userLoc.distanceTo(Location("").apply { latitude = dest.latitude; longitude = dest.longitude })
        if (remainingMeters <= 35f) {
            isNavigating = false; binding.btnStartNavigation.text = "شروع مسیریابی"; binding.cardTurnBanner.visibility = View.GONE; binding.cardNavSearch.visibility = View.VISIBLE
            binding.tvLiveRoadAlert.text = "🏁 به مقصد رسیدید!"; binding.tvEtaAndDistance.text = "رسیدیم به مقصد"
            speak("خسته نباشی رفیق! به مقصد رسیدی."); return
        }
        val avgSpeedMps = if (userLoc.speed > 3f) userLoc.speed else 11.1f
        val remainingMinutes = max(1, (remainingMeters / avgSpeedMps).toInt() / 60)
        val arrivalClock = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Calendar.getInstance().apply { add(Calendar.MINUTE, remainingMinutes) }.time)
        val altMeters = userLoc.altitude.toInt()
        val distFormatted = if (remainingMeters >= 1000) String.format("%.1f کیلومتر", remainingMeters / 1000f) else "${remainingMeters.toInt()} متر"

        runOnUiThread {
            binding.tvEtaAndDistance.text = "باقی‌مانده: $distFormatted ($remainingMinutes دقیقه)"
            binding.tvExactArrivalClock.text = "رسیدن: $arrivalClock | ارتفاع از دریا: $altMeters متر"
        }

        val now = System.currentTimeMillis()
        if (remainingMinutes <= 15 && (now - lastEtaVoiceTime >= 5 * 60 * 1000L)) {
            lastEtaVoiceTime = now; speak("حدود $remainingMinutes دقیقه دیگه می‌رسیم به مقصد رفیق. ساعت رسیدن $arrivalClock.")
        }
    }

    private fun processTurnByTurnNavigation(userLoc: Location) {
        if (navSteps.isEmpty()) return
        val nextStep = navSteps.firstOrNull { !it.announcedNear } ?: return
        val distMeters = userLoc.distanceTo(Location("").apply { latitude = nextStep.startLat; longitude = nextStep.startLng }).toInt()
        runOnUiThread {
            val arrow = getArrowForInstruction(nextStep.instruction)
            binding.tvBannerDistance.text = "$distMeters متر تا پیچ بعدی"; binding.tvBannerInstruction.text = nextStep.instruction; binding.tvBannerIcon.text = arrow
            binding.tvHudArrow.text = arrow; binding.tvHudDistance.text = "$distMeters متر: ${nextStep.instruction}"
            binding.tvLiveRoadAlert.text = "↪️ $distMeters متر مانده به: ${nextStep.instruction}"
        }
        if (distMeters in 150..230 && !nextStep.announcedFar) { nextStep.announcedFar = true; speak("دویست متر جلوتر ${nextStep.instruction}") }
        else if (distMeters <= 60 && !nextStep.announcedNear) { nextStep.announcedNear = true; speak("الان ${nextStep.instruction}") }
    }

    private fun getArrowForInstruction(inst: String): String = when { inst.contains("راست") -> "↱"; inst.contains("چپ") -> "↰"; inst.contains("دور") || inst.contains("برگرد") -> "🔄"; inst.contains("میدان") -> "⭕"; inst.contains("مقصد") -> "🏁"; else -> "⬆️" }

    private fun checkRoadAlerts(userLoc: Location, currentSpeed: Int) {
        for (alert in roadAlerts) {
            val distance = userLoc.distanceTo(Location("").apply { latitude = alert.lat; longitude = alert.lng }).toInt()
            if (distance in 30..140 && !alert.alerted) {
                alert.alerted = true
                if (alert.type == "camera") {
                    runOnUiThread { binding.tvSpeedLimit.text = "مجاز: ${alert.speedLimit}"; binding.tvLiveRoadAlert.text = "📸 دوربین سرعت! مجاز: ${alert.speedLimit}" }
                    if (currentSpeed > alert.speedLimit) speak("عزیزم سرعتت بالاست! سرعت رو بیار رو ${alert.speedLimit}")
                    else if (!isSoftWhisperMode) speak("دوربین کنترل سرعت جلوتره رفیق، سرعت مجاز ${alert.speedLimit} تاست.")
                } else if (alert.type == "speed_bump") {
                    runOnUiThread { binding.tvLiveRoadAlert.text = "⚠️ ۱۰۰ متر مانده به دست‌انداز!" }
                    speak("صد متر جلوتر دست‌انداز داریم رفیق، سرعتت رو کم کن.")
                }
            }
        }
    }

    private fun checkOffRouteAndReroute(pos: LatLng) {
        if (activeRoutePoints.size < 2 || System.currentTimeMillis() - lastRerouteTime < 12_000L) return
        val userLoc = Location("").apply { latitude = pos.latitude; longitude = pos.longitude }
        if (activeRoutePoints.minOf { userLoc.distanceTo(Location("").apply { latitude = it.latitude; longitude = it.longitude }) } > 55f) {
            lastRerouteTime = System.currentTimeMillis()
            destinationLocation?.let { speak("از مسیر خارج شدی رفیق، مسیر جدید رو چیدم."); calculateRoute(pos, it) }
        }
    }

    private fun checkRouteWeatherForecast(dest: LatLng) {
        client.newCall(Request.Builder().url("https://api.open-meteo.com/v1/forecast?latitude=${dest.latitude}&longitude=${dest.longitude}&current_weather=true").build()).enqueue(object : Callback {
            override fun onFailure(c: Call, e: IOException) {}
            override fun onResponse(c: Call, r: Response) {
                try {
                    val cw = JSONObject(r.body?.string() ?: "").getJSONObject("current_weather")
                    val temp = cw.getDouble("temperature").toInt(); val code = cw.getInt("weathercode")
                    val msg = when { code in 51..67 || code in 80..82 -> "هوای مقصد بارانیه رفیق (دما $temp درجه)، با احتیاط بران."; code in 71..77 -> "توجه رفیق! در مقصد برف می‌باره، زنجیر چرخ یادت نره."; else -> "هوای مقصد صافه رفیق، دما $temp درجه سانتی‌گراده." }
                    handler.postDelayed({ speak(msg) }, 4500)
                } catch (_: Exception) {}
            }
        })
    }

    private fun saveRouteToOfflineCache(key: String, points: List<LatLng>) {
        val arr = JSONArray(); points.forEach { arr.put(JSONArray().put(it.latitude).put(it.longitude)) }
        getSharedPreferences("AradOfflineRoutes", Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
    }

    private fun drawRouteOnMap(points: List<LatLng>) {
        if (points.isEmpty()) return
        activeRoutePoints = points
        mapLibreMap?.addPolyline(PolylineOptions().addAll(points).color(0xFF0EA5E9.toInt()).width(10f))
        currentLocation?.let { updateLiveTripProgress(Location("").apply { latitude = it.latitude; longitude = it.longitude }) }
        if (points.size >= 2) mapLibreMap?.animateCamera(CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().apply { points.forEach { include(it) } }.build(), 130))
    }

    private fun fetchRealRoadAlertsAlongRoute(start: LatLng, end: LatLng) {
        val q = """[out:json][timeout:10];(node["highway"="speed_camera"](${min(start.latitude, end.latitude) - 0.02},${min(start.longitude, end.longitude) - 0.02},${max(start.latitude, end.latitude) + 0.02},${max(start.longitude, end.longitude) + 0.02});node["traffic_calming"](${min(start.latitude, end.latitude) - 0.02},${min(start.longitude, end.longitude) - 0.02},${max(start.latitude, end.latitude) + 0.02},${max(start.longitude, end.longitude) + 0.02}););out body;"""
        client.newCall(Request.Builder().url("https://overpass-api.de/api/interpreter?data=${Uri.encode(q)}").build()).enqueue(object : Callback {
            override fun onFailure(c: Call, e: IOException) {}
            override fun onResponse(c: Call, r: Response) {
                try {
                    val els = JSONObject(r.body?.string() ?: "").getJSONArray("elements"); roadAlerts.clear()
                    for (i in 0 until els.length()) { val el = els.getJSONObject(i); val tags = el.optJSONObject("tags"); roadAlerts.add(RoadAlert(el.getDouble("lat"), el.getDouble("lon"), if (tags?.optString("highway") == "speed_camera") "camera" else "speed_bump", tags?.optString("maxspeed", "80")?.filter { it.isDigit() }?.toIntOrNull() ?: 80)) }
                } catch (_: Exception) {}
            }
        })
    }

    private fun showUserRoadReportDialog() {
        val reports = arrayOf("🚓 حضور پلیس راهور", "💥 تصادف در مسیر", "🚧 مسدود بودن جاده", "🚦 ترافیک سنگین")
        AlertDialog.Builder(this).setTitle("گزارش وضعیت جاده").setItems(reports) { _, w -> binding.tvLiveRoadAlert.text = "📢 گزارش ثبت شد: ${reports[w]}"; speak("دمت گرم رفیق! گزارش ثبت شد.") }.show()
    }

    private fun toggleHudWindshieldMode(enable: Boolean) {
        binding.layoutNavigationScreen.visibility = if (enable) View.GONE else View.VISIBLE
        binding.layoutHudScreen.visibility = if (enable) View.VISIBLE else View.GONE
        if (enable) speak("حالت شیشه جلو فعال شد رفیق.")
    }

    private fun showFullAppGuideDialog() {
        AlertDialog.Builder(this).setTitle("راهنمایی و امکانات کامل برنامه")
            .setMessage("📖 راهنمای مسیریاب آراد پرو:\n\n• جستجوی زنده چندپیشنهادی: با تایپ نام مکان، لیست پیشنهادها با آدرس و فاصله دقیق به متر باز می‌شود.\n• انتخاب مسیر جایگزین: با دکمه «🔀 مسیرها» می‌توانید بین مسیرهای مختلف انتخاب کنید.\n• گوینده فارسی دوگانه: بدون نیاز به تنظیمات گوشی، همیشه با صدای فارسی روان راهنمایی می‌کند.\n• مسیریابی آفلاین واقعی، اشتراک زنده خانواده، حالت شیشه جلو HUD و سلامت خودرو.")
            .setPositiveButton("متوجه شدم رفیق", null).show()
    }

    private fun showRoadsideSosDialog() {
        AlertDialog.Builder(this).setTitle("امداد فوری جاده").setItems(arrayOf("🚑 اورژانس (115)", "🚓 پلیس (110)", "🛣️ مرکز راه‌ها (141)", "🔧 امداد خودرو (09629)", "🆘 ارسال پیامک اضطراری")) { _, w ->
            when (w) { 0 -> startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:115"))); 1 -> startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:110"))); 2 -> startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:141"))); 3 -> startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:09629"))); 4 -> showSendLiveLocationDialog(true) }
        }.show()
    }

    private fun showCarHealthAndServiceDialog() {
        val prefs = getSharedPreferences("AradCarHealth", Context.MODE_PRIVATE)
        val odo = prefs.getFloat("odometer_km", 0f); val oil = prefs.getFloat("last_oil_km", 0f); val fuel = prefs.getFloat("fuel_consumption", 8.0f)
        AlertDialog.Builder(this).setTitle("سلامت و سرویس خودرو")
            .setMessage("📊 کیلومتر فعلی: ${odo.toInt()} کیلومتر\n🛢️ کارکرد از تعویض روغن: ${(odo - oil).toInt()} کیلومتر\n⛽ مصرف بنزین: $fuel لیتر در ۱۰۰ کیلومتر")
            .setItems(arrayOf("🔢 تنظیم کیلومتر فعلی", "🛢️ ثبت تعویض روغن جدید", "⛽ تنظیم مصرف بنزین")) { _, w ->
                val inp = EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL }
                if (w == 1) { prefs.edit().putFloat("last_oil_km", odo).apply(); speak("تعویض روغن ثبت شد رفیق.") }
                else AlertDialog.Builder(this).setTitle("مقدار را وارد کنید").setView(inp).setPositiveButton("ثبت") { _, _ -> inp.text.toString().toFloatOrNull()?.let { prefs.edit().putFloat(if (w == 0) "odometer_km" else "fuel_consumption", it).apply() } }.show()
            }.show()
    }

    private fun showFamilyTrackingDialog() {
        val prefs = getSharedPreferences("AradPrefs", Context.MODE_PRIVATE); val myCode = prefs.getString("my_family_code", "ARAD-123456") ?: "ARAD-123456"
        val familyPrefs = getSharedPreferences("AradFamilyMembers", Context.MODE_PRIVATE); val members = familyPrefs.all.keys.toList()
        val opts = mutableListOf("🔑 کد شما: $myCode (ارسال به خانواده)", "➕ افزودن عضو جدید خانواده").apply { members.forEach { add("📍 مشاهده موقعیت زنده: $it") } }
        AlertDialog.Builder(this).setTitle("لوکیشن زنده خانواده").setItems(opts.toTypedArray()) { _, w ->
            when (w) {
                0 -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, "کد خانواده من در مسیریاب آراد:\n$myCode") }, "ارسال کد"))
                1 -> {
                    val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 20, 40, 10) }
                    val etN = EditText(this).apply { hint = "نام عضو خانواده" }; val etC = EditText(this).apply { hint = "کد خانواده (ARAD-XXXXXX)" }
                    l.addView(etN); l.addView(etC)
                    AlertDialog.Builder(this).setTitle("افزودن عضو خانواده").setView(l).setPositiveButton("ثبت") { _, _ -> if (etN.text.isNotEmpty() && etC.text.isNotEmpty()) familyPrefs.edit().putString(etN.text.toString().trim(), etC.text.toString().trim().uppercase()).apply() }.show()
                }
                else -> fetchFamilyMemberLiveLocation(members[w - 2], familyPrefs.getString(members[w - 2], "") ?: "")
            }
        }.show()
    }

    private fun startFamilyBackgroundBroadcast() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                val prefs = getSharedPreferences("AradPrefs", Context.MODE_PRIVATE); val myCode = prefs.getString("my_family_code", "") ?: ""; val loc = currentLocation
                if (myCode.isNotEmpty() && loc != null) {
                    val payload = JSONObject().put("lat", loc.latitude).put("lng", loc.longitude).toString()
                    client.newCall(Request.Builder().url("https://ntfy.sh/arad_nav_$myCode").post(payload.toRequestBody("text/plain".toMediaType())).build()).enqueue(object : Callback { override fun onFailure(c: Call, e: IOException) {}; override fun onResponse(c: Call, r: Response) { r.close() } })
                }
                handler.postDelayed(this, 30_000L)
            }
        }, 10_000L)
    }

    private fun fetchFamilyMemberLiveLocation(name: String, code: String) {
        speak("دارم موقعیت زنده $name رو بررسی می‌کنم...")
        client.newCall(Request.Builder().url("https://ntfy.sh/arad_nav_$code/json?poll=1&since=24h").build()).enqueue(object : Callback {
            override fun onFailure(c: Call, e: IOException) {}
            override fun onResponse(c: Call, r: Response) {
                val lines = (r.body?.string() ?: "").trim().split("\n").filter { it.isNotEmpty() }
                if (lines.isNotEmpty()) {
                    try {
                        val msg = JSONObject(JSONObject(lines.last()).getString("message"))
                        runOnUiThread { openNavigationScreen(); setDestinationAndRoute(LatLng(msg.getDouble("lat"), msg.getDouble("lng")), "موقعیت زنده $name"); speak("موقعیت $name روی نقشه مشخص شد رفیق.") }
                    } catch (_: Exception) {}
                } else runOnUiThread { speak("موقعیت $name در دسترس نیست.") }
            }
        })
    }

    private fun showSendLiveLocationDialog(isEmergency: Boolean = false) {
        val loc = currentLocation ?: return
        AlertDialog.Builder(this).setTitle("📡 ارسال لوکیشن زنده").setItems(arrayOf("💬 پیامک به مخاطب گوشی", "📲 اشتراک‌گذاری در پیام‌رسان‌ها", "⭐ پیامک به شماره دلخواه")) { _, w ->
            when (w) {
                0 -> pickContactLauncher.launch(null)
                1 -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, "📍 موقعیت زنده من:\nhttps://maps.google.com/?q=${loc.latitude},${loc.longitude}") }, "ارسال"))
                2 -> { val inp = EditText(this).apply { hint = "شماره موبایل" }; AlertDialog.Builder(this).setTitle("شماره").setView(inp).setPositiveButton("ارسال") { _, _ -> sendDirectLocationSms(inp.text.toString(), inp.text.toString(), loc, isEmergency) }.show() }
            }
        }.show()
    }

    private fun handlePickedContactForLiveLocation(uri: Uri) {
        val loc = currentLocation ?: return
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val id = c.getString(c.getColumnIndexOrThrow(ContactsContract.Contacts._ID)); val name = c.getString(c.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME)) ?: "مخاطب"
                contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, null, "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?", arrayOf(id), null)?.use { pc ->
                    if (pc.moveToFirst()) sendDirectLocationSms(pc.getString(pc.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)), name, loc, false)
                }
            }
        }
    }

    private fun sendDirectLocationSms(phone: String, name: String, loc: LatLng, isEmergency: Boolean) {
        val msg = (if (isEmergency) "🆘 کمک فوری! موقعیت من:\n" else "📍 موقعیت زنده من در مسیریاب آراد:\n") + "https://maps.google.com/?q=${loc.latitude},${loc.longitude}"
        try {
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) {
                val sms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) getSystemService(SmsManager::class.java) else @Suppress("DEPRECATION") SmsManager.getDefault()
                sms.sendTextMessage(phone, null, msg, null, null); speak("موقعیت زنده شما با پیامک برای $name ارسال شد رفیق.")
            } else startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$phone")).apply { putExtra("sms_body", msg) })
        } catch (_: Exception) {}
    }

    private fun toggleFullRouteOverview() {
        if (activeRoutePoints.size < 2) return
        isFullRouteOverview = !isFullRouteOverview
        if (isFullRouteOverview) {
            val b = LatLngBounds.Builder().apply { activeRoutePoints.forEach { include(it) }; currentLocation?.let { include(it) } }
            mapLibreMap?.animateCamera(CameraUpdateFactory.newLatLngBounds(b.build(), 140), 800); binding.btnOverviewToggle.text = "🚗 نمای راننده"
        } else {
            binding.btnOverviewToggle.text = "🗺️ کل مسیر"
            currentLocation?.let { mapLibreMap?.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(it).zoom(18.2).tilt(67.5).build()), 800) }
        }
    }

    private fun openNavigationScreen() { binding.layoutMainMenu.visibility = View.GONE; binding.layoutNavigationScreen.visibility = View.VISIBLE }
    private fun backToMainMenu() { binding.layoutNavigationScreen.visibility = View.GONE; binding.layoutMainMenu.visibility = View.VISIBLE; updateCarParkStatusText() }

    private fun setupMap(savedInstanceState: Bundle?) {
        binding.mapView.onCreate(savedInstanceState)
        binding.mapView.getMapAsync { map ->
            mapLibreMap = map
            map.setStyle(Style.Builder().fromUri("https://tiles.openfreemap.org/styles/liberty")) { startLocationUpdates() }
            map.addOnMapLongClickListener { point -> setDestinationAndRoute(point, "مقصد انتخابی روی نقشه"); true }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        fusedLocationClient.lastLocation.addOnSuccessListener { if (it != null && !firstGpsFixDone) updateUserPositionOnMap(it, true) }
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 500L).setMinUpdateIntervalMillis(300L).setMinUpdateDistanceMeters(1f).build()
        fusedLocationClient.requestLocationUpdates(req, object : LocationCallback() {
            override fun onLocationResult(r: LocationResult) { r.lastLocation?.let { updateUserPositionOnMap(it, !firstGpsFixDone || (isNavigating && !isFullRouteOverview)) } }
        }, Looper.getMainLooper())
    }

    private fun showOfflineMenuDialog() {
        AlertDialog.Builder(this).setTitle("مسیریابی آفلاین واقعی").setItems(arrayOf("📥 دانلود نقشه آفلاین شهر/منطقه فعلی", "📴 ورود به حالت تمام آفلاین")) { _, w ->
            if (w == 0) { openNavigationScreen(); handler.postDelayed({ downloadCurrentRegionOffline() }, 1000) }
            else { isOfflineMode = true; openNavigationScreen(); speak("حالت مسیریابی آفلاین فعال شد رفیق.") }
        }.show()
    }

    private fun downloadCurrentRegionOffline() {
        val map = mapLibreMap ?: return; val uri = map.style?.uri ?: return
        val def = OfflineTilePyramidRegionDefinition(uri, map.projection.visibleRegion.latLngBounds, 9.0, 16.0, resources.displayMetrics.density)
        speak("دانلود نقشه آفلاین شروع شد رفیق.")
        OfflineManager.getInstance(this).createOfflineRegion(def, "IranOffline".toByteArray(), object : OfflineManager.CreateOfflineRegionCallback {
            override fun onCreate(reg: OfflineRegion) {
                reg.setDownloadState(OfflineRegion.STATE_ACTIVE)
                reg.setObserver(object : OfflineRegion.OfflineRegionObserver {
                    override fun onStatusChanged(s: OfflineRegionStatus) {
                        val pct = if (s.requiredResourceCount > 0) (100 * s.completedResourceCount / s.requiredResourceCount).toInt() else 0
                        runOnUiThread { binding.tvLiveRoadAlert.text = "📥 دانلود نقشه آفلاین: $pct%" }
                        if (s.isComplete) runOnUiThread { speak("نقشه آفلاین با موفقیت ذخیره شد رفیق!") }
                    }
                    override fun onError(e: OfflineRegionError) {}; override fun mapboxTileCountLimitExceeded(l: Long) {}
                })
            }
            override fun onError(e: String) {}
        })
    }

    private fun showCarParkDialog() {
        val prefs = getSharedPreferences("AradPrefs", Context.MODE_PRIVATE); val saved = prefs.getString("car_park_coords", null)
        val opts = if (saved != null) arrayOf("🚗 مسیریابی به جای پارک فعلی", "📍 ثبت موقعیت جدید", "🗑️ پاک کردن") else arrayOf("📍 ثبت همین نقطه به عنوان جای پارک")
        AlertDialog.Builder(this).setTitle("جای پارک خودرو").setItems(opts) { _, w ->
            if (saved == null || w == 1) currentLocation?.let { prefs.edit().putString("car_park_coords", "${it.latitude},${it.longitude}").apply(); updateCarParkStatusText(); speak("جای پارک ذخیره شد رفیق.") }
            else if (w == 0) { val p = saved.split(","); vehicleType = "foot"; binding.chipWalk.isChecked = true; openNavigationScreen(); setDestinationAndRoute(LatLng(p[0].toDouble(), p[1].toDouble()), "جای پارک خودرو"); startActiveNavigation("بریم پیش ماشینت رفیق!") }
            else { prefs.edit().remove("car_park_coords").apply(); updateCarParkStatusText() }
        }.show()
    }

    private fun updateCarParkStatusText() { binding.tvMenuParkStatus.text = if (getSharedPreferences("AradPrefs", Context.MODE_PRIVATE).getString("car_park_coords", null) != null) "✅ جای پارک ذخیره شده" else "ذخیره یا بازگشت به ماشین" }

    private fun showSavedPlacesManagerDialog() {
        val prefs = getSharedPreferences("AradPlaces", Context.MODE_PRIVATE); val entries = prefs.all.keys.toList()
        val opts = mutableListOf("➕ ذخیره موقعیت فعلی با نام دلخواه").apply { entries.forEach { add("🧭 رفتن به: $it") } }
        AlertDialog.Builder(this).setTitle("مکان‌ها و مخاطبین دلخواه").setItems(opts.toTypedArray()) { _, w ->
            if (w == 0) showAddNewNamedPlaceDialog()
            else { val n = entries[w - 1]; val p = prefs.getString(n, "")!!.split(","); openNavigationScreen(); setDestinationAndRoute(LatLng(p[0].toDouble(), p[1].toDouble()), n); startActiveNavigation("بزن بریم سمت $n رفیق!") }
        }.show()
    }

    private fun showAddNewNamedPlaceDialog() {
        val loc = currentLocation ?: return; val input = EditText(this).apply { hint = "مثلاً: خونه، محل کار، خونه علی" }
        AlertDialog.Builder(this).setTitle("ثبت مکان جدید").setView(input).setPositiveButton("ذخیره") { _, _ ->
            val n = input.text.toString().trim(); if (n.isNotEmpty()) { getSharedPreferences("AradPlaces", Context.MODE_PRIVATE).edit().putString(n, "${loc.latitude},${loc.longitude}").apply(); speak("$n ذخیره شد رفیق.") }
        }.show()
    }

    private fun showQuickSavedPickerInNav() {
        val prefs = getSharedPreferences("AradPlaces", Context.MODE_PRIVATE); val names = prefs.all.keys.toList()
        if (names.isEmpty()) { showAddNewNamedPlaceDialog(); return }
        AlertDialog.Builder(this).setTitle("انتخاب از مکان‌های ذخیره‌شده").setItems(names.toTypedArray()) { _, w ->
            val n = names[w]; val p = prefs.getString(n, "")!!.split(","); setDestinationAndRoute(LatLng(p[0].toDouble(), p[1].toDouble()), n); startActiveNavigation("بزن بریم سمت $n رفیق!")
        }.setNeutralButton("➕ ثبت مکان فعلی") { _, _ -> showAddNewNamedPlaceDialog() }.show()
    }

    private fun showNavigationSettingsDialog() {
        val prefs = getSharedPreferences("AradPrefs", Context.MODE_PRIVATE)
        AlertDialog.Builder(this).setTitle("تنظیمات مسیریاب آراد")
            .setMultiChoiceItems(arrayOf("پرهیز از طرح ترافیک", "پرهیز از زوج و فرد", "مناسب‌ترین مسیر"), booleanArrayOf(avoidTrafficZone, avoidPollutionZone, routePreference == "optimal")) { _, w, c ->
                when (w) { 0 -> { avoidTrafficZone = c; prefs.edit().putBoolean("avoid_traffic", c).apply() }; 1 -> { avoidPollutionZone = c; prefs.edit().putBoolean("avoid_pollution", c).apply() }; 2 -> { routePreference = if (c) "optimal" else "fastest"; prefs.edit().putString("route_pref", routePreference).apply() } }
            }.setPositiveButton("تایید") { _, _ -> currentLocation?.let { s -> destinationLocation?.let { e -> calculateRoute(s, e) } } }.show()
    }

    private fun showLanguageSelectorDialog() {
        val langs = arrayOf("🇮🇷 فارسی", "🇬🇧 English", "🇸🇦 العربية", "🇹🇷 Türkçe")
        AlertDialog.Builder(this).setTitle("انتخاب زبان").setItems(langs) { _, w ->
            binding.btnMenuLanguage.text = "🌐 ${langs[w].substringAfter(" ")}"
            when (w) { 0 -> { binding.tvAppTitle.text = "مسیریاب هوشمند آراد پرو"; binding.tvMenuStartTitle.text = "شروع مسیریابی" }; 1 -> { binding.tvAppTitle.text = "Arad Navigator Pro"; binding.tvMenuStartTitle.text = "Start Navigation" }; 2 -> { binding.tvAppTitle.text = "ملاح آراد الذكي"; binding.tvMenuStartTitle.text = "بدء الملاحة" }; 3 -> { binding.tvAppTitle.text = "Arad Navigasyon"; binding.tvMenuStartTitle.text = "Navigasyonu Başlat" } }
        }.show()
    }

    private fun openMusicGenreSelector() {
        awaitingMusicGenre = true; speak("چه سبکی برات بذارم رفیق؟ شاد، غمگین، رپ یا قدیمی؟")
        musicDialog?.dismiss()
        musicDialog = AlertDialog.Builder(this).setTitle("انتخاب سبک موزیک").setItems(arrayOf("🔥 رپ", "💃 شاد", "🌧️ غمگین", "📻 قدیمی", "📂 انتخاب از گوشی", "⏹️ قطع آهنگ")) { _, w ->
            awaitingMusicGenre = false
            when (w) { 0 -> playMusicByGenre("rap", "آهنگ رپ"); 1 -> playMusicByGenre("happy", "آهنگ شاد"); 2 -> playMusicByGenre("sad", "آهنگ غمگین"); 3 -> playMusicByGenre("classic", "آهنگ قدیمی"); 4 -> pickAudioLauncher.launch("audio/*"); 5 -> { musicPlayer?.stop(); musicPlayer?.release(); musicPlayer = null } }
        }.setOnDismissListener { awaitingMusicGenre = false }.show()
        handler.postDelayed({ if (awaitingMusicGenre) startVoiceRecognition() }, 2500)
    }

    private fun playMusicByGenre(genre: String, title: String) {
        musicDialog?.dismiss()
        try {
            val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            contentResolver.query(uri, arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE), "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null)?.use { c ->
                val list = mutableListOf<Pair<Uri, String>>()
                while (c.moveToNext()) list.add(Uri.withAppendedPath(uri, c.getLong(0).toString()) to (c.getString(1) ?: ""))
                if (list.isNotEmpty()) { val ch = list.random(); playAudioFromUri(ch.first, ch.second) } else speak("آهنگی توی گوشی پیدا نکردم رفیق.")
            }
        } catch (_: Exception) {}
    }

    private fun playAudioFromUri(uri: Uri, label: String) {
        try { musicPlayer?.release(); musicPlayer = MediaPlayer().apply { setDataSource(applicationContext, uri); setVolume(0.45f, 0.45f); isLooping = true; prepare(); start() }; speak("در حال پخش $label") } catch (_: Exception) {}
    }

    private fun startFatigueMonitor() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (isFatigueAlertEnabled && isNavigating && drivingStartTime > 0 && (System.currentTimeMillis() - drivingStartTime) >= 7_200_000L) {
                    speak("دو ساعته پشت فرمونی رفیق! اگه خوابت میاد یه کم استراحت کن."); drivingStartTime = System.currentTimeMillis()
                }
                handler.postDelayed(this, 60_000L)
            }
        }, 60_000L)
    }

    private fun startVoiceRecognition() {
        if (speechRecognizer == null) speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply { putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM); putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR") }
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onResults(r: Bundle?) { r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { binding.etSearch.setText(it); handleTextOrVoiceQuery(it) } }
            override fun onError(e: Int) {}; override fun onReadyForSpeech(p: Bundle?) {}; override fun onBeginningOfSpeech() {}; override fun onRmsChanged(v: Float) {}; override fun onBufferReceived(b: ByteArray?) {}; override fun onEndOfSpeech() {}; override fun onPartialResults(p: Bundle?) {}; override fun onEvent(t: Int, p: Bundle?) {}
        })
        speechRecognizer?.startListening(intent)
    }

    private fun loadSavedFamilyPhoto() { getSharedPreferences("AradPrefs", Context.MODE_PRIVATE).getString("family_photo_uri", null)?.let { try { binding.imgFamily.setImageURI(Uri.parse(it)) } catch (_: Exception) {} } }
    private fun hideKeyboard() { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(binding.etSearch.windowToken, 0) }

    private fun decodePolyline(encoded: String): List<LatLng> {
        val poly = ArrayList<LatLng>(); var index = 0; val len = encoded.length; var lat = 0; var lng = 0
        while (index < len) {
            var b: Int; var shift = 0; var result = 0
            do { b = encoded[index++].code - 63; result = result or (b and 0x1f shl shift); shift += 5 } while (b >= 0x20)
            lat += if (result and 1 != 0) (result shr 1).inv() else result shr 1; shift = 0; result = 0
            do { b = encoded[index++].code - 63; result = result or (b and 0x1f shl shift); shift += 5 } while (b >= 0x20)
            lng += if (result and 1 != 0) (result shr 1).inv() else result shr 1; poly.add(LatLng(lat.toDouble() / 1E5, lng.toDouble() / 1E5))
        }
        return poly
    }

    override fun onStart() { super.onStart(); binding.mapView.onStart() }
    override fun onResume() { super.onResume(); binding.mapView.onResume() }
    override fun onPause() { super.onPause(); binding.mapView.onPause() }
    override fun onStop() { super.onStop(); binding.mapView.onStop() }
    override fun onDestroy() { super.onDestroy(); binding.mapView.onDestroy(); tts?.shutdown(); onlineVoicePlayer?.release(); musicPlayer?.release(); speechRecognizer?.destroy() }
}
